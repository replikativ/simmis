(ns is.simm.desktop.observation-test
  "RP1 and RP4 checks for passive reads and supervised desktop delivery."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.resource :as r]
            [is.simm.desktop.intake :as adapter]
            [is.simm.intake.host :as host]
            [is.simm.intake.process :as process]
            [is.simm.intake.room-test :as fixture]))

(deftest listing-admitted-work-is-passive
  (fixture/funded! {host/unit 2M}
    (fn [control run]
      (let [actor (random-uuid)
            id (random-uuid)
            calls (atom 0)
            opts {:control control :run run :workflow (random-uuid)
                  :route :stub :revision :desktop-v1
                  :handler (fn [request plan]
                             (swap! calls inc)
                             (host/stub request plan))
                  :authorized? (fn [who _ _] (= actor who))}
            snapshot (fn [desk]
                       [@calls (r/run-balance control run)
                        (mapv :op (process/journal desk)) (:cursor @(:view desk))])
            original (process/open! opts)]
        (try
          (is (= :accepted (process/submit! original id {:id id :name "Example"})))
          (is (= [0 {host/unit 2M} [:open :submit] 0] (snapshot original)))
          (finally (process/close! original)))
        (let [desk (process/open! opts)]
          (try
            (let [before (snapshot desk)
                  read! #(adapter/execute! desk actor {:op :list})
                  first-view (read!)]
              (is (= [0 {host/unit 2M} [:open :submit] 0] before))
              (is (= :pending (get-in first-view [:cases 0 :status])))
              (is (= first-view (read!)))
              (is (= before (snapshot desk))))
            ;; A reader keeps an immutable cut. Neither initial nor incremental
            ;; reads need a second history query, even across a new commit.
            (with-redefs [process/journal (fn [_] (throw (ex-info "Re-read journal" {})))]
              (let [before (adapter/execute! desk actor {:op :list})]
                (is (= {:after 2 :position 2 :cases []}
                       (adapter/execute! desk actor {:op :list :after 2})))
                (process/step! desk)
                (let [after (adapter/execute! desk actor {:op :list :after 2})]
                  (is (= 2 (:position before)))
                  (is (= :pending (get-in before [:cases 0 :status])))
                  (is (= [:submit] (mapv :kind (get-in before [:cases 0 :history]))))
                  (is (= 3 (:position after)))
                  (is (= [:result :submit] (mapv :kind (get-in after [:cases 0 :history])))))))
            (is (= [1 {host/unit 1M} [:open :submit :result] 1] (snapshot desk)))
            (finally (process/close! desk))))))))

(deftest startup-delivers-before-the-first-client
  (fixture/funded! {host/unit 3M}
    (fn [control run]
      (let [actor (random-uuid) other (random-uuid) id (random-uuid)
            entered (promise) release (promise) calls (atom [])
            stub host/stub
            opts {:control control :run run :route :stub :revision :desktop-v1
                  :handler stub :authorized? (constantly false)}
            seed! (fn [options]
                    (let [desk (process/open! options)]
                      (try (process/submit! desk id {:id id :name "Example"}
                                            {:actor actor :target nil :basis nil})
                           (finally (process/close! desk)))))
            workflow (adapter/workflow-id actor)
            foreign (random-uuid)
            events #(process/journal {:conn (get-in control [:store :conn]) :workflow %})
            read! (fn [handle who] (handle (str who) {:op :list}))]
        (seed! (assoc opts :workflow workflow))
        (seed! (assoc opts :workflow foreign :revision :other))
        (with-redefs [host/stub (fn [request plan]
                                  (swap! calls conj (:id request))
                                  (deliver entered true)
                                  (deref release 15000 nil)
                                  (stub request plan))]
          (try
            (adapter/with-desks control run false nil
              (fn [handle]
                (is (true? (deref entered 10000 false)))
                (is (= {:position 0 :cases []} (read! handle other)))
                (is (empty? (events (adapter/workflow-id other))))
                (let [v (read! handle actor)]
                  (is (= :pending (get-in v [:cases 0 :status])))
                  (is (= v (read! handle actor))))
                (deliver release true)
                (let [reply (handle (str actor) {:op :assess :event (str id) :fields {:name "Example"}})]
                  (is (= :clarify (get-in reply [:cases 0 :status])))
                  (is (= reply (read! handle actor))))))
            (finally (deliver release true))))
        (is (= [id] @calls))
        (is (= [:open :submit :result] (mapv :op (events workflow))))
        (is (= [:open :submit] (mapv :op (events foreign))))
        (is (= {host/unit 2M} (r/run-balance control run)))))))

(deftest a-failed-assessment-pauses-admission-until-supervised
  (fixture/funded! {host/unit 2M}
    (fn [control run]
      (let [actor (random-uuid) id (random-uuid) calls (atom 0)
            opts {:control control :run run :workflow (adapter/workflow-id actor)
                  :route :stub :revision :desktop-v1
                  :handler (fn [_ _] (swap! calls inc) (throw (ex-info "lost" {})))
                  :authorized? (constantly false)}
            command {:op :assess :event (str id) :fields {:name "Example"}}]
        (dotimes [attempt 2]
          (let [desk (process/open! opts)]
            (try
              (let [done (process/start! desk)]
                (when (zero? attempt) (adapter/execute! desk actor command))
                (is (instance? Throwable (deref done 10000 nil)))
                (is (= :uncertain (:outcome (process/pending desk))))
                (is (true? (get-in (adapter/execute! desk actor {:op :list}) [:cases 0 :paused?])))
                (is (thrown-with-msg? Exception #"paused"
                                      (adapter/execute! desk actor (assoc command :event (str (random-uuid))))))
                (is (= [:open :submit] (mapv :op (process/journal desk))))
                (is (= 1 @calls))
                (is (= {host/unit 1M} (r/run-balance control run))))
              (finally (process/close! desk)))))))))

(deftest only-exclusive-startup-replaces-an-interrupted-desktop
  (fixture/funded! {host/unit 1M}
    (fn [control run]
      (let [actor (random-uuid)
            desk (process/open! {:control control :run run :workflow (adapter/workflow-id actor)
                                 :route :stub :revision :desktop-v1 :handler host/stub
                                 :authorized? (constantly false)})]
        (try
          (is (thrown-with-msg? Exception #"already-open"
                                (adapter/with-desks control run false nil identity)))
          (adapter/with-desks control run true nil
            (fn [handle]
              (is (empty? (:cases (handle actor {:op :list}))))
              (is (thrown-with-msg? Exception #"stale"
                                    (process/submit! desk (random-uuid) {:id (random-uuid)})))))
          (is (= [:open] (mapv :op (process/journal desk))))
          (is (= {host/unit 1M} (r/run-balance control run)))
          (finally (process/close! desk)))))))
