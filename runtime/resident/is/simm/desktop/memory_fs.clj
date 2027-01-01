(ns is.simm.desktop.memory-fs
  "The Memories an agent's Run sees as files: `/memories/<id>`.

   A room stages borrowed providers. Its control world contains only scratch.
   An agent workspace privately attaches the Memories its Runs can branch.
   A Run mounts them when it resolves its filesystem, limited to those both
   the assignment's owner and the Run's initiator may read in the room.

   A mount checks again on every operation: a read needs the read right
   now, any write the propose right, both for the same live Run. Writes land
   in the Run's branch of the Memory and move into the workspace when the
   Run completes. The Memory changes only when a person accepts a proposal."
  (:require [clojure.string :as str]
            [dvergr.agent.workspace :as ws]
            [dvergr.resource.world :as resource-world]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [geschichte.tree :as tree]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-exchange :as exchange]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.memory-mount :as memory-mount]
            [muschel.fs :as fs]))

(defn- refuse [id action]
  (throw (ex-info (str "Memory " id
                       (if (= :propose action)
                         " is read-only for this Run"
                         " is not readable by this Run"))
                  {:reason :denied :memory id :action action})))

(def system-id memory-mount/system-id)

(defn registered? [room memory]
  (some? (systems/registration (:ctx room) (system-id memory))))

(defn attach!
  "Stage authorized providers in the host. Membership belongs to each
   private workspace and its descendants."
  [room host memories]
  (memory-mount/register! host room memories))

(defn reach!
  "Give workspace `w` of `room` the Memory ids that the room got after `w` was
   opened, as they are now. The caller holds the idle workspace."
  [room w memories]
  (let [world (:ctx (ws/room-of w))]
    (doseq [id memories :let [sid (system-id id)] :when (not (systems/has? world sid))]
      (when-not (and (registered? room id)
                     (identical? (systems/registration (:ctx room) sid)
                                 (systems/registration world sid)))
        (refuse id :read))
      (systems/attach! world sid))))

(defn run-of
  "The Run whose world `world` is, as `{:run-id :room-id}` (the room that
   records it), or nil outside a Run."
  [world]
  (let [{:keys [kind run-id room-id]} (resource-world/wallet-state world)]
    (when (and (= :run kind) run-id) {:run-id run-id :room-id room-id})))

(def ^:private directory
  ;; Muschel routes each authorized repository by longest prefix. Reserve
  ;; its parent even when empty so an absent path never reaches scratch.
  (mounts/shared
   (reify fs/FS
     (-resolve [_ path] (when (= "/" path) "/"))
     (-cwd [_] "/")
     (-cd! [_ _] nil)
     (-exists? [_ path] (= "/" path))
     (-stat [_ path] (when (= "/" path) {:type :dir :size 0 :mtime-ms 0 :perms 0555}))
     (-list-dir [_ path] (when (= "/" path) []))
     (-read-file [_ _] nil)
     (-read-bytes [_ _] nil)
     (-open-source [_ _] nil)
     (-open-sink [_ _ _] nil)
     (-mkdir [_ _] nil)
     (-delete [_ _] nil)
     (-rename [_ _ _] nil)
     (-touch [_ _] nil)
     (-chmod [_ _ _] nil)
     (-symlink [_ _ _] nil)
     (-chown [_ _ _ _] nil)
     (-sandbox-relativize [_ path] path)
     (-physical-path [_ _] nil))))

(defn provider
  "A mount provider. `access` holds `:memories`, a function of a Run
   (`run-of`) answering the readable mounts with their project flag, or nil when the
   Run is not the host's. Each is mounted as the repository the Run's world
   holds, so the Run branches a Memory when it first touches it."
  [{:keys [memories]}]
  (fn [{:keys [world]}]
    (when-let [run (run-of world)]
      (when-let [authorized (memories run)]
        (into {"/memories" directory}
              (keep (fn [{:keys [id native? git?] :or {git? true}}]
                      (when (systems/has? world (system-id id))
                        [(str "/memories/" id)
                         (mounts/repository (system-id id) {:working-directory? native? :git-read? git?})])))
              authorized)))))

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

(defn- private! [w memory]
  (let [world (:ctx (ws/room-of w))]
    (when-not (systems/parent-world? world) (refuse memory :propose))
    (geschichte/workspace-by-id! world (system-id memory))))

(defn- clean! [conn memory]
  (when-not (:clean? (repo/status conn)) (refuse memory :propose))
  (files/head conn))

(defn- current! [conn memory revision]
  (when-not (= revision (clean! conn memory)) (refuse memory :propose)))

(defn- with-current! [{:keys [workspace memory revision]} f]
  (geschichte/read-workspace! workspace
    (fn [after]
      (current! after memory revision)
      (f after))))

(defn- finish! [workspace memory]
  ;; A Run may have written only the worktree. Settlement preserves that
  ;; version, so commit it here, after the Run has joined successfully.
  (when-not (geschichte/read-workspace! workspace #(:clean? (repo/status %)))
    (geschichte/edit-workspace! workspace
      (fn [conn]
        (when-not (:clean? (repo/status conn))
          (repo/stage-all! conn)
          (repo/commit! conn {:message "Files written in a Run" :author "simmis"}))
        (clean! conn memory)))))

(defn- branches [w lookup visible? finish?]
  (let [room (ws/room-of w)]
    (for [sid (keys (systems/versions (:ctx room)))
          :let [[_ id] (re-matches #"simmis-memory-(.+)" (str sid))]
          :when (and id (visible? id))
          :let [workspace (private! w id)
                origin (geschichte/read-origin! workspace #(clean! % id))
                basis (or (get-in @(ws/host-state w) [::caught-up id]) origin)
                _ (when finish? (finish! workspace id))
                published (delay (let [conn (lookup id)]
                                   (when-not (files/connection-for? conn id) (refuse id :read))
                                   @conn))
                result (geschichte/read-workspace! workspace
                         (fn [branch]
                           (let [revision (clean! branch id)]
                             {:revision revision :behind? (not= basis (files/head published))
                              :unadopted (files/changed-paths published basis branch revision)})))]]
      (assoc result :memory id :workspace workspace :before published :basis basis))))

(defn catch-up!
  "Copy non-conflicting changes from the published Memory into an idle
   workspace. One retryable edit is conditional on the reviewed private
   revision. Keep a conflicting Memory behind for explicit review."
  [w lookup visible?]
  (doseq [{:keys [memory workspace before basis revision unadopted behind?] :as change}
          (branches w lookup visible? false)
          :let [head (files/head before)]
          :when (and behind? (not= "empty" head))]
    (let [theirs (files/revision-db before head)
          paths (files/changed-paths before basis before head)
          incoming (with-current! change
                     (fn [after]
                       (let [ours (when-not (= "empty" revision) (files/revision-db after revision))]
                         (filterv #(not= (files/revision-entry theirs %)
                                         (when ours (files/revision-entry ours %))) paths))))]
      (when-not (some (set unadopted) incoming)
        (when (seq incoming)
          (geschichte/edit-workspace! workspace
            (fn [conn]
              (current! conn memory revision)
              (doseq [path incoming]
                (if-let [{:keys [mode]} (files/revision-entry theirs path)]
                  (repo/write! conn path (repo/read-at before (parse-uuid head) path) {:mode mode})
                  (repo/remove! conn path)))
              (repo/stage! conn incoming)
              (repo/commit! conn {:message (str "Catch up with the Memory at " head) :author "simmis"})
              (clean! conn memory))))
        (swap! (ws/host-state w) assoc-in [::caught-up memory] head)))))

(defn status
  "What an agent should know about workspace `w` (a workspace value) before
   a Run: whether its REPL session is fresh, and per Memory it opened, the
   paths it changed that nobody accepted yet (`:unadopted`) and whether the Memory
   moved on since (`:behind?`). `lookup` returns a Memory's connection."
  [w lookup visible?]
  {:fresh? (nil? (ws/interpreter w))
   :memories (into (sorted-map)
                   (for [{:keys [memory unadopted behind?]} (branches w lookup visible? false)
                         :when (or (seq unadopted) behind?)]
                     [memory (cond-> {:unadopted unadopted} behind? (assoc :behind? true))]))})

(defn- visible
  "All admitted file paths, including those omitted from the bounded prompt."
  [authority]
  (into #{} (for [[[id interface] {:keys [rights]}] (:bounds authority)
                  :when (and (= :main interface) (:read rights))]
              id)))

(defn writable
  "Catch-up writes a private version. A read-only mount stays pinned and
   its behind status remains visible until a fresh workspace is opened."
  [authority]
  (into #{} (filter #(contains? (get-in authority [:bounds [% :main] :rights]) :propose))
        (visible authority)))

(defn project [authority]
  (some #(when (:native? %) %) (:memories authority)))

(defn working-directory-note [authority]
  (if-let [{:keys [id rights]} (project authority)]
    (str "Relative file paths start in /memories/" id ", the room project. "
         "Link every file you name or cite, in replies and in notes, as [[path|label]], such as [[Documents/Contract.pdf|contract]]"
         " or [[Case/Overview]], never as code. In a reply use [[/memories/<id>/path|label]] for another Memory. "
         (if (contains? rights :propose)
           (str "When asked to record, propose, draft or change something, write it to files there."
                " A successful Run proposes changes separately for each Memory. A person reviews and decides."
                " A failed Run loses its edits. For long work, finish a reviewable part in each Run."
                " A record or page that you"
                " only describe in your reply is not proposed and is lost. In the reply link the files and say what to check."
                " Never claim publication.")
           "The project is read-only. Report that limitation instead of writing a private substitute."))
    "No readable room project is attached. Relative paths are private scratch. Use explicit Memory paths for shared work."))

(defn complete-markdown!
  "Finish a disposable, joined workspace before capturing the review.
   Only update pages the Run already changed. Never write to the root."
  [w {:keys [memory workspace revision unadopted] :as change} resolve-links]
  (let [writes (with-current! change #(resolve-links (assoc change :after %)))]
    (if (empty? writes)
      change
      (do
        (when-not (and (not (:workspace/default? w))
                       (= workspace (private! w memory))
                       (every? (set unadopted) (keys writes)))
          (refuse memory :propose))
        (assoc change :revision
               (geschichte/edit-workspace! workspace
                 (fn [conn]
                   (current! conn memory revision)
                   (repo/commit-files! conn
                                       (update-vals writes #(.getBytes ^String % java.nio.charset.StandardCharsets/UTF_8))
                                       {:message "Link journal evidence and calendar pages" :author "simmis"})
                   (clean! conn memory))))))))

(defn review-input
  "Host-only snapshots for review after the Run has joined. Never expose
   the database handles to an agent or persist them in an event."
  [w lookup authority]
  (let [opened (branches w lookup (visible authority) true)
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
         (str " Not yet accepted into the room: "
              (str/join "; " (for [[id {:keys [unadopted behind?]}] memories]
                               (str "/memories/" id
                                    (when (seq unadopted)
                                      (str " (" (count unadopted) " changed: "
                                           (str/join ", " (take 5 unadopted))
                                           (when (> (count unadopted) 5) ", ...") ")"))
                                    (when behind? " (you still see an earlier version of this Memory; say so if it matters)"))))
              "."))))

(defn serve
  "Mount the Memories of the host's Runs (`provider`), every operation
   checked (`admit`), while f runs."
  [access f]
  (let [id (keyword "is.simm.desktop.memory-fs" (str "host-" (random-uuid)))]
    (mounts/register! id (provider access) {:admit (admit access) :required? true})
    (try (f) (finally (mounts/unregister! id)))))

(defn seed!
  "Put the files of a proposal into a disposable workspace of a new Run, so that
   it goes on from there. Copy in batches from the current revision. Returns the
   revision to compare the Run's work with."
  [w memory copy!]
  (when (:workspace/default? w) (refuse memory :propose))
  (let [workspace (private! w memory)
        head (volatile! (geschichte/read-workspace! workspace #(clean! % memory)))]
    (copy! @head
           (fn [batch]
             (let [expected @head]
               (vreset! head
                        (geschichte/edit-workspace! workspace
                          (fn [conn]
                            (current! conn memory expected)
                            (repo/commit-files! conn batch {:message "Resume a proposal" :author "simmis"})
                            (clean! conn memory)))))))
    @head))

(defn seeded-file
  "Read a file from the same immutable revision as the Run's starting tree."
  [w {:keys [memory revision]} path]
  (with-current! {:workspace (private! w memory) :memory memory :revision revision}
    #(hidden/read-at % (parse-uuid revision) path)))

(defn first-proposal-basis
  "For a new proposal with no prior submission or seed. An empty Memory has
   no common commit for a merge. If somebody saved first, use the published
   snapshot pinned by review-input, only for independent additions."
  [{:keys [basis before]} writes]
  (if (not= "empty" basis)
    basis
    (let [head (files/head before)]
      (when-not (= "empty" head)
        ;; Include hidden files in the collision check.
        (let [current (when-let [id (parse-uuid head)] (repo/tree-at before id))]
          (run! tree/assert-path! (keys writes))
          (when-not (and (map? current)
                         (every? bytes? (vals writes))
                         (not-any? #(contains? current %) (keys writes))
                         (empty? (tree/prefix-conflicts (concat (keys current) (keys writes)))))
            (throw (ex-info "Cannot prepare the Run on the first published revision" {:reason :stale})))))
      head)))

(defn written
  "Bytes by path since revision, nil for a removal. The published basis
   commit may exist only in the Memory. Prior submissions are private."
  [{:keys [before basis] :as change} revision]
  (with-current! change
    (fn [after]
      (exchange/difference (if (= revision basis) before after)
                           (when-not (= "empty" revision) (parse-uuid revision))
                           after
                           (some-> (repo/head-commit after) :geschichte.commit/id)))))
