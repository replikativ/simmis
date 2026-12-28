(ns is.simm.desktop.run-family
  "The owner sees the same bounded tree in chat, Activity and model-run.
   Notifications invalidate a view. The Run ledger owns the evidence."
  (:require [dvergr.agent.run :as run]))

(defn inspect [control id]
  ;; A control room can also see evidence belonging to forks. Descend
  ;; only through same-room structural edges, never through causal links.
  (let [root (parse-uuid id)
        rows (run/runs control {:root-run-id root :limit 32})
        visible (filter #(= (:id control) (:run/room %)) rows)
        children (group-by :run/parent visible)]
    (letfn [(branch [parent seen]
              (into []
                    (keep (fn [{:run/keys [id actor status settlement-status]}]
                            (when-not (seen id)
                              {:run (str id) :actor (str actor) :status status
                               :settlement settlement-status :children (branch id (conj seen id))})))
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
