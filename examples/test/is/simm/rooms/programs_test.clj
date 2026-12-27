(ns is.simm.rooms.programs-test
  (:require [clojure.test :as t :refer [is deftest]]
            [dvergr.resource :as r]
            [dvergr.agent.run :as run]
            [dvergr.resource.lifecycle :as lifecycle]
            [is.simm.examples.funding :as funding]
            [is.simm.examples.team-host :as team]
            [is.simm.simulation.room-test]
            [org.replikativ.spindel.core :as sp]
            [is.simm.rooms.evolution-host :as evolution]
            [dvergr.room.resident :as resident]
            [is.simm.rooms.team-host :as assignments]
            [is.simm.rooms.host :as rooms]
            [is.simm.simulation.coupled :as coupled]
            [is.simm.simulation.coupled-test :as basin]
            [is.simm.simulation.history :as history]
            [is.simm.simulation.search :as search]
            [is.simm.simulation.search-test :as fixture]))

(defn- with-basin-campaign [body]
  (fixture/with-stores nil :install
    (fn [archive control _]
      (r/install-unit! control {:symbol search/unit :precision 0})
      (funding/seed! control {search/unit 12M} 100M)
      (basin/with-basin
       (fn [system]
         (let [snapshot (coupled/checkpoint system)
               base (:id (history/capture! archive (get-in system [:networks basin/west :room]) {} snapshot))
               policy (first (get-in snapshot [:members basin/board :room/schema :components]))
               campaign {:id base :board basin/board :policy policy
                         :candidates [{:actor :conservation :changes {}}
                                      {:actor :supply
                                       :changes {basin/board (assoc-in policy [:dynamics :schedules 0 :rule] :open/v1)}}]}]
           (body (fixture/host archive control base) campaign)
           (is (= snapshot (coupled/checkpoint system)))
           (is (= 100M (get (r/balance control) r/microdollars)))))))))

(defn- units [room run] (get (if run (r/run-balance room run) (r/balance room)) search/unit 0M))

(deftest two-generations
  (with-basin-campaign
    (fn [{:keys [control archive base] :as context} campaign]
      (let [original (atom nil)
            [first-gen second-gen]
            (funding/with-run! control nil {search/unit 10M}
              (fn [parent]
                (let [result (funding/with-run! control parent {search/unit 8M}
                               (fn [payer]
                                 (reset! original payer)
                                 (is (= [2M 2M 8M] (mapv #(units control %) [nil parent payer])))
                                 (evolution/evolve! context campaign :add-auditor payer)))]
                  (is (= 4M (units control parent)))
                  result)))
            [winner loser] (:trials first-gen)
            child (:id (first (:trials second-gen)))
            graph (history/graph archive)]
        (is (= [(:id winner) (:id winner)] (:parents first-gen)))
        (is (= [4M 2M] (mapv #(get-in % [:receipt :resources search/unit]) [first-gen second-gen])))
        (is (= [@original @original] (mapv #(get-in % [:receipt :payer]) [first-gen second-gen])))
        (is (= 6M (units control nil)))
        (is (= [(:id loser)] (mapv :cut (:events graph))))
        (is (some? (history/read-cut archive (:id loser))))
        (is (= #{base (:id winner) child} (set (map :id (:nodes (history/ancestry graph child))))))
        (is (= [:clerk :auditor]
               (mapv :address (get-in (history/read-cut archive child)
                                      [:design :members basin/board :room/schema :components 0 :speakers]))))
        (doseq [k [:engine-revision :rules-revision :objective]]
          (is (thrown-with-msg? Exception #"changed-interpreter"
                                (evolution/evolve! (assoc context k :changed) campaign :add-auditor :replay))))
        (funding/with-run! control nil {search/unit 1M}
          (fn [successor]
            (let [retry (evolution/evolve! (assoc context :score (fn [_] (throw (ex-info "Repeated" {}))))
                                           campaign :add-auditor successor)]
              (is (= [:duplicate :duplicate] (mapv #(get-in % [:receipt :status]) retry)))
              (is (= [@original @original] (mapv #(get-in % [:receipt :payer]) retry)))
              (is (= 1M (units control successor)))
              (is (= graph (history/graph archive))))))
        (let [retained history/retained-trials]
          (with-redefs [history/retained-trials
                        (fn [& args] (assoc-in (apply retained args) [0 :utility] 999))]
            (is (thrown-with-msg? Exception #"unconfirmed"
                                  (evolution/evolve! context campaign :add-auditor :replay)))))
        (history/record! archive (first (filter #(= (:id loser) (:id %)) (:nodes graph)))
                         :release {:kind :human :actor :manager :reason "Release fixture"})
        (is (thrown-with-msg? Exception #"released"
                              (evolution/evolve! context campaign :add-auditor :replay)))
        (is (= 6M (units control nil)))))))

(deftest no-implicit-room-funding
  (with-basin-campaign
    (fn [{:keys [control archive] :as context} campaign]
      (let [calls (atom 0)
            evolve #(evolution/evolve! (assoc context :score (fn [_] (swap! calls inc))) campaign :review %)]
        (is (thrown-with-msg? Exception #"Managed campaign required"
                              (team/bind-team {} {:context context})))
        (let [allocate! r/allocate-run!]
          (with-redefs [r/allocate-run! (fn [& args]
                                          (apply allocate! args)
                                          (throw (ex-info "Lost grant acknowledgement" {})))]
            (is (thrown-with-msg? Exception #"Lost grant"
                                  (funding/with-run! control nil {search/unit 1M} evolve)))))
        (is (= 12M (units control nil)))
        (is (thrown? Exception (evolve nil)))
        (is (thrown-with-msg? Exception #"replay-miss" (evolve :replay)))
        (funding/with-run! control nil {search/unit 3M}
          (fn [payer]
            (is (thrown-with-msg? Exception #"insufficient-grant" (evolve payer)))
            (is (= 3M (units control payer)))))
        (is (zero? @calls))
        (is (= 12M (units control nil)))
        (is (= 1 (count (:nodes (history/graph archive)))))))))

(deftest cancellation-holds-the-family-until-scoring-exits
  (with-basin-campaign
    (fn [{:keys [control archive] :as context} campaign]
      (let [entered (promise) release (promise) interrupted (promise)
            slow (fn [trajectory]
                   (deliver entered true)
                   (loop []
                     (when (= :interrupted (try (deref release 30000 nil)
                                                (catch InterruptedException _ :interrupted)))
                       (deliver interrupted true)
                       (recur)))
                   (fixture/utility trajectory))]
        (funding/with-run! control nil {search/unit 9M}
          (fn [parent]
            (funding/with-run! control parent {search/unit 7M}
              (fn [payer]
                (let [job (future (try (evolution/evolve! (assoc context :score slow) campaign :add-auditor payer)
                                       (catch Exception _ :cancelled)))]
                  (try
                    (is (true? (deref entered 15000 false)))
                    (is (= 3M (units control payer)))
                    (run/cancel-run! parent)
                    (is (true? (deref interrupted 5000 false)))
                    (doseq [id [payer parent]]
                      (let [wallet (r/run-wallet-id id)]
                        (lifecycle/close-wallet! control wallet)
                        (is (= :pending (:state (lifecycle/await-closed! control wallet 50))))))
                    (is (not (realized? job)))
                    (finally (deliver release true)))
                  (is (= :cancelled (deref job 15000 :timeout))))))))
        (is (= 8M (units control nil)))
        (is (= 1 (count (:nodes (history/graph archive)))))
        (funding/with-run! control nil {search/unit 6M}
          (fn [payer]
            (is (thrown-with-msg? Exception #"uncertain"
                                  (evolution/evolve! context campaign :add-auditor payer)))
            (is (= 6M (units control payer)))))))))

(deftest missing-capability
  (let [session (resident/open! (assoc (rooms/resident :team (rooms/source :team) {} nil) :initial []))]
    (try
      (is (thrown-with-msg? Exception #"Operation denied"
                            (resident/step! session {:id (random-uuid) :request [:consult :water]})))
      (is (= 0 (:position (resident/observe session))))
      (finally (resident/close! session)))))

(deftest assignment-stream-retains-state-across-replacement
  (let [requests [[:consult :water] [:replace :lead :consensus] [:consult :sources] [:done]]
        position (atom 0)
        current #(nth requests @position)
        seen (atom [])
        bindings {:assignment #(vector (random-uuid) (current))
                  :ask (fn [_ _] (current))
                  :step! (fn [request] (swap! seen conj request) :installed)
                  :ack! (fn [_] (swap! position inc))}]
    (is (= [[:consult :water] [:replace :lead] [:consult :sources] [:done]]
           (assignments/campaign! bindings (constantly false))))
    (is (= (pop requests) @seen))
    (reset! position 0)
    (reset! seen [])
    (is (= [[:consult :water] [:replace :lead]]
           (assignments/campaign! bindings #(= :replace (first %)))))
    (is (= 1 @position))
    (is (= (subvec requests 0 2) @seen))
    (is (thrown-with-msg? Exception #"Stale or unauthorized"
                          (assignments/campaign! (assoc bindings :ask (fn [_ _] [:done]))
                                                 (constantly false))))
    (is (= (subvec requests 0 2) @seen))))

(deftest assignment-requires-execution-before-acknowledgement
  (let [request [:consult :water]
        acknowledged (atom [])
        bindings {:assignment #(vector (random-uuid) request)
                  :ack! #(swap! acknowledged conj %)}]
    (with-redefs [rooms/source (constantly
                                 "(require '[org.replikativ.spindel.core :as sp] '[room :as room])
                                  (sp/task
                                    (let [[event] (sp/await inbox)]
                                      (room/perform :ack (:request event))
                                      (room/commit (:id event) [] :completed)))")]
      (is (thrown-with-msg? Exception #"Missing completed action"
                            (assignments/campaign! bindings (constantly false)))))
    (is (empty? @acknowledged))))

(defn -main []
  (let [result (t/run-tests 'is.simm.rooms.programs-test 'is.simm.simulation.room-test)]
    (System/exit (if (t/successful? result) 0 1))))
