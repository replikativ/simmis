(ns is.simm.simulation.history-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.agent.room-context :as rc]
            [dvergr.discourse :as d]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.sandbox.interpreters :as interp]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [is.simm.simulation.history :as history]
            [is.simm.simulation.adoption :as adoption]
            [org.replikativ.foerster.weights :as weights]
            [sci.core :as sci]
            [yggdrasil.adapters.datahike :as dy]
            [yggdrasil.adapters.geschichte :as gy]))

(defn- memory [opts]
  (let [cfg (assoc opts :store {:backend :memory :id (random-uuid)})]
    (dh/create-database cfg)
    (dh/connect cfg)))

(defn- fork! [parent f]
  (let [room (d/fork-room parent {:isolation :ctx})]
    (try
      (rc/fork-ctx! parent room :author)
      (f room)
      (finally (when-not (d/settlement room) (d/discard room))))))

(defn- code [r] (gy/connection (systems/system (:ctx r) "code")))
(defn- facts [r] (:conn (systems/system (:ctx r) "facts")))
(defn- write! [r source]
  (repo/write! (code r) "policy.clj" (.getBytes ^String source "UTF-8"))
  (repo/stage-all! (code r))
  (repo/commit! (code r) {:message "policy"}))

(defn- export [r k]
  {:source (String. ^bytes (repo/read (code r) "policy.clj") "UTF-8")
   :facts (set (dh/q '[:find [?x ...] :where [_ :case/name ?x]] @(facts r)))
   :interpreter (sci/eval-string* (interp/own k (:ctx r)) "threshold")})

(def human {:kind :human :actor :owner :reason "Needs a second reviewer"})
(def reviewer {:kind :agent :actor :reviewer :reason "Failed case"})
(def smc {:kind :smc :actor :inner-filter :reason "No offspring"
          :run :inner :particle 4 :round 2 :log-weight -3.0})

(defn experiment! [archive]
  (let [root (d/room (keyword (str "review-" (random-uuid))) (ctx/world))
        git (memory gs/repository-options)
        kb (memory {:schema-flexibility :write :commit-graph? true :keep-history? true})]
    (try
      (repo/init! git {:name "code"})
      (dh/transact kb [{:db/ident :case/name :db/valueType :db.type/string
                        :db/cardinality :db.cardinality/one}])
      (systems/register! (:ctx root) (gy/create git {:system-name "code"}) :repo)
      (systems/register! (:ctx root) (dy/create kb {:system-name "facts"}) :kb)
      (write! root "(defn allow? [x] (< x threshold))")
      (let [k (:sci-component (rc/ensure-ctx! root :author {:budget-dollars 1.0}))
            evaluate #(sci/eval-string* (interp/own k (:ctx %1)) %2)]
        (evaluate root "(def threshold 10)")
        (let [base (history/capture! archive root {} (export root k))]
          (fork! root
            (fn [outer]
              (is (= 10 (evaluate outer "threshold")))
              (evaluate outer "(def threshold 20)")
              (dh/transact (facts outer) [{:case/name "boundary"}])
              (write! outer "(defn allow? [x] (<= x threshold))")
              (let [parent (history/capture! archive outer {:fork (:id base)} (export outer k))]
                (fork! outer
                  (fn [inner]
                    (is (= 20 (evaluate inner "threshold")))
                    (let [links {:fork (:id parent) :within (:id parent)}
                          a (history/capture! archive inner links (export inner k))]
                      (history/assert-current! archive a inner (export inner k))
                      (evaluate inner "(def threshold 30)")
                      (is (= (:storage-token a) (forks/state-token inner)))
                      (is (thrown? Exception (history/assert-current! archive a inner (export inner k))))
                      (let [b (history/capture! archive inner {:revision (:id a)} (export inner k))]
                        (history/record! archive b :reject smc)
                        (history/record! archive b :reject reviewer)
                        (is (= #{:interpreter} (set (keys (history/changes archive (:id a) (:id b))))))))))
                (is (= 20 (evaluate outer "threshold")))
                (history/record! archive parent :reject human))))
          (is (= (history/read-cut archive (:id base)) (export root k)))
          (is (thrown? Exception (history/capture! archive root {:revision (random-uuid)} {:a 1})))))
      (finally (d/close-room! root) (dh/release git) (dh/release kb)))))

(defn verify! [archive]
  (let [{:keys [nodes edges events]} (history/graph archive)
        [base parent _ candidate] nodes
        body (history/read-cut archive (:id candidate))]
    (is (= 4 (count nodes)))
    (is (= [:smc :agent :human] (mapv :kind events)))
    (is (= {:fork 2 :within 1 :revision 1} (frequencies (map :relation edges))))
    (is (every? :retained? nodes))
    (is (= #{:facts :source :interpreter}
           (set (keys (history/changes archive (:id base) (:id candidate))))))
    (is (= {:source "(defn allow? [x] (<= x threshold))"
            :facts #{"boundary"} :interpreter 30} body))
    ;; Only this known fixture has an approved reconstruction recipe.
    (is (true? (sci/eval-string (str (:source body) " (allow? 30)")
                                {:bindings {'threshold (:interpreter body)}})))
    (is (thrown? Exception (history/record! archive (assoc parent :token (:token base)) :reject reviewer)))
    (history/record! archive parent :release human)
    (is (nil? (history/read-cut archive (:id parent))))
    (is (= body (history/read-cut archive (:id candidate))))
    (is (thrown? Exception (history/record! archive parent :release human)))
    (let [after (history/graph archive)]
      (is (= edges (:edges after)))
      (is (= [true false true true] (mapv :retained? (:nodes after))))
      (is (= [:reject :reject :reject :release] (mapv :op (:events after)))))))

(deftest nested-review
  (let [archive (history/install! (memory {:schema-flexibility :write}))]
    (try (experiment! archive) (verify! archive)
         (finally (dh/release archive)))))

(defn -main
  "Run write and reopen in different JVMs with the same empty scratch directory."
  [phase path]
  (let [cfg {:store {:backend :file :path path
                     :id (java.util.UUID/nameUUIDFromBytes (.getBytes ^String path "UTF-8"))}
             :schema-flexibility :write :keep-history? false}
        step (case phase "write" experiment! "reopen" verify!)]
    (when (= step experiment!) (dh/create-database cfg))
    (let [conn (dh/connect cfg)]
      (binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]
        (try (step (history/install! conn))
             (finally (dh/release conn)))
        (println phase @clojure.test/*report-counters*)
        (System/exit (if (clojure.test/successful? @clojure.test/*report-counters*) 0 1))))))

(deftest nested-resampling
  (let [archive (history/install! (memory {:schema-flexibility :write}))
        root (d/room (keyword (str "population-" (random-uuid))) (ctx/world))
        capture #(history/capture! archive %1 %2 {:particle %3})]
    (try
      (let [base (capture root {} :root)]
        (fork! root
          (fn [outer]
            (let [scope (capture outer {:fork (:id base)} :outer)
                  links {:fork (:id scope) :within (:id scope)}
                  particles (mapv (fn [i] (fork! outer #(capture % links i))) [0 1])
                  indices (weights/systematic-resample [0.0 1.0] 2)]
              (is (= [1 1] indices))
              (doseq [[i p] (map-indexed vector particles)
                      :when (not (some #{i} indices))]
                (history/record! archive p :reject
                                 (assoc (dissoc smc :log-weight) :particle i :weight 0.0 :round 1)))
              (doseq [idx indices]
                (let [source (:id (particles idx))
                      value (:particle (history/read-cut archive source))]
                  (fork! outer #(capture % (assoc links :resampled-from source) value))))
              (let [{:keys [edges events]} (history/graph archive)
                    offspring (filter #(= :resampled-from (:relation %)) edges)]
                (is (= [(:id (first particles))] (mapv :cut events)))
                (is (= 0 (:particle (history/read-cut archive (:cut (first events))))))
                (is (= 2 (count (set (map :to offspring)))))
                (let [g (history/graph archive)
                      id (:to (first offspring))
                      lineage (history/ancestry g id)]
                  (is (= [(:id base) (:id scope) (:id (second particles)) id]
                         (mapv :id (:nodes lineage))))
                  (is (empty? (:events lineage)))
                  (is (= [(:id (second particles)) id]
                         (mapv :id (:nodes (history/ancestry g id #{:resampled-from}))))))
                (is (= #{(:id (second particles))} (set (map :from offspring))))
                (is (every? #(= 1 (:particle (history/read-cut archive (:to %)))) offspring)))))))
      (finally (d/close-room! root) (dh/release archive)))))

(deftest approved-store-merge-does-not-adopt-the-interpreter
  (let [archive (history/install! (memory {:schema-flexibility :write}))
        root (d/room (keyword (str "merge-" (random-uuid))) (ctx/world))
        kb (memory {:schema-flexibility :write :commit-graph? true :keep-history? true})]
    (try
      (dh/transact kb [{:db/ident :case/name :db/valueType :db.type/string
                        :db/cardinality :db.cardinality/one}])
      (systems/register! (:ctx root) (dy/create kb {:system-name "facts"}) :kb)
      (let [k (:sci-component (rc/ensure-ctx! root :author {:budget-dollars 1.0}))
            evaluate #(sci/eval-string* (interp/own k (:ctx %1)) %2)
            export! (fn [r] {:interpreter (evaluate r "threshold")
                             :facts (set (dh/q '[:find [?x ...] :where [_ :case/name ?x]] @(facts r)))})]
        (evaluate root "(def threshold 10)")
        (let [base (history/capture! archive root {} (export! root))]
          (fork! root
            (fn [child]
              (evaluate child "(def threshold 20)")
              (dh/transact (facts child) [{:case/name "added"}])
              (let [cut (history/capture! archive child {:fork (:id base)} (export! child))]
                (history/record! archive cut :approve (assoc human :reason "Adopt facts"))
                (is (= :open (d/fork-status child)))
                (history/assert-current! archive cut child (export! child))
                (d/merge-room root child)
                (is (= :merged (:op (d/settlement child))))
                (let [after (history/capture! archive root {:revision (:id base) :merged-from (:id cut)}
                                              (export! root))]
                  (is (= {:interpreter 10 :facts #{"added"}} (history/read-cut archive (:id after))))
                  (is (= #{:interpreter} (set (keys (history/changes archive (:id cut) (:id after))))))))))))
      (finally (d/close-room! root) (dh/release kb) (dh/release archive)))))

(defn- working-value [room text]
  (let [context (rc/lookup (:id room) :author)]
    (sci/eval-string* (interp/own (:sci-component context) (:ctx room)) text)))

(deftest reviewed-code-and-convergent-evidence
  (doseq [mode [:reload :reset]]
    (let [archive (history/install! (memory {:schema-flexibility :write}))
          root (d/room (keyword (str "adoption-" (random-uuid))) (ctx/world))
          git (memory gs/repository-options)
          opts {:budget-dollars 1.0}
          evidence (adoption/evidence root (random-uuid))
          [seed local remote rejected] (repeatedly 4 random-uuid)
          snapshot (fn [r] {:sources (adoption/sources r '[policy])
                            :evidence (adoption/export-evidence r evidence)})]
      (try
        (repo/init! git {:name "code"})
        (systems/register! (:ctx root) (gy/create git {:system-name "code"}) :repo)
        (write! root "(ns policy) (defn score [] 1)")
        (rc/ensure-ctx! root :author opts)
        (adoption/activate! root :author opts :reload (:sources (snapshot root)))
        (working-value root "(def scratch 42) (def old-score policy/score)")
        (adoption/observe! root evidence seed)
        (fork! root #(adoption/observe! % evidence rejected))
        (let [base (history/capture! archive root {} (snapshot root))
              [proposal settled decision]
              (fork! root
                (fn [child]
                  (write! child "(ns policy) (defn score [] 2)")
                  (working-value child "(def scratch 99)")
                  (adoption/observe! child evidence remote)
                  (adoption/observe! root evidence local)
                  (is (= #{seed remote} (get-in (snapshot child) [:evidence :ids])))
                  (is (= #{seed local} (get-in (snapshot root) [:evidence :ids])))
                  (let [cut (history/capture! archive child {:fork (:id base)} (snapshot child))
                        decision (history/record! archive cut :approve
                                                  (assoc human :reason "Adopt reviewed policy and evidence"
                                                         :mode mode :target :author))]
                    (is (thrown-with-msg? Exception #"unconfirmed"
                                          (adoption/finish! archive root child evidence (:id decision) opts)))
                    (history/assert-current! archive cut child (snapshot child))
                    (d/merge-room root child)
                    (is (= :merged (:op (d/settlement child))))
                    [cut child decision])))
              reviewed (history/read-cut archive (:id proposal))
              publish! #(adoption/join-evidence! root evidence (:evidence reviewed))]
          (is (= [1 42] (working-value root "[(policy/score) scratch]")))
          (is (thrown-with-msg? Exception #"source-drift"
                                (adoption/activate! root :author opts mode
                                                    (:sources (history/read-cut archive (:id base))))))
          (is (= 42 (working-value root "scratch")))
          (is (thrown-with-msg? Exception #"incompatible-evidence"
                                (adoption/join-evidence! root evidence
                                                         (assoc (:evidence reviewed) :scope (random-uuid)))))
          (let [result (adoption/finish! archive root settled evidence (:id decision) opts)
                after (history/capture! archive root {:revision (:id base) :merged-from (:id proposal)}
                                        (merge (snapshot root) result))]
            (is (= #{seed local remote} (get-in result [:evidence :ids]) (:ids (publish!))))
            (is (= {:mode mode :agent :author :libraries '[policy] :status :loaded}
                   (:activation (history/read-cut archive (:id after)))))
            (is (= 2 (working-value root "(policy/score)")))
            (if (= mode :reload)
              (is (= [42 1] (working-value root "[scratch (old-score)]")))
              (is (= [nil nil] (working-value root "[(resolve 'scratch) (resolve 'old-score)]"))))))
        (finally (d/close-room! root) (dh/release git) (dh/release archive))))))

(deftest failed-activation-is-visible
  (let [root (d/room (keyword (str "failed-" (random-uuid))) (ctx/world))
        git (memory gs/repository-options)
        opts {:budget-dollars 1.0}]
    (try
      (repo/init! git {:name "code"})
      (systems/register! (:ctx root) (gy/create git {:system-name "code"}) :repo)
      (write! root "(ns policy) (def x 1) (throw (ex-info \"failed\" {}))")
      (rc/ensure-ctx! root :author opts)
      (is (thrown-with-msg? Exception #"Activation incomplete"
                            (adoption/activate! root :author opts :reload (adoption/sources root '[policy]))))
      (is (= :loaded (:status (adoption/activate! root :author opts :reset []))))
      (is (nil? (working-value root "(resolve 'policy/x)")))
      (finally (d/close-room! root) (dh/release git)))))
