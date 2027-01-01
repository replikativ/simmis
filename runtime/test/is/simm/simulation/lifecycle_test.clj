(ns is.simm.simulation.lifecycle-test
  "C1 experiments. No live scheduler, provider, or business effects."
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.room.store.datahike :as store]
            [dvergr.room.resident :as resident]
            [dvergr.rooms.scheduler :as scheduler]
            [dvergr.scheduler.schema :as schema]))

(defn- database [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :value-caps :default :keep-history? false :schema-flexibility :write}]
    (dh/create-database cfg)
    (try (f cfg) (finally (dh/delete-database cfg)))))

(defn- connected [cfg f]
  (let [conn (dh/connect cfg)]
    (try (f conn) (finally (dh/release conn)))))

(defn- with-resident [cfg workflow opts f]
  (connected cfg
    (fn [conn]
      (let [r (resident/open! (assoc opts :storage {:conn conn :workflow workflow}))]
        (try (f r) (finally (resident/close! r)))))))

;; The test driver stands in for trusted approval and clock inputs. A resident
;; can suggest work. Its returned values confer no dispatch authority.
(defn- program [handler]
  (str "(require '[org.replikativ.spindel.core :as sp] '[room :as room])
        (sp/task
         (loop [xs inbox s initial]
           (when-let [[e tail] (sp/await xs)]
             (let [[state result]
                   (case (:kind e)
                     :request [:waiting :propose-schedule]
                     :approve (if (= :waiting s) [:enabled :accepted] [s :ignored])
                     :tick [s (if (= :enabled s) [" (pr-str handler) " (:id e)] :ignored)])]
               (room/commit (:id e) state result)
               (recur tail state)))))"))

(deftest approval-across-reopen-and-revision
  (database
   (fn [cfg]
     (let [workflow (random-uuid)
           opts {:source (program :var) :initial :idle :revision :one
                 :preference 1 :timeout-ms 10000 :grant {:room :desk :actor :lead :operations {}}}
           revised (assoc opts :source (program :mira) :revision :two)
           event (fn [kind day] {:id (random-uuid) :kind kind :day day})
           request (event :request 0)
           early (event :tick 1)
           first-slot (event :tick 31)
           next-slot (event :tick 32)]
       (with-resident cfg workflow opts
         (fn [r]
           (is (= :propose-schedule (resident/step! r request)))
           (is (= :ignored (resident/step! r early)))))
       (with-resident cfg workflow opts
         (fn [r]
           (is (= :waiting (:state (resident/observe r))))
           (is (= :accepted (resident/step! r (event :approve 30))))
           (is (= :ignored (resident/step! r early)))
           (is (= [:var (:id first-slot)] (resident/step! r first-slot)))
           (resident/replace! r :one revised)))
       (with-resident cfg workflow revised
         (fn [r]
           ;; A delayed old delivery must never invoke the replacement.
           (is (= :dvergr.room.continuation/conflict
                  (try (resident/step! r first-slot)
                       (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
           (is (= 4 (:position (resident/observe r))))
           (is (= [:mira (:id next-slot)] (resident/step! r next-slot)))
           (is (= 5 (:position (resident/observe r))))))))))

(defn code-handoff
  "Interrupt after due selection, before starting the returned child. Report
   what the clock can recover after releasing and reopening the connection."
  []
  (database
   (fn [cfg]
     (let [due (java.util.Date. 4102444800000)
           id (random-uuid)
           fire (fn [conn metadata]
                  (let [room (d/make-room {:id :desk :ctx (ctx/world) :store (store/make conn)
                                           :meta metadata})]
                    (try
                      (mapv :schedule/id (scheduler/fire-due! room due))
                      (finally (d/close-room! room)))))]
       (connected cfg
         (fn [conn]
           (dh/transact conn schema/schema)
           (dh/transact conn [{:schedule/id id :schedule/active? true
                               :schedule/agent-id :var :schedule/code "(+ 1 2)"
                               :schedule/kind :interval :schedule/interval-ms 60000
                               :schedule/next-fire due}])
           (is (empty? (fire conn {:forked-from :parent})))
           (is (empty? (fire conn {:run-world? true})))
           (is (= [id] (fire conn {})))))
       (connected cfg
         (fn [conn]
           (let [row (dh/pull @conn '[*] [:schedule/id id])]
             (is (= id (:schedule/id row)))
             {:advanced? (= due (:schedule/last-run row))
              :redelivered? (= [id] (fire conn {}))})))))))

(deftest clock-isolation-and-handoff-probe
  (is (= {:advanced? false :redelivered? true} (code-handoff))))
