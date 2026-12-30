(ns is.simm.desktop.memory-mount
  "Borrowed Memory providers may enter private worlds only. Publication
   remains an independent Simmis proposal decision."
  (:require [clojure.java.io :as io]
            [datahike.api :as d]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.organization :as organization]
            [is.simm.memory :as memory]))

(def guide
  "The scratch workspace's AGENTS.md, which Dvergr puts in an agent's
   system prompt. A Run cannot settle a repository with no commit, so the
   scratch workspace starts with this one."
  (str "# Your workspace\n\n"
       "Use relative paths for project work. Use /scratch/ only for private working files. "
       "Absolute paths outside /memories are private and never submitted for review.\n\n"
       "The Memory marked project holds shared code. Read its AGENTS.md if present. "
       "Use /memories/<id>/src/ for shared Clojure. Import does not run the project. A Memory can require SCI tests of proposals. "
       "In clojure_eval explicitly select trusted Memories for require with "
       "(require '[simmis.memory :as mem]) (mem/with-sources [\"<id>\"] #(require 'example :reload)). "
       "Use the actual ID. Private sources take precedence. Loaded namespaces stay in your REPL. "
       "Check tool results before claiming a change.\n\n"
       "/memories/<id> holds each Memory of this room you may read. A Memory "
       "you may not propose to is read-only. What you write to a Memory stays "
       "in your workspace until a person accepts it.\n"))

(defn system-id [memory] (str "simmis-memory-" memory))

(defn- borrowed [id]
  ;; The profile owns the native leases and closes them after all rooms.
  {:system-id id :owned? false :release! (fn [_])})

(defn- owner-view [db room]
  (when-let [owner (get-in (d/entity db [:room/id room]) [:room/owner :party/id])]
    (organization/view db owner)))

(defn- permission [{:keys [catalog scope]} room id action]
  ;; Upper bound for private worlds. The filesystem additionally intersects
  ;; the Run's admission ceiling with current assignment and initiator rights.
  (try
    (memory/admit catalog scope (str room) [(str id) :main]
                  (case action :read :read :write :propose))
    (catch clojure.lang.ExceptionInfo e
      (when-not (= :denied (:reason (ex-data e))) (throw e)))))

(defn- authorizer [room-id incarnation scratch sid organization]
  ;; A registry commit checks both actions on every mount. Compute one
  ;; owner view per immutable input. A different snapshot always misses.
  (let [last-view (volatile! nil)]
    (fn [db room name system action]
      (when (= [room-id incarnation] [(:id room) (:incarnation room)])
        (cond
          (and (= name sid) (= system scratch)) {:revision scratch}
          (and organization (= name (system-id system)))
          (let [[prior view] @last-view
                current (if (identical? prior db)
                          view
                          (let [fresh (owner-view db incarnation)]
                            (vreset! last-view [db fresh])
                            fresh))]
            (permission current incarnation system action)))))))

(defn world-spec!
  "Initialize a room under the exclusive profile lease. A fresh owner can
   acquire that lease only after the previous host and its ledgers drain
   or the process exits. Unused Memory leases are staged on demand."
  [w incarnation room-id directory scratch ledger {:keys [organization fence]}]
  (let [sid (str "simmis-scratch-" (name room-id))
        id (get-in @scratch [:config :store :id])
        fence (or fence (Object.))]
    (io/make-parents directory "room")
    (repo/init! scratch {:name "Scratch"})
    (when-not (repo/head-commit scratch)
      (repo/commit-files! scratch {"AGENTS.md" (.getBytes ^String guide "UTF-8")}
                          {:message "Workspace instructions" :author "simmis"}))
    (systems/register! w (gs/handle sid scratch) :repo
                       {:id sid :meta {:dvergr.agent.checkpoint/durable? true}})
    (gs/select-workspace! w sid)
    {:registry (or organization ledger) :directory directory :incarnation incarnation
     :with-fence! (fn [f] (locking fence (f)))
     :quiescent? (fn [prior] (= [room-id incarnation] (take 2 (:room prior))))
     :registrations {sid (borrowed id)}
     ;; Only an already inaccessible, borrowed Memory may be omitted from a
     ;; new Run. Its workspace, past reviews and required guards stay intact.
     :exclude-at-fork? (fn [_ room name system]
                         (and (= incarnation (:incarnation room))
                              (= name (system-id system))))
     :authorize (authorizer room-id incarnation id sid organization)}))

(defn register!
  "Stage Memories without exposing their canonical handles to a workspace.
   Authorize before opening any file store. Dvergr checks the grant again
   when staging and when attaching the private version."
  [{:keys [organization file-conn fence]} {:keys [ctx incarnation]} ids]
  (when-not (and organization file-conn fence (gs/workspace-selected? ctx)
                 (not (systems/parent-world? ctx)))
    (throw (ex-info "Memory access refused" {:reason :denied})))
  (locking fence
    (let [view (owner-view @organization incarnation)]
      (doseq [id ids
              :let [uuid (and (string? id) (parse-uuid id))
                    sid (system-id id)]]
        (when-not (and uuid (= id (str uuid)) (permission view incarnation uuid :read))
          (throw (ex-info "Memory access refused" {:reason :denied})))
        (when-not (systems/registration ctx sid)
          (let [conn (file-conn id)]
            (when-not (and (files/connection-for? conn id) (:clean? (repo/status conn)))
              (throw (ex-info "A Memory needs a matching, clean origin" {:reason :denied})))
            (let [system (gs/handle sid conn)]
              ;; Control may pin an interrupted Run's private versions.
              ;; The lease stays with the host and grants no root membership.
              (systems/stage! ctx sid system :repo
                              (assoc (borrowed uuid) :proposal-only? true
                                     :native system :meta {:dvergr.agent.checkpoint/durable? true})))))))))
