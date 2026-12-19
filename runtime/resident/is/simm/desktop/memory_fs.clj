(ns is.simm.desktop.memory-fs
  "The Memories an agent's Run sees as files: `/memories/<id>`.

   Each room's control world holds every Memory of the organization as a
   registered system (`memory-mount/register!`), next to a scratch code
   workspace that the agent's own files (`/`) live in. A workspace forks that
   world, so every Run in it can branch each Memory. Which Memories a Run
   mounts is decided when its world first resolves a filesystem: those both
   the assignment's owner and the Run's initiator may read in the room.

   A mount checks again on every operation: a read needs the read right
   now, any write the propose right, both for the same live Run. Writes land
   in the Run's branch of the Memory and move into the workspace when the
   Run completes; the Memory itself changes only through reviewed adoption."
  (:require [clojure.string :as str]
            [dvergr.agent.workspace :as ws]
            [dvergr.resource.world :as resource-world]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.substrate.systems :as systems]
            [dvergr.catalog.workspace :as catalog-workspace]
            [geschichte.repo :as repo]
            [geschichte.workspace :as gw]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.memory-mount :as memory-mount]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [yggdrasil.adapters.geschichte :as gy]))

(defn- refuse [id action]
  (throw (ex-info (str "Memory " id
                       (if (= :propose action)
                         " is read-only for this Run"
                         " is not readable by this Run"))
                  {:reason :denied :memory id :action action})))

(defn system-id [memory] (str "simmis-memory-" memory))

(def guide
  "The scratch workspace's AGENTS.md, which Dvergr puts in an agent's
   system prompt. A Run cannot settle a repository with no commit, so the
   scratch workspace starts with this one."
  (str "# Your workspace\n\n"
       "Files you write outside /memories stay in your workspace: the next Run "
       "sees them, nobody else does.\n\n"
       "/memories/<id> holds each Memory of this room you may read. A Memory "
       "you may not propose to is read-only. What you write to a Memory stays "
       "in your workspace until a person adopts it.\n"))

(defn select-scratch!
  "Register and select a scratch code workspace in `room`'s world unless one
   is selected: the agent's own files, and what keeps Dvergr from selecting
   a Memory as the code workspace."
  [room]
  (let [world (:ctx room)]
    (when-not (geschichte/workspace-selected? world)
      (let [before (set (keys (systems/held world)))]
        (sp/with-world world (catalog-workspace/open-memory-workspace! room))
        (let [[sid & more] (remove before (keys (systems/held world)))]
          (when (or (nil? sid) more)
            (throw (ex-info "Scratch workspace not registered" {:room (:id room)})))
          (geschichte/select-workspace! world (str sid))
          (sp/with-world world (catalog-workspace/seed! room {"/AGENTS.md" guide}))
          nil)))))

(defn registered? [room memory]
  (systems/has? (:ctx room) (system-id memory)))

(defn attach!
  "Prepare `room`'s world for agent workspaces: a scratch workspace, and
   each of `memories` (ids) registered with `config` (a function of an id
   returning the `memory-mount/register!` config) unless it already is.
   A workspace sees the Memories registered when it opened."
  [room lookup memories config]
  (select-scratch! room)
  (doseq [id memories :when (not (registered? room id))]
    (memory-mount/register! (:ctx room) lookup (config id))))

(defn run-of
  "The Run whose world `world` is, as `{:run-id :room-id}` (the room that
   records it), or nil outside a Run."
  [world]
  (let [{:keys [kind run-id room-id]} (resource-world/wallet-state world)]
    (when (and (= :run kind) run-id) {:run-id run-id :room-id room-id})))

(defn provider
  "A mount provider. `access` holds `:memories`, a function of a Run
   (`run-of`) answering the ids of the Memories to mount, or nil when the
   Run is not the host's. Each is mounted as the repository the Run's world
   holds, so the Run branches a Memory when it first touches it."
  [{:keys [memories]}]
  (fn [{:keys [world]}]
    (when-let [run (run-of world)]
      (into {}
            (keep (fn [id]
                    (when (systems/has? world (system-id id))
                      [(str "/memories/" id) (mounts/repository (system-id id))])))
            (memories run)))))

(defn admit
  "The check every operation under a mounted Memory makes. `access` holds
   `:allowed?`, a function of a Run, a Memory id and `:read` or `:propose`.
   A read needs the read right, any write the propose right, of the Run
   whose world asks, now."
  [{:keys [allowed?]}]
  (fn [{:keys [world system action]}]
    (let [[_ id] (re-matches #"simmis-memory-(.+)" (str system))
          action (if (= :write action) :propose :read)
          run (run-of world)]
      (or (and id run (allowed? run id action))
          (refuse id action)))))

(defn- paths-at [snapshot revision]
  (if (= "empty" revision) {} (repo/tree-at snapshot (parse-uuid revision))))

(defn- changed-paths [before after]
  (vec (sort (for [p (into (set (keys before)) (keys after))
                   :when (not= (before p) (after p))]
               p))))

(defn status
  "What an agent should know about workspace `w` (a workspace value) before
   a Run: whether its REPL session is fresh, and per Memory it opened, the
   paths it changed that no one adopted (`:unadopted`) and whether the Memory
   moved on since (`:behind?`). `lookup` returns a Memory's connection."
  [w lookup]
  (let [room (ws/room-of w)
        world (:ctx room)
        fork (ygg/fork-of world)]
    {:fresh? (nil? (ws/interpreter w))
     :memories
     (into (sorted-map)
           (keep (fn [[sid {:keys [workspace-id base]}]]
                   (when-let [[_ id] (re-matches #"simmis-memory-(.+)" (str sid))]
                     (when workspace-id
                       (let [memory (lookup id)
                             based (atom (gw/resolve-checkpoint memory (:checkpoint base)))
                             branch (atom @(gy/connection (systems/system world sid)))
                             changed (changed-paths (paths-at based (files/head based))
                                                    (paths-at branch (files/head branch)))
                             behind? (not= (files/head based) (files/head memory))]
                         (when (or (seq changed) behind?)
                           [id (cond-> {:unadopted changed} behind? (assoc :behind? true))]))))))
           (ygg/locators fork))}))

(defn status-line
  "`status` as the line an agent reads at the start of a Run."
  [{:keys [fresh? memories]}]
  (str (if fresh?
         "Your REPL session is new: nothing you defined before exists."
         "Your REPL session continues from your last completed Run.")
       (when (seq memories)
         (str " Not yet adopted into the room: "
              (str/join "; " (for [[id {:keys [unadopted behind?]}] memories]
                               (str "/memories/" id
                                    (when (seq unadopted)
                                      (str " (" (count unadopted) " changed: "
                                           (str/join ", " (take 5 unadopted))
                                           (when (> (count unadopted) 5) ", ...") ")"))
                                    (when behind? " (the Memory changed since your workspace opened)"))))
              "."))))

(defn serve
  "Mount the Memories of the host's Runs (`provider`), every operation
   checked (`admit`), while f runs."
  [access f]
  (let [id (keyword "is.simm.desktop.memory-fs" (str "host-" (random-uuid)))]
    (mounts/register! id (provider access) {:admit (admit access)})
    (try (f) (finally (mounts/unregister! id)))))
