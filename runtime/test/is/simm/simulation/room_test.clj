(ns is.simm.simulation.room-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.agent.room-context :as rc]
            [dvergr.discourse :as d]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.sandbox.interpreters :as interp]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [is.simm.simulation.history :as history]
            [is.simm.simulation.room :as room]
            [sci.core :as sci]
            [yggdrasil.adapters.geschichte :as gy]
            [yggdrasil.adapters.datahike :as dy]))

(def schema
  {:version 1
   :components [{:id :code :kind :workspace :libraries '[policy]}
                {:id :facts :kind :store :system "facts"}
                {:id :writer :kind :sci :workspace :code :agent :author}
                {:id :checker :kind :sci :workspace :code :agent :critic}
                {:id :tests :kind :evidence :scope #uuid "1840ff43-a715-4348-83a1-d0d96f222de3"}
                {:id :requests :kind :pending}]})

(def modes {:writer :reload :checker :reset})

(deftest closed-schema
  (is (= [:native :native :choose :choose :join :require-empty]
         (mapv #(get-in % [:policy :merge]) (room/plan schema))))
  (doseq [bad [(assoc schema :version 2)
               (assoc-in schema [:components 2 :merge] :join)
               (assoc-in schema [:components 2 :workspace] :requests)
               (assoc-in schema [:components 3 :agent] :author)
               (assoc-in schema [:components 3 :id] :writer)
               (assoc-in schema [:components 4 :kind] :unknown)]]
    (is (thrown? clojure.lang.ExceptionInfo (room/plan bad)))))

(defn- database [options]
  (let [cfg (assoc options :store {:backend :memory :id (random-uuid)})]
    (dh/create-database cfg)
    (dh/connect cfg)))

(defn- write! [r version]
  (let [git (gy/connection (systems/system (:ctx r) "code"))
        source (str "(ns policy) (defn score [] " version ")")]
    (repo/write! git "policy.clj" (.getBytes source "UTF-8"))
    (repo/stage-all! git)
    (repo/commit! git {:message "policy"})))

(defn- value [r agent code]
  (let [c (rc/lookup (:id r) agent)]
    (sci/eval-string* (interp/own (:sci-component c) (:ctx r)) code)))

(defn- with-child [parent f]
  (let [child (room/fork! parent)]
    (try (f child)
         (finally (when-not (d/settlement (:room child)) (d/discard (:room child)))))))

(defn- approve! [archive cut choices]
  (:id (history/record! archive cut :approve
                        {:kind :human :actor :owner :reason "Checked both agents" :modes choices})))

(defn- run-example [archive root]
  (let [pending (atom #{})
        options {:author {:budget-dollars 1.0} :critic {:budget-dollars 1.0}}
        host {:options options :readers {:requests (fn [_] @pending)}}
        parent (room/bind! root schema host)
        evidence (random-uuid)]
    (room/start! parent)
    (is (thrown-with-msg? Exception #"already-started" (room/start! parent)))
    (doseq [agent (keys options)]
      (is (= 1 (value root agent "(policy/score)")))
      (value root agent "(def scratch 7)"))
    (let [base (history/capture! archive root {} (room/export parent))]
      (with-child parent
        (fn [child]
          (let [r (:room child)
                sub (history/capture! archive r {:fork (:id base)} (room/export child))]
            (with-child child
              (fn [nested]
                (is (= 7 (value (:room nested) :critic "scratch")))
                (room/observe! nested :tests (random-uuid))
                (let [loser (history/capture! archive (:room nested) {:fork (:id sub)} (room/export nested))]
                  (history/record! archive loser :reject
                                   {:kind :agent :actor :critic :reason "Unverified"}))))
            (is (= #{} (get-in (room/export child) [:tests :ids])))
            (write! r 2)
            (dh/transact (:conn (systems/system (:ctx r) "facts")) [{:case/name "verified"}])
            (room/observe! child :tests evidence)
            (let [cut (history/capture! archive r {:revision (:id sub)} (room/export child))
                  decision (approve! archive cut modes)]
              (is (thrown-with-msg? Exception #"incomplete-choices"
                                    (room/review! archive parent child
                                                  (approve! archive cut {:writer :reset}))))
              (reset! pending #{(random-uuid)})
              (is (thrown-with-msg? Exception #"unresolved" (room/review! archive parent child decision)))
              (reset! pending #{})
              (room/review! archive parent child decision)
              (d/merge-room root r)
              (let [result (room/finish! archive parent child decision)
                    after (history/capture! archive root {:revision (:id base) :merged-from (:id cut)}
                                            (room/export parent))
                    body (history/read-cut archive (:id after))]
                (is (= [:reload :reset] (mapv :mode (:activations result))))
                (is (= [7 2] (value root :author "[scratch (policy/score)]")))
                (is (= [nil 2] (value root :critic "[(resolve 'scratch) (policy/score)]")))
                (is (= #{evidence} (get-in body [:tests :ids])))
                (doseq [bad [(dissoc body :tests) (assoc body :facts "stale")
                             (assoc body :requests #{(random-uuid)})
                             (assoc-in body [:tests :scope] (random-uuid))]]
                  (is (thrown? clojure.lang.ExceptionInfo (room/recover! parent bad)))
                  (is (= 7 (value root :author "scratch"))))
                body))))))))

(defn- with-root [git kb f]
  (let [r (d/room (keyword (str "schema-" (random-uuid))) (ctx/world))]
    (try
      (systems/register! (:ctx r) (gy/create git {:system-name "code"}) :repo)
      (systems/register! (:ctx r) (dy/create kb {:system-name "facts"}) :kb)
      (f r)
      (finally (d/close-room! r)))))

(defn- seed! [archive git kb]
  (repo/init! git {:name "code"})
  (dh/transact kb [{:db/ident :case/name :db/valueType :db.type/string
                    :db/cardinality :db.cardinality/one}])
  (with-root git kb (fn [root] (write! root 1) (run-example archive root))))

(defn- reopen! [archive git kb]
  (let [cut (last (:nodes (history/graph archive)))
        body (history/read-cut archive (:id cut))]
    (is (some? (get-in cut [:links :merged-from])))
    (is (= #{"verified"} (set (dh/q '[:find [?x ...] :where [_ :case/name ?x]] @kb))))
    (with-root git kb
      (fn [r]
        (let [binding (room/bind! r schema {:options {:author {} :critic {}}
                                            :readers {:requests (constantly #{})}})]
          (is (= [:reset :reset] (mapv :mode (:activations (room/recover! binding body)))))
          (is (= [nil 2] (value r :author "[(resolve 'scratch) (policy/score)]")))
          (is (= body (room/export binding))))))))

(def kb-options {:schema-flexibility :write :keep-history? true :commit-graph? true})

(deftest nested-review-and-recovery
  (let [archive (history/install! (database {:schema-flexibility :write}))
        git (database gs/repository-options)
        kb (database kb-options)]
    (try (seed! archive git kb) (reopen! archive git kb)
         (finally (dh/release kb) (dh/release git) (dh/release archive)))))

(defn -main [phase path]
  (let [step (case phase "write" seed! "reopen" reopen!)
        file (fn [name opts]
               (let [p (str path "/" name)]
                 (assoc opts :store {:backend :file :path p
                                     :id (java.util.UUID/nameUUIDFromBytes (.getBytes p "UTF-8"))})))
        configs [(file "archive" {:schema-flexibility :write :keep-history? false})
                 (gs/repository-config (str path "/repository"))
                 (file "kb" kb-options)]]
    (when (= phase "write") (doseq [cfg configs] (dh/create-database cfg)))
    (let [[archive git kb] (mapv dh/connect configs)]
      (binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]
        (try (step (history/install! archive) git kb)
             (finally (dh/release kb) (dh/release git) (dh/release archive)))
        (println phase @clojure.test/*report-counters*)
        (System/exit (if (clojure.test/successful? @clojure.test/*report-counters*) 0 1))))))
