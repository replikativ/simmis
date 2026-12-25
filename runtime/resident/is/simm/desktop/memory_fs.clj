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
  (:require [is.simm.desktop.contract :as limits]
            [is.simm.desktop.office :as office]
            [clojure.string :as str]
            [dvergr.agent.checkpoint :as checkpoint]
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
            [yggdrasil.adapters.geschichte :as gy]
            [yggdrasil.protocols :as yp]))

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
       "Use relative paths for project work. Use /scratch/ only for private working files. "
       "Absolute paths outside /memories are private and never submitted for review.\n\n"
       "The Memory marked project holds shared code. Read its AGENTS.md if present. "
       "Use /memories/<id>/src/ for shared Clojure. Import and adoption do not execute code. "
       "To test trusted source in this assignment, explicitly use clojure_eval with "
       "(load-string (slurp \"/memories/<id>/src/example.clj\")) using the actual path. "
       "Check tool results before claiming a change.\n\n"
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
      ;; The room owns the stable base. Each assignment and Run still
      ;; writes only its fork. Reopening must resolve the same physical store.
      (let [conn @(:is.simm.desktop.ledger/scratch (:store room))
            sid (str "simmis-scratch-" (name (:id room)))
            _ (repo/init! conn {:name "Scratch"})
            root (gy/create conn {:system-name sid})]
        (systems/register! world root :repo
                           {:id sid :meta {::checkpoint/durable? true}
                            :policy {:cleanup (fn [{:keys [handle]}]
                                                (when-not (identical? handle root)
                                                  (yp/discard! handle)))}})
        (geschichte/select-workspace! world sid)
        (when-not (repo/head-commit conn)
          (sp/with-world world (catalog-workspace/seed! room {"/AGENTS.md" guide})))
        nil))))

(defn registered? [room memory]
  (systems/has? (:ctx room) (system-id memory)))

(defn attach!
  "Prepare `room`'s seeded world for agent workspaces by registering
   the Memory ids with `config` (a function of an id
   returning the `memory-mount/register!` config) unless it already is.
   A workspace sees the Memories registered when it opened."
  [room lookup memories config]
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
   (`run-of`) answering the readable mounts with their project flag, or nil when the
   Run is not the host's. Each is mounted as the repository the Run's world
   holds, so the Run branches a Memory when it first touches it."
  [{:keys [memories]}]
  (fn [{:keys [world]}]
    (when-let [run (run-of world)]
      (into {}
            (keep (fn [{:keys [id native?]}]
                    (when (systems/has? world (system-id id))
                      [(str "/memories/" id)
                       (mounts/repository (system-id id) {:working-directory? native? :git-read? true})])))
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

(defn- snapshot [world sid]
  (atom @(gy/connection (systems/system world sid))))

(defn review-snapshot
  "Read an existing assignment fork only. A review must never reopen a
   workspace or follow its replacement after retirement or restart."
  [control endpoint workspace-id memory]
  (when-let [w (some #(when (= workspace-id (:workspace/id %)) %)
                     (ws/workspaces control endpoint))]
    (let [world (:ctx (ws/room-of w))
          sid (system-id memory)]
      (when (systems/has? world sid)
        (snapshot world sid)))))

(defn- branches [w lookup visible?]
  (let [world (:ctx (ws/room-of w))]
    (for [[sid {:keys [workspace-id base]}] (ygg/locators (ygg/fork-of world))
          :let [[_ id] (re-matches #"simmis-memory-(.+)" (str sid))]
          :when (and id workspace-id (visible? id))
          :let [memory (lookup id)
                based (or (get-in @(:meta (ws/room-of w)) [::caught-up id])
                          (atom (gw/resolve-checkpoint memory (:checkpoint base))))
                branch (snapshot world sid)
                basis (files/head based)
                revision (files/head branch)
                paths (files/changed-paths based basis branch revision)
                behind? (not= basis (files/head memory))]]
      {:memory id :parent memory :before based :after branch :basis basis :revision revision
       :unadopted paths :behind? behind?})))

(defn catch-up!
  "Before a Run, bring what people changed in each Memory since workspace `w`
   opened into its branch, which from then on is compared to that revision.
   The agent's own unadopted files stay. A Memory with a file that both
   changed differently stays as it is, so that a proposal never undoes the
   other change; `status` reports it as behind. The caller holds the idle
   workspace: no Run may be active in it."
  [w lookup visible?]
  (let [room (ws/room-of w)]
    (doseq [{:keys [memory parent before after basis revision unadopted behind?]} (branches w lookup visible?)
            :when behind?
            :let [published (atom @parent)
                  head (files/head published)
                  conn (gy/connection (systems/system (:ctx room) (system-id memory)))]
            :when (and (not= "empty" head) (:clean? (repo/status conn)))]
      (let [theirs (files/revision-db published head)
            ours (when-not (= "empty" revision) (files/revision-db after revision))
            entry #(when %1 (files/revision-entry %1 %2))
            incoming (remove #(= (entry theirs %) (entry ours %))
                             (files/changed-paths before basis published head))]
        (when-not (some (set unadopted) incoming)
          (doseq [path incoming]
            (if-let [{:keys [mode]} (entry theirs path)]
              (repo/write! conn path (repo/read-at published (parse-uuid head) path) {:mode mode})
              (repo/remove! conn path)))
          (when (seq incoming)
            (repo/stage! conn incoming)
            (repo/commit! conn {:message (str "Catch up with the Memory at " head) :author "simmis"}))
          (swap! (:meta room) assoc-in [::caught-up memory] published))))))

(defn status
  "What an agent should know about workspace `w` (a workspace value) before
   a Run: whether its REPL session is fresh, and per Memory it opened, the
   paths it changed that no one adopted (`:unadopted`) and whether the Memory
   moved on since (`:behind?`). `lookup` returns a Memory's connection."
  [w lookup visible?]
  {:fresh? (nil? (ws/interpreter w))
   :memories (into (sorted-map)
                   (for [{:keys [memory unadopted behind?]} (branches w lookup visible?)
                         :when (or (seq unadopted) behind?)]
                     [memory (cond-> {:unadopted unadopted} behind? (assoc :behind? true))]))})

(defn project [authority]
  (some #(when (:native? %) %) (:memories authority)))

(defn working-directory-note [authority]
  (if-let [{:keys [id rights]} (project authority)]
    (str "Relative file paths start in /memories/" id ", the room project. "
         "Link every file you name or cite, in replies and in notes, as [[path|label]], such as [[Documents/Contract.pdf|contract]]"
         " or [[Case/Overview]], never as code. In a reply use [[/memories/<id>/path|label]] for another Memory. "
         (if (contains? rights :propose)
           (str "When asked to record, propose, draft or change something, write it to files there. When the Run ends,"
                " the files you changed become one proposal of up to " limits/review-files " files, which a person"
                " compares and adopts. A record or page that you"
                " only describe in your reply is not proposed and is lost. In the reply link the files and say what to check."
                " Never claim publication.")
           "The project is read-only. Report that limitation instead of writing a private substitute."))
    "No readable room project is attached. Relative paths are private scratch. Use explicit Memory paths for shared work."))

(defn complete-markdown!
  "Finish a disposable, joined workspace before capturing the review.
   Only update pages the Run already changed. Never write to the root."
  [w {:keys [memory parent revision unadopted] :as change} writes]
  (if (empty? writes)
    change
    (let [world (:ctx (ws/room-of w))
          handle (systems/system world (system-id memory))
          conn (gy/connection handle)]
      (when-not (and (ygg/fork-of world) (not (:workspace/default? w))
                     (not= (gy/workspace-id handle) (gy/workspace-id (gy/create parent)))
                     (= revision (files/head conn)) (:clean? (repo/status conn))
                     (every? (set unadopted) (keys writes)))
        (refuse memory :propose))
      (repo/commit-files! conn
                          (update-vals writes #(.getBytes ^String % java.nio.charset.StandardCharsets/UTF_8))
                          {:message "Link journal evidence and calendar pages" :author "simmis"})
      (assoc change :after (atom @conn) :revision (files/head conn)))))

(defn review-input
  "Host-only snapshots for review after the Run has joined. Never expose
   the database handles to an agent or persist them in an event."
  [w lookup authority]
  (let [opened (branches w lookup (constantly true))
        project (:id (project authority))]
    {:changes (filter (comp seq :unadopted) opened)
     :project (some #(when (= project (:memory %))
                       (select-keys % [:memory :basis :revision])) opened)}))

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
                                    (when behind? " (someone else changed the same files, so you still see the Memory as it was before; say so if it matters)"))))
              "."))))

(defn serve
  "Mount the Memories of the host's Runs (`provider`), every operation
   checked (`admit`), while f runs."
  [access f]
  (let [id (keyword "is.simm.desktop.memory-fs" (str "host-" (random-uuid)))]
    (mounts/register! id (provider access) {:admit (admit access)})
    (try (f) (finally (mounts/unregister! id)))))

(defn resume-review!
  "Recreate the submitted files in a disposable agent overlay. Reconstruct
   open ancestors first. Capture a child's baseline before applying its own
   edits so it never proposes the parent changes a second time."
  [w lookup state {:keys [memory ancestors review stack]}]
  (let [world (:ctx (ws/room-of w))
        parent (lookup memory)
        handle (systems/system world (system-id memory))
        conn (gy/connection handle)
        apply-cut!
        (fn [id]
          (let [{:keys [notes access]} (get-in state [:review-cuts id])
                basis (files/head conn)]
            (when-not (and (= memory (:id access)) (seq notes)
                           (every? #(= (:before %) (files/review-value conn (:path %) basis)) notes))
              (throw (ex-info "Review base changed" {:reason :stale})))
            (repo/commit-files!
             conn
             (into {} (for [{:keys [path after]} notes]
                        [path (when after
                                (if (office/office? path)
                                  (office/load! (files/archive-store lookup) after)
                                  (.getBytes ^String after java.nio.charset.StandardCharsets/UTF_8)))]))
             {:message (str "Resume proposal " id) :author "simmis"})))]
    (when-not (and (ygg/fork-of world) (not (:workspace/default? w))
                   (not= (gy/workspace-id handle) (gy/workspace-id (gy/create parent)))
                   (:clean? (repo/status conn)))
      (refuse memory :propose))
    (run! apply-cut! ancestors)
    (let [before (atom @conn)]
      (apply-cut! review)
      {:before (if stack (atom @conn) before) :seed (atom @conn)})))

(defn revision-change [change {:keys [before seed]}]
  (let [{:keys [after revision]} change
        basis (files/head before)
        paths (files/changed-paths before basis after revision)]
    (when (and (seq paths) (seq (files/changed-paths seed (files/head seed) after revision)))
      (assoc change :before before :basis basis :unadopted paths))))
