(ns is.simm.rooms.review-host-test
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.room.resident :as resident]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.scripted :refer [fixture join! tool-call uuid with-model]]
            [is.simm.rooms.review-host :as review]))

(defn- journal [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :value-caps :default
             :keep-history? false :schema-flexibility :write}]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (try (f {:conn conn :workflow (random-uuid)})
           (finally (d/release conn) (d/delete-database cfg))))))

(defn- exercise [f]
  (journal
    (fn [store]
      (fixture
        (fn [open req]
          (open
            (fn [host call]
              (let [path "Plan.md" conn ((:file-conn host) c/memory)
                    _ (files/save! conn (:owner host) {:command (uuid) :basis (files/head conn)
                                                       :path path :text "Initial"})
                    draft (get-in (call :save-draft {:command (uuid) :memory c/memory
                                                    :basis (files/head conn) :path path :text "Draft"})
                                  [:receipt :proposal])
                    correct! (fn []
                               (let [target {:memory c/memory :proposal draft}
                                     p (:proposal (call :read-proposal target))]
                                 (:receipt (call :edit-proposal
                                                 (merge target (select-keys p [:tip :version])
                                                        {:command (uuid) :mode "version"
                                                         :path path :text "Later"})))))
                    request (assoc (dissoc req :command) :review draft)
                    assignment (merge (dissoc request :review)
                                      {:proposal draft :memory c/memory :path path
                                       :context (:context (call :model-context request))})
                    checks (atom [])
                    opts {:host host :invoke! (partial ops/invoke! host)
                          :actor (:owner host) :room (:room-id host) :storage store
                          :evaluation :fixture-v1 :cases 1
                          :check (fn [bytes]
                                   (let [s (String. ^bytes bytes "UTF-8")]
                                     (swap! checks conj s)
                                     (if (= "Revised" s) 1 0)))}]
                (with-model
                  (fn [{:keys [step]}]
                    (case step
                      0 (tool-call "read_file" {:path path} 0)
                      1 (tool-call "write_file" {:path path :content "Revised"} 0)
                      "Done"))
                  (f opts assignment checks correct!))))))))))

(deftest the-room-scores-one-revision-after-reopening
  (exercise
   (fn [{:keys [host] :as opts} assignment checks _]
     (let [s (review/open! opts)]
       (try
         (is (:receipt (review/start! s assignment)))
         (is (thrown? Exception (review/start! s assignment)))
         (join! host)
         (finally (review/close! s))))
     (is (thrown? Exception (review/open! (assoc opts :evaluation :other))))
     (is (thrown? Exception (review/open! (assoc opts :actor (uuid)))))
     (let [s (review/open! opts)]
       (try
         (is (= :checking (:phase (review/advance! s))))
         (is (empty? @checks))
         (let [result (review/advance! s)]
           (is (= :matched (:phase result)))
           (is (= 2 (get-in result [:output :version])))
           (is (= {:passed 1} (:score result)))
           (is (= result (review/advance! s))))
         (is (= ["Revised"] @checks))
         (is (= 1 (count (:turns @(:state host)))))
         (finally (review/close! s)))))))

(deftest a-measured-mismatch-is-distinct-from-a-failed-check
  (doseq [[result expected] [[0 :mismatch] [2 :invalid-score]]]
    (exercise
     (fn [{:keys [host] :as opts} assignment _ _]
       (let [s (review/open! (assoc opts :check (constantly result)))]
         (try
           (is (:receipt (review/start! s assignment)))
           (join! host)
           (is (= expected (:phase (review/follow! s (constantly false)))))
           (finally (review/close! s))))))))

(deftest a-correction-during-the-check-discards-the-measurement
  (exercise
   (fn [{:keys [host] :as opts} assignment _ correct!]
     (let [changed (atom nil)
           s (review/open! (assoc opts :check (fn [_] (reset! changed (correct!)) 1)))]
       (try
         (is (:receipt (review/start! s assignment)))
         (join! host)
         (let [state (review/follow! s (constantly false))]
           (is (= 3 (:version @changed)))
           (is (= :stale (:phase state)))
           (is (= {:error :stale} (:score state))))
         (finally (review/close! s)))))))

(deftest a-correction-invalidates-the-result-before-scoring
  (exercise
   (fn [{:keys [host] :as opts} assignment checks correct!]
     (let [s (review/open! opts)]
       (try
         (is (:receipt (review/start! s assignment)))
         (join! host)
         (is (= :checking (:phase (review/advance! s))))
         (is (= 3 (:version (correct!))))
         (is (= :stale (:phase (review/advance! s))))
         (is (empty? @checks))
         (finally (review/close! s)))))))

(deftest a-missing-receipt-cannot-trigger-a-second-ask
  (exercise
   (fn [opts assignment checks _]
     (let [s (review/open! opts)]
       (try
         (testing "the host disappeared after the claim, before any receipt"
           (is (= :claimed (resident/step! (:session s) {:id (random-uuid) :op :claim :basis {}}))))
         (finally (review/close! s))))
     (let [s (review/open! opts)]
       (try
         (is (= :unknown (:phase (review/advance! s))))
         (is (thrown? Exception (review/start! s assignment)))
         (is (empty? @checks))
         (is (empty? (:turns @(:state (:host opts)))))
         (finally (review/close! s)))))))
