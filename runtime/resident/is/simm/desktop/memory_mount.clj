(ns is.simm.desktop.memory-mount
  "Host-only Memory operations over a Dvergr world. The host owns the
   connection and attachment fence. No ambient workspace selection, root
   write fallback or new fork protocol."
  (:require [datahike.api :as d]
            [dvergr.discourse :as discourse]
            [dvergr.substrate.geschichte :as workspace]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [geschichte.workspace :as gw]
            [is.simm.desktop.adoption :as adoption]
            [is.simm.desktop.files :as files]
            [is.simm.memory :as memory]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [yggdrasil.adapters.geschichte :as gy]
            [yggdrasil.protocols :as p]))

(defn- check [v]
  (when-not v (throw (ex-info "Memory access refused" {:reason :denied})))
  v)

(defn- recheck! [{:keys [current room target]} grant action]
  (check (= [room target action] ((juxt :room :target :action) grant)))
  (let [{:keys [catalog scope]} (current (:actor grant))]
    (memory/recheck! catalog scope grant)))

(defn- changed? [overlay]
  (not= (or (p/base-ref overlay) "empty") (files/head (gy/connection overlay))))

(defn- approval [{:keys [decision]} overlay]
  (let [id (gy/workspace-id overlay)
        {:keys [cut] :as approved} (decision id)]
    (when (and (= id (:workspace cut))
               (= (d/commit-id @(gy/connection overlay)) (:checkpoint cut)))
      approved)))

(defn- into-root?
  "Does a merge land in the Memory itself? Merges between forks (a Run into
   its workspace) move the branch; only adoption into the root is reviewed."
  [{:keys [root sid]} parent]
  (and (some? parent) (identical? parent (get (systems/held root) sid))))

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

(defn- policy [{:keys [fence] :as mount}]
  {:diff (fn [{:keys [parent child overlay]}]
           (if (into-root? mount parent)
             (when (changed? overlay)
               (adoption/review (gy/connection parent) overlay))
             (p/diff child (str (p/base-ref overlay)) (str (p/snapshot-id child)))))
   :conflicts
   (fn [{:keys [parent child overlay] :as ctx}]
     (cond
       (not (clean-origin? ctx)) [{:reason :dirty-memory-origin}]
       (nil? parent) []
       (not (into-root? mount parent))
       (vec (p/conflicts parent (str (p/snapshot-id parent)) (str (p/snapshot-id child))))
       :else
       (let [conn (gy/connection parent)]
         (when (and (changed? overlay)
                    (not= (files/head conn) (or (p/base-ref overlay) "empty")))
           ;; A lost acknowledgement may leave the world open after the
           ;; parent advanced. Only an exact receipt permits that retry.
           (locking fence
             (let [{:keys [grant command cut]} (approval mount overlay)]
               (when-not (files/adopted? conn (:actor grant) command cut)
                 [{:reason :stale}])))))))
   :merge
   (fn [{:keys [parent overlay] :as ctx}]
     ;; Forced settlement can bypass conflict detection.
     (check (clean-origin? ctx))
     (if-not (into-root? mount parent)
       ;; Committed or not, a fork's files move with it: dropping uncommitted
       ;; edits here would lose an agent's work without a trace.
       (do (commit-worktree! overlay)
           ;; Listing a newly attached, empty Memory opens an overlay with
           ;; no commit to publish. Spindel still owns its normal disposal.
           (when (changed? overlay) (p/merge-down! overlay)))
       (do
         ;; Adoption publishes a reviewed commit. Uncommitted edits were never
         ;; reviewed, so refuse rather than settle without them.
         (check (not (uncommitted? overlay)))
         (when (changed? overlay)
           (locking fence
             (let [{:keys [grant command cut]} (check (approval mount overlay))]
               (recheck! mount grant :decide)
               (adoption/adopt! (gy/connection parent) (:actor grant) command cut overlay)))))))})

(defn- register-system!
  [type world lookup {:keys [room target fence current decision]}]
  (check (and room (vector? target) (= 2 (count target)) (= :main (second target))
              (string? (first target)) fence current decision
              (not (ygg/fork-of world))))
  (let [sid (str "simmis-memory-" (first target))
        handle (gy/create (check (lookup (first target))) {:system-name sid})
        store (check (first (gy/workspace-id handle)))
        mount {:root world :sid sid :room room :target target
               :registration (random-uuid) :store store
               :fence fence :current current :decision decision}]
    (check (not-any? #(= store (first (gy/workspace-id %))) (vals (systems/held world))))
    (systems/register! world handle type
                       {:id sid :policy (policy mount)
                        :meta (cond-> (select-keys mount [:registration])
                                (= :repo type) (assoc :dvergr.agent.checkpoint/durable? true))})
    mount))

(defn register!
  "Register once in the root. Require an explicit separate code workspace
   so Dvergr's legacy first-repository selection cannot pick this Memory.
   current returns a fresh actor-bound catalog and scope under fence.
   decision looks up an authorized approval by physical child workspace."
  [world lookup config]
  (check (and (workspace/workspace-selected? world) (workspace/current-system world)))
  (register-system! :repo world lookup config))

(defn- registered
  "The Memory `sid` as registered in `world` for agent workspaces
   (`register!`), seen through `config`'s room, target and principals; nil
   when it is not registered."
  [world sid config]
  (when-let [handle (get (systems/held world) sid)]
    (assoc (select-keys config [:room :target :fence :current :decision])
           :root world :sid sid :store (first (gy/workspace-id handle))
           :registration (get-in (systems/metas world) [sid :registration]))))

(defn with-draft
  "For an operator-scoped evaluation, expose no shell workspace. A Memory
   registered for agent workspaces is used as registered, else it is
   registered for the evaluation only. Supply
   the exact physical checkpoint explicitly since this system is not a
   general-purpose :repo. The caller archives the result before returning."
  [room lookup config f]
  (let [world (:ctx room)
        config (assoc config :decision (constantly nil))
        registered (registered world (str "simmis-memory-" (first (:target config))) config)
        {:keys [sid] :as mount} (or registered (register-system! ::draft world lookup config))]
    (try
      (let [checkpoint (systems/geschichte-origin (systems/system world sid))
            child (discourse/fork-room room {:isolation :ctx
                                             :fork-opts {:bases {sid {:checkpoint checkpoint}}}})]
        (try (f mount child)
             (finally (discourse/discard child))))
      (finally (when-not registered (systems/unregister! world sid))))))

(defn- within? [owner world]
  (some #(identical? owner %) (take-while some? (iterate systems/parent-world world))))

(defn- branch [world {:keys [root sid registration store]}]
  (check (and (within? root world)
              (= registration (get-in (systems/metas root) [sid :registration])
                 (get-in (systems/metas world) [sid :registration]))))
  (when-not (identical? world root)
    (let [fork (check (ygg/fork-of world))
          locator (get (ygg/locators fork) sid)]
      (check (= :open (:status (ygg/status fork))))
      (check (= store (get-in locator [:base :checkpoint :source :store])))
      locator)))

(defn- selected [world {:keys [sid store]}]
  (let [system (systems/system world sid)]
    (check (= store (first (gy/workspace-id system))))
    (check (gy/connection system))))

(defn- read-file
  "Resolve an unopened child's exact Datahike snapshot without branching.
   The root connection is a checkpoint reader only in this case."
  [{:keys [fence root] :as mount} world grant path]
  (locking fence
    (recheck! mount grant :read)
    (let [locator (branch world mount)
          snapshot (if (and locator (nil? (:workspace-id locator)))
                     (atom (gw/resolve-checkpoint (selected root mount) (get-in locator [:base :checkpoint])))
                     (atom @(selected world mount)))]
      (select-keys (files/document snapshot {:path path}) [:path :revision :text]))))

(defn- save!
  "Use the caller's existing fork. Accept only ordinary file commands."
  [{:keys [fence root] :as mount} world grant args]
  (locking fence
    (recheck! mount grant :propose)
    (check (branch world mount))
    (let [conn (selected world mount)]
      (check (not (identical? conn (selected root mount))))
      (files/save! conn (:actor grant)
                   (merge (select-keys args [:command :path :text :basis])
                          {:room (:room grant) :generation (:generation grant)
                           :memory (first (:target grant))})))))

(defn operations
  "Bind a host assignment to its owner world. Resolve the active descendant
   on each invocation, including calls through retained functions. Never use
   an implicit root when called outside an execution world."
  [mount owner {:keys [read propose]}]
  (check (within? (:root mount) owner))
  (check (or read propose))
  (when (and read propose) (check (= (:actor read) (:actor propose))))
  (let [selected-world (fn []
                         (let [world (sp/current-world)]
                           (check (within? owner world))
                           world))]
    (cond-> {}
      read (assoc :read #(read-file mount (selected-world) read %))
      propose (assoc :save! #(save! mount (selected-world) propose %)))))
