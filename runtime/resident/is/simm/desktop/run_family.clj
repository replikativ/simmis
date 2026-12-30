(ns is.simm.desktop.run-family
  "The owner sees the same bounded tree in chat, Activity and model-run.
   Notifications invalidate a view. The Run ledger owns the evidence."
  (:require [dvergr.agent.run :as run]))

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

(defn inspect [control id]
  ;; A control room can also see evidence belonging to forks. Descend
  ;; only through same-room structural edges, never through causal links.
  (let [root (parse-uuid id)
        rows (run/runs control {:root-run-id root :limit 32})
        visible (filter #(= (:id control) (:run/room %)) rows)
        children (group-by :run/parent visible)]
    (letfn [(branch [parent seen]
              (into []
                    (keep (fn [{:run/keys [id actor status settlement-status reason]}]
                            (when-not (seen id)
                              (let [detail (when (and (= :failed status) (keyword? reason)) (failures reason))]
                                (cond-> {:run (str id) :actor (str actor) :status status
                                         :settlement settlement-status :children (branch id (conj seen id))}
                                  detail (assoc :failure reason :failure-detail detail))))))
                    (get children parent)))]
      {:root id :limited? (= 32 (count visible))
       :children (if (some #(= root (:run/id %)) visible) (branch root #{root}) [])})))

(defn during!
  "Observe one active hire. The Dvergr callback runs under its lifecycle
   lock, so only signal the room asynchronously. Never forward event data."
  [control id notify! f]
  (let [key (random-uuid)
        lineage (atom #{(parse-uuid id)})]
    (try
      (run/watch-runs!
       key (fn [{:keys [type run]}]
             (when (and (= (:id control) (:run/room run))
                        (contains? @lineage (:run/parent run)))
               ;; Events arrive in lifecycle order, including nested hires.
               (when (= type :run/started)
                 (swap! lineage conj (:run/id run)))
               (future (notify!)))))
      (f)
      (finally (run/unwatch-runs! key)))))

(defn recent
  "Cache only settled Runs in the recent window. Empty families are common."
  [control cache entries]
  (let [previous @cache
        current (into {} (for [{:keys [run settled?]} entries :when settled?]
                           [run (or (get previous run) (inspect control run))]))]
    (reset! cache current)
    (mapv (fn [{:keys [run] :as entry}]
            (let [tree (or (get current run) (inspect control run))]
              (cond-> entry
                (or (:limited? tree) (seq (:children tree))) (assoc :family tree))))
          entries)))
