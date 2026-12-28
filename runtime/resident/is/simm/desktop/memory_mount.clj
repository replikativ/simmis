(ns is.simm.desktop.memory-mount
  "A Memory in a Dvergr world. Runs and workspaces branch it as any other
   system. Their work moves between forks, and never into the Memory itself:
   it gets there by an accepted proposal (`branches/accept!`)."
  (:require [dvergr.substrate.geschichte :as workspace]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [geschichte.workspace :as gw]
            [is.simm.desktop.files :as files]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [yggdrasil.adapters.geschichte :as gy]
            [yggdrasil.protocols :as p]))

(defn- check [v]
  (when-not v (throw (ex-info "Memory access refused" {:reason :denied})))
  v)

(defn- changed? [overlay]
  (not= (or (p/base-ref overlay) "empty") (files/head (gy/connection overlay))))

(defn- uncommitted? [overlay]
  (not (:clean? (repo/status (gy/connection overlay)))))

(defn- clean-origin?
  "A logical Git snapshot starts clean. A Datahike checkpoint also copies
   the index and worktree, even if the parent has since cleaned them."
  [{:keys [base overlay]}]
  (if-let [origin (:checkpoint base)]
    (:clean? (repo/status (atom (gw/resolve-checkpoint (gy/connection overlay) origin))))
    (some? (:snapshot base))))

(defn- commit-worktree!
  "Commit what a stopped fork wrote through its filesystem. A merge carries
   commits only, so without this an agent's file edits would vanish when its
   Run settles into its workspace."
  [overlay]
  (when (uncommitted? overlay)
    (let [conn (gy/connection overlay)]
      (repo/stage-all! conn)
      (repo/commit! conn {:message "Files written in a Run" :author "simmis"}))))

(defn- policy
  "How forks of the Memory `sid`, registered in the world `root`, are merged."
  [root sid]
  (let [memory? (fn [parent] (and (some? parent) (identical? parent (get (systems/held root) sid))))]
    {:conflicts
     (fn [{:keys [parent child overlay] :as ctx}]
       (cond
         (not (clean-origin? ctx)) [{:reason :dirty-memory-origin}]
         (nil? parent) []
         (memory? parent) (if (changed? overlay) [{:reason :needs-a-proposal}] [])
         :else (vec (p/conflicts parent (str (p/snapshot-id parent)) (str (p/snapshot-id child))))))
     :merge
     (fn [{:keys [parent overlay] :as ctx}]
       ;; Forced settlement can bypass conflict detection.
       (check (clean-origin? ctx))
       (if (memory? parent)
         (check (not (or (changed? overlay) (uncommitted? overlay))))
         ;; Committed or not, a fork's files move with it: dropping uncommitted
         ;; edits here would lose an agent's work without a trace.
         (do (commit-worktree! overlay)
             ;; Listing a newly attached, empty Memory opens an overlay with
             ;; no commit to publish. Spindel still owns its normal disposal.
             (when (changed? overlay) (p/merge-down! overlay)))))}))

(defn register!
  "Register the Memory `id` in the root world, once, and return its system id.
   A separate code workspace has to be selected already, so that Dvergr does not
   take this Memory for it."
  [world lookup id]
  (check (and (workspace/workspace-selected? world) (workspace/current-system world)
              (string? id) (not (ygg/fork-of world))))
  (let [sid (str "simmis-memory-" id)
        handle (gy/create (check (lookup id)) {:system-name sid})
        store (check (first (gy/workspace-id handle)))]
    (check (not-any? #(= store (first (gy/workspace-id %))) (vals (systems/held world))))
    (systems/register! world handle :repo
                       {:id sid :policy (policy world sid)
                        :meta {:dvergr.agent.checkpoint/durable? true}})
    sid))
