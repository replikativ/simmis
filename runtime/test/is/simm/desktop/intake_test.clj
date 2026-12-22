(ns is.simm.desktop.intake-test
  (:require [clojure.test :as t :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.resource :as r]
            [is.simm.desktop.intake :as adapter]
            [is.simm.desktop.operations :as ops]
            [is.simm.rooms.journal :as journal]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.intake.host :as host]
            [is.simm.intake.process :as process]
            [is.simm.intake.room-test :as fixture]))

(deftest desktop-commands
  (fixture/funded! {host/unit 2M}
    (fn [control run]
      (let [actor (random-uuid)
            opts {:control control :run run :workflow (random-uuid)
                  :route :stub :revision :desktop-v1 :handler host/stub
                  :authorized? (fn [who _ _] (= actor who))}
            desk (process/open! opts)
            send! #(adapter/execute! desk actor %)
            id (str (random-uuid))
            request {:op :assess :event id :fields {:name "Example" :summary "Consultation"}}
            revision (str (random-uuid))
            edit (-> request (assoc :event revision :case id :revision id)
                     (assoc-in [:fields :contact] "example@example.invalid"))
            decision {:op :decide :case id :revision revision :decision :approved}]
        (try
          (process/start! desk)
          (is (empty? (:cases (send! {:op :list}))))
          (is (thrown? Exception (send! (assoc request :party actor))))
          (is (thrown? Exception (send! (assoc-in request [:fields :grant] "99"))))
          (let [first-pass (send! request)]
            (is (= [:contact] (get-in first-pass [:cases 0 :missing])))
            (is (= first-pass (send! request))))
          (is (= :review (get-in (send! edit) [:cases 0 :status])))
          (is (= revision (get-in (send! request) [:cases 0 :revision])))
          (is (thrown? Exception (send! (assoc edit :revision revision))))
          (is (thrown? Exception (send! (assoc decision :revision id))))
          (is (thrown? Exception (send! (assoc edit :event (str (random-uuid))))))
          (is (thrown? Exception (adapter/execute! desk (random-uuid) decision)))
          (let [result (send! decision)]
            (is (= (str actor) (get-in result [:receipt :actor])))
            (is (= revision (get-in result [:receipt :id])))
            (is (= :approved (get-in result [:cases 0 :status])))
            (is (= [:decision :result :submit :result :submit]
                   (mapv :kind (get-in result [:cases 0 :history]))))
            (is (= result (send! decision)))
            (is (thrown? Exception (adapter/execute! desk (random-uuid) decision))))
          (is (empty? (r/run-balance control run)))
          (finally (process/close! desk)))
        (let [restored (process/open! opts)]
          (try
            (is (= :approved (get-in (adapter/execute! restored actor decision) [:cases 0 :status])))
            (is (thrown-with-msg? Exception #"closed"
                                  (process/decide! desk actor (parse-uuid id) (parse-uuid revision) :approved)))
            (let [next-desk (process/open! (assoc opts :replace (get-in restored [:ticket :generation])))]
              (try
                (process/submit! next-desk (parse-uuid id) {:id (random-uuid) :name "Correction"})
                (let [before (process/journal next-desk)
                      retry (adapter/execute! next-desk actor decision)
                      command (get-in retry [:receipt :command])]
                  (is (= :pending (get-in retry [:cases 0 :status])))
                  (is (= revision (get-in retry [:receipt :id])))
                  (is (= retry (adapter/execute! next-desk actor (assoc decision :command command))))
                  (is (thrown-with-msg? Exception #"conflict"
                                        (adapter/execute! next-desk actor
                                                          (assoc decision :command command :decision :rejected))))
                  (is (= before (process/journal next-desk))))
                (doseq [retry [decision edit]]
                  (is (thrown-with-msg? Exception #"stale" (adapter/execute! restored actor retry))))
                (finally (process/close! next-desk))))
            (finally (process/close! restored))))))))

(deftest scoped-host-restores-commands-without-another-grant
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-intake-" (make-array java.nio.file.attribute.FileAttribute 0)))
        actor (random-uuid) other (random-uuid)
        id (str (random-uuid))
        submit {:op :assess :event id :fields {:name "Synthetic" :summary "Enquiry"
                                              :contact "test@example.invalid"}}
        decide {:op :decide :case id :revision id :decision :approved :command (str (random-uuid))}
        committed (promise)
        notify! (fn [workflow position]
                  (when (= 4 position) (deliver committed workflow)))
        retained (atom nil)
        result (atom nil)]
    (try
      (adapter/with-host root false notify!
        (fn [dispatch!]
          (reset! retained dispatch!)
          (is (= {:error :invalid} (dispatch! nil submit)))
          (is (= {:error :invalid} (dispatch! actor (assoc submit :party other))))
          (is (= {:position 0 :cases []} (dispatch! actor {:op :list})))
          (let [a (future (dispatch! actor submit))
                b (future (dispatch! (str actor) submit))]
            (is (= :review (get-in @a [:cases 0 :status])))
            (is (= @a @b)))
          (is (= {:position 0 :cases []} (dispatch! other {:op :list})))
          (is (= {:error :invalid} (dispatch! other decide)))
          (is (= {:error :invalid} (dispatch! actor (assoc-in submit [:fields :name] "Changed"))))
          (is (= :stale (:error (dispatch! actor (assoc decide :revision (str (random-uuid)))))))
          (reset! result (dispatch! actor decide))
          (is (= (str actor) (get-in @result [:receipt :actor])))
          (is (= (adapter/workflow-id actor) (deref committed 5000 nil)))))
      (is (= {:error :unavailable} (@retained other submit)))
      (adapter/with-host root true
        (fn [dispatch!]
          (is (= @result (dispatch! actor decide)))
          (is (= :approved (get-in (dispatch! actor {:op :list}) [:cases 0 :status])))
          (is (= {:position 0 :cases []} (dispatch! other {:op :list})))))
      (ledger/with-profile root
        (fn [control run]
          (is (= {host/unit 499M} (r/run-balance control run)))))
      (finally
        (doseq [file (reverse (file-seq root))] (clojure.java.io/delete-file file true))))))

(deftest withdrawal-after-lost-acknowledgement
  (fixture/funded! {host/unit 1M}
    (fn [control run]
      (let [owner (str (random-uuid))
            peer (str (random-uuid))
            open #(ops/with-workspace control run owner {owner "Owner" peer "Colleague"}
                                      nil (constantly nil) %)
            args {:basis 0 :command (str (random-uuid)) :subject peer :relation "direct" :enabled false}
            append! journal/append!]
        (open
          (fn [workspace]
            (is (= :denied (:error (ops/invoke! workspace peer :membership args))))
            (is (= :invalid (:error (ops/invoke! workspace peer :workspace {:actor owner}))))
            (with-redefs [journal/append! (fn [desk row]
                                            (append! desk row)
                                            (throw (ex-info "lost reply" {})))]
              (is (= :unavailable (:error (ops/invoke! workspace owner :membership args)))))
            (doseq [actor [peer owner]]
              (is (not (ops/can? workspace actor :read)))
              (is (= :denied (:error (ops/invoke! workspace actor :workspace {})))))))
        (open
          (fn [workspace]
            (is (not (ops/can? workspace peer :read)))
            (is (= 1 (get-in (ops/invoke! workspace owner :membership args) [:receipt :position])))
            (is (= :conflict (:error (ops/invoke! workspace owner :membership (assoc args :enabled true)))))))))))

(deftest interrupted-detach-fences-cross-room-reads
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-links-" (make-array java.nio.file.attribute.FileAttribute 0)))
        owner (str (random-uuid))
        peer (str (random-uuid))
        append! journal/append!
        link {:destination "studio" :memory "team" :basis 0 :mode "attach" :command (str (random-uuid))}
        detach (assoc link :mode "detach" :basis 1 :command (str (random-uuid)))
        path {:room "studio" :memory "team" :generation 3}]
    (try
      (fixture/funded! {host/unit 1M}
        (fn [team run]
          (ops/with-workspace team run owner {owner "Owner" peer "Colleague"} nil (constantly nil)
            (fn [workspace]
              (let [open (fn [f]
                           (ledger/with-studio root
                             (fn [studio]
                               (ops/with-workspace studio nil owner {owner "Owner"} nil (constantly nil)
                                 #(f (assoc workspace :studio %))))))]
                (open
                 (fn [host]
                   (is (= :denied (:error (ops/invoke! host peer :link-memory link))))
                   (is (:receipt (ops/invoke! host owner :link-memory link)))
                   (is (:page (ops/invoke! host owner :document path)))
                   (is (= :denied (:error (ops/invoke! host peer :document path))))
                   (with-redefs [journal/append! (fn [desk row]
                                                   (append! desk row)
                                                   (throw (ex-info "lost reply" {})))]
                     (is (= :unavailable (:error (ops/invoke! host owner :link-memory detach)))))
                   (is (= :denied (:error (ops/invoke! host owner :document path))))
                   (is (= ["team"] (:rooms (ops/invoke! host owner :rooms {}))))
                   (is (:page (ops/invoke! host owner :workspace {})))))
                (open
                 (fn [host]
                   (is (= 2 (:version (ops/invoke! host owner :rooms {}))))
                   (is (:receipt (ops/invoke! host owner :link-memory detach)))
                   (is (= :denied (:error (ops/invoke! host owner :document path)))))))))))
      (finally
        (doseq [file (reverse (file-seq root))] (clojure.java.io/delete-file file true))))))

(defn -main []
  (System/exit (if (t/successful? (t/run-tests 'is.simm.desktop.intake-test)) 0 1)))

(deftest independent-organization-team-and-direct-membership
  (fixture/funded! {host/unit 1M}
    (fn [control run]
      (let [owner (str (random-uuid))
            alex (str (random-uuid))
            jo (str (random-uuid))
            open #(ops/with-workspace control run owner {owner "Owner" alex "Alex" jo "Jo"}
                                      nil (constantly nil) %)]
        (open
          (fn [desk]
            (let [call #(ops/invoke! desk %1 %2 %3)
                  change (fn [basis relation enabled]
                           (call owner :membership {:command (str (random-uuid)) :subject alex
                                                    :basis basis :relation relation :enabled enabled}))]
              (is (= :denied (:error (call owner :membership {:command (str (random-uuid)) :subject owner
                                                              :basis 0 :relation "direct" :enabled false}))))
              (is (= :invalid (:error (change 0 "other" true))))
              (is (:receipt (change 0 "team" true)))
              (is (= :stale (:error (change 0 "direct" false))))
              (is (:receipt (change 1 "direct" false)))
              (is (= ["team"] (:rooms (call alex :rooms {}))))
              (is (nil? (get-in (call alex :rooms {}) [:settings :memberships])))
              (is (:receipt (change 2 "team" false)))
              (is (= [] (:rooms (call alex :rooms {}))))
              (is (= :denied (:error (call alex :workspace {}))))
              (is (= :denied (:error (call alex :post {:text "test" :command (str (random-uuid))}))))
              (is (= :denied (:error (call alex :document {:room "team" :memory "team" :generation 1}))))
              (is (= ["team"] (:rooms (call jo :rooms {}))))
              (is (:receipt (change 3 "direct" true)))
              (is (:receipt (change 4 "organization" false)))
              (is (= :denied (:error (call alex :rooms {}))))
              (is (= #{"team" "direct" "organization"}
                     (set (dh/q '[:find [?r ...] :in $ ?a :where
                                  [?e :simmis.edge/subject ?a] [?e :simmis.edge/relation ?r]]
                                @(:conn desk) alex)))))))
        (open (fn [desk]
                (is (not (ops/can? desk alex :signed-in)))
                (is (ops/can? desk jo :read))
                (is (:receipt (ops/invoke! desk owner :membership
                                           {:command (str (random-uuid)) :subject alex
                                            :basis 5 :relation "organization" :enabled true})))
                (is (ops/can? desk alex :read))
                (let [policy {:command (str (random-uuid)) :basis 0 :frozen true}
                      operator (assoc desk :operator jo)
                      change (fn [basis enabled]
                               (ops/invoke! operator owner :membership
                                            {:command (str (random-uuid)) :subject alex
                                             :basis basis :relation "direct" :enabled enabled}))]
                  (is (= :denied (:error (ops/invoke! operator owner :grant-policy policy))))
                  (is (:receipt (ops/invoke! operator jo :grant-policy policy)))
                  (is (ops/can? operator alex :read))
                  (is (= :stale (:error (change 6 false))))
                  (is (:receipt (change 7 false)))
                  (is (= :denied (:error (change 8 true))))
                  (is (not (ops/can? operator alex :read))))))))))
