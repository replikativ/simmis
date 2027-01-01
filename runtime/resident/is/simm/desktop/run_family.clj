(ns is.simm.desktop.run-family
  "The owner sees the same bounded tree in chat, Activity and model-run.
   Notifications invalidate a view. The Run ledger owns the evidence."
  (:require [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.rooms.completion :as completion]
            [is.simm.desktop.incident :as incident]
            [org.replikativ.spindel.core :as sp]))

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
  "Keep family edges in lifecycle order. Only the wake coalesces. The room
   owns the reader and the worker drains it before publishing the result."
  [{:keys [ctx] :as control} id notify! f]
  (let [key (random-uuid)
        lineage (atom #{(parse-uuid id)})
        pending? (atom false)
        changes (sp/stream ctx {:capacity 1})
        tail (sp/position changes)
        joined (promise)
        reader (d/spawn-in!
                control
                #(sp/task
                  (loop [p tail]
                    (when-let [[_ next] (sp/await p)]
                      ;; An event during notify! must wake us once more.
                      (reset! pending? false)
                      (sp/offload (fn []
                                    (try (notify!)
                                         (catch Exception e (incident/report! :notify id e)))))
                      (recur next)))))]
    (sp/on-joined reader #(deliver joined true))
    (try
      (run/watch-runs!
       key (fn [{:keys [type run]}]
             (when (and (= (:id control) (:run/room run))
                        (contains? @lineage (:run/parent run)))
               (when (= type :run/started)
                 (swap! lineage conj (:run/id run)))
               ;; Never enter a world under the lifecycle lock. Explicitly
               ;; target the room even when the event came from a fork.
               (when (compare-and-set! pending? false true)
                 (try
                   (sp/send-world! ctx
                     #(when-not (= :accepted (sp/offer! changes true))
                        (reset! pending? false)))
                   (catch Exception e
                     (reset! pending? false)
                     (throw e)))))))
      (f)
      (finally
        (run/unwatch-runs! key)
        (try (sp/close! changes)
             (catch clojure.lang.ExceptionInfo e
               (when-not (= ::sp/released (:type (ex-data e))) (throw e)))
             (finally (completion/wait! joined)))))))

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
