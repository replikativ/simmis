(ns is.simm.desktop.run-family
  "The owner sees the same bounded tree in chat, Activity and model-run.
   Notifications invalidate a view. The Run ledger owns the evidence."
  (:require [dvergr.agent.run :as run]
            [dvergr.room.store.datahike :as store]
            [is.simm.desktop.incident :as incident]
            [org.replikativ.spindel.host :as host])
  (:import [java.util.concurrent ArrayBlockingQueue CompletableFuture]))

(def ^:private failures
  ;; The ledger can also contain arbitrary program data and private error text.
  {:resource-allocation-failed "The helper could not reserve resources. Check its grant and the coordinator’s available balance."
   :runtime-initialization-failed "The helper could not prepare its model session."
   :world-setup-failed "The helper’s workspace could not be prepared."
   :world-setup-cancelled "Setup stopped before the helper began."
   :trigger-emission-failed "The helper’s task could not be recorded."
   :spawn-failed "The helper could not start."
   :context-limit "The request exceeded the model’s context window."
   :repeated-tool-call "The helper repeated a tool call without making progress."
   :cleanup-error "The helper could not close its session."
   :orphaned "The process stopped while the helper was running."
   :program-error "The helper’s program failed."})

(defn inspect [db room-id id]
  (let [root (parse-uuid id)
        {:keys [rows limited?]} (store/run-family-at db room-id root 32)
        children (group-by :run/parent rows)]
    (letfn [(branch [parent seen]
              (into []
                    (keep (fn [{:run/keys [id actor status settlement-status reason]}]
                            (when-not (seen id)
                              (let [detail (when (and (= :failed status) (keyword? reason)) (failures reason))]
                                (cond-> {:run (str id) :actor (str actor) :status status
                                         :settlement settlement-status :children (branch id (conj seen id))}
                                  detail (assoc :failure reason :failure-detail detail))))))
                    (get children parent)))]
      {:root id :limited? limited? :children (branch root #{root})})))

(defn during!
  "Observe one active hire. The Dvergr callback runs under its lifecycle
   lock, so only signal the room asynchronously. Never forward event data."
  [control id notify! f]
  (let [key (random-uuid)
        lineage (atom #{(parse-uuid id)})
        ;; A wake requests a fresh read. One pending wake suffices even if
        ;; more descendants change while we are notifying room members.
        queue (ArrayBlockingQueue. 1)
        closed? (volatile! false)
        drain (fn []
                (loop []
                  (when (= :wake (.take queue))
                    (try (notify!)
                         (catch Exception e (incident/report! :notify id e)))
                    (when-not (and @closed? (.isEmpty queue))
                      (recur)))))
        worker (CompletableFuture/runAsync ^Runnable drain (host/executor))]
    (try
      (run/watch-runs!
       key (fn [{:keys [type run]}]
             (when (and (= (:id control) (:run/room run))
                        (contains? @lineage (:run/parent run)))
               ;; Events arrive in lifecycle order, including nested hires.
               (when (= type :run/started)
                 (swap! lineage conj (:run/id run)))
               (.offer queue :wake))))
      (f)
      (finally
        (run/unwatch-runs! key)
        ;; No more producers. An occupied slot already wakes the worker.
        (vreset! closed? true)
        (.offer queue :stop)
        (.join worker)))))

(defn recent
  "Cache only settled Runs in the recent window. Empty families are common."
  [db room-id cache entries]
  (let [previous @cache
        current (into {} (for [{:keys [run settled?]} entries :when settled?]
                           [run (or (get previous run) (inspect db room-id run))]))]
    (when (not= current previous) (compare-and-set! cache previous current))
    (mapv (fn [{:keys [run] :as entry}]
            (let [tree (or (get current run) (inspect db room-id run))]
              (cond-> entry
                (or (:limited? tree) (seq (:children tree))) (assoc :family tree))))
          entries)))
