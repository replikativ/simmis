(ns is.simm.desktop.git-server
  "Memories at addresses that Git understands. People sign in with an access
   token, clone what they can read, and push branches where they may propose.
   `branches` keeps what they push."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as d]
            [dvergr.agent.sci-program :as sci-program]
            [dvergr.discourse :as discourse]
            [geschichte.repo :as repo]
            [geschichte.server :as server]
            [hasch.core :as hasch]
            [is.simm.decision :as decision]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.branches :as branches]
            [is.simm.desktop.comparison :as comparison]
            [is.simm.desktop.conversation :as conversation]
            [is.simm.desktop.draft :as draft]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.scene-assets :as assets]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-exchange :as exchange]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.large :as large]
            [is.simm.desktop.maintenance :as maintenance]
            [is.simm.desktop.meaning :as meaning]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.programs :as programs]
            [is.simm.desktop.speaker :as speaker])
  (:import [com.sun.net.httpserver HttpExchange]
           [java.io ByteArrayInputStream InputStream]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent Semaphore]))

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(def prefix "/git")

(defn address
  "Where a Memory is, without the host, or with `:review` its repository for
   reviewers. The title makes it readable. Only the start of the id counts, so an
   address survives a new title."
  [{:keys [id title]} & [space]]
  (let [slug (files/slug title)]
    (str prefix "/" (when (seq slug) (str slug "-")) (subs (str id) 0 8) (when (= :review space) "-review") ".git")))

(defn- memory-at
  "The Memory with this address among those that `actor` can read, and which of
   its repositories."
  [db actor name]
  (when-let [[_ start review] (re-find #"(?:^|-)([0-9a-f]{8})(-review)?$" name)]
    (let [found (filter #(str/starts-with? (str (:id %)) start) (:memories (organization/directory db actor)))]
      (when (= 1 (count found)) [(str (:id (first found))) (if review :review :shared)]))))

;; What people read, in the terminal and in the desktop.

(defn- listed [paths]
  (let [n (count paths)]
    (str (str/join ", " (take 5 paths)) (when (> n 5) (str " and " (- n 5) " more")))))

(defn explain
  "Why a proposal cannot be accepted now, or nil."
  [{:keys [state reason paths detail by]}]
  (case state
    :conflict (str "It conflicts with main in " (listed paths) ". Merge main into the branch, resolve that and push again.")
    :refused
    (str "It cannot be accepted: "
         (case reason
           :checks "required checks did not pass."
           :managed (str (listed paths) " defines what records hold, or is a record that it removes. Change those in Simmis.")
           :record (str (listed paths)
                        (case detail
                          (:unknown-type :no-schema) " needs a type that this Memory does not have. Merge main into the branch and adapt it."
                          :conflict " would become a record of another type."
                          :invalid-view " is not a saved table of types that this Memory has."
                          :invalid-value " holds a value or reference that its type does not allow."
                          " is not a valid record of its type."))
           :referenced (str (listed paths) " is still used by " (listed by) ".")
           (:migration-required :alias-rebound)
           "it changes or removes a type or property that this Memory has. A schema can only grow."
           :special (str (listed paths) " is a symbolic link or submodule. Only ordinary files are possible.")
           :limit (if (seq paths) (str (listed paths) " is too large.") "it changes too many files at once.")
           :invalid (if (seq paths) (str (listed paths) " has a name or contents that a Memory does not accept.")
                        "it has contents that a Memory does not accept.")
           (str "its contents could not be read (" (some-> reason name) ").")))
    nil))

(defn- say [origin memory {:keys [event branch title id version merge]}]
  (let [link (str "  " origin "/#proposal=" memory "/" id)]
    (case event
      :opened (into [(str "Proposal opened: " title) link] (some-> (explain merge) vector))
      :updated (into [(str "Version " version " of the proposal: " title) link] (some-> (explain merge) vector))
      :withdrawn [(str "Proposal withdrawn: " title)]
      :current [(str "Proposal unchanged: " title) link]
      [(str "Nothing to propose from " branch ".")])))

;; In the room of the Memory

(defn- pending? "Whether a proposal can still change." [{:keys [status]}] (contains? #{:draft :open} status))

(defn- room-of
  "The open room that a Memory came with."
  [host memory]
  (some (fn [desk] (when (= memory (:native-id desk)) desk)) (vals ((:desks host)))))

(defn- with-checker [host memory]
  ;; A linked room or the author of a push must not choose the machine
  ;; that a Memory charges for verification.
  (assoc (:branches host) :checker (programs/checker (room-of host memory))))

(defn thread
  "The thread in which people discuss a proposal."
  [{:keys [id thread]}]
  (or (some-> thread parse-uuid) (hasch/uuid [::thread id])))

(defn- desk-of
  "The open room in which people discuss a proposal: where it was made, or the
   one that the Memory came with."
  [{:keys [lookup] :as host} memory {:keys [room]}]
  (if room (lookup room) (room-of host memory)))

(defn- person [host actor] (or (some-> actor (->> (organization/person-name (:organization host)))) "Someone"))

(defn- post [{:keys [id]} root text]
  (assoc (discourse/message :automation :team text nil
                            {:role :assistant :object {:kind ::conversation/proposal :id (parse-uuid id)}})
         :thread-root-id root))

(defn- root!
  "The id of the message under which people discuss a proposal. Posts it first
   if it has a thread of its own."
  [control {:keys [title branch status] :as proposal}]
  (let [root (thread proposal)]
    (when-not (speaker/lookup-message control root)
      (require! (nil? (:thread proposal)) :stale)
      (speaker/ensure-post! control (assoc (post proposal root (str (if (= :draft status) "Draft · " "Proposal · ") title "\n\nBranch `" branch "`")) :id root)))
    root))

(defn- tell-room!
  "Say in the room of a proposal what happened to it. Call under the fence. The
   room hears nothing about a draft, or only its end if people discuss it there."
  [host memory {:keys [id status] :as proposal} step text]
  (when-let [{:keys [control]} (desk-of host memory proposal)]
    (when (case status
            :draft false
            :discarded (some? (speaker/lookup-message control (thread proposal)))
            true)
      (let [root (root! control proposal)]
        (speaker/ensure-post! control (assoc (post proposal root text) :id (hasch/uuid [::step id step]) :in-reply-to root))))))

(defn- pushed! [{:keys [fence notify!] :as host} origin memory repository actor {:keys [updates push-options]}]
  (let [made (branches/pushed! repository actor updates push-options)]
    (doseq [{:keys [event version decided] :as proposal} made
            :when (#{:opened :updated :withdrawn} event)]
      (locking fence
        (tell-room! host memory proposal [event version decided]
                    (str (person host actor)
                         (case event :opened " opened this proposal." :updated (str " pushed version " version ".")
                               :withdrawn " withdrew this proposal.")
                         (some->> (explain (:merge proposal)) (str " "))))))
    (when (seq made) (notify!))
    (vec (mapcat (partial say origin memory) made))))

;; Requests

(defn- allowed-update? [host memory repository {:keys [ref kind principal fast-forward?]}]
  (let [branch (when (str/starts-with? ref "refs/heads/") (subs ref 11))]
    (cond
      (nil? branch) "a Memory takes only branches"
      (= "main" branch) "main changes through proposals, push another branch: git push origin HEAD:my-change"
      (> (count branch) 200) "the name of the branch is too long"
      ;; Versions stay readable, but nobody else's branch should vanish.
      (and (or (= :delete kind) (and (= :update kind) (not fast-forward?)))
           (not (branches/author? repository branch principal))
           (not (access/memory-can? host principal :decide memory)))
      "only its author or a reviewer may replace or delete this branch"
      :else true)))

(defn- receive-body!
  "Spool outside the repository lock. Allow a MiB for protocol framing.
   Geschichte enforces the exact pack limit after parsing the command."
  [file ^InputStream body]
  (let [limit (+ exchange/max-pack (* 1024 1024))
        buffer (byte-array 65536)]
    (with-open [out (io/output-stream file)]
      (loop [total 0]
        (let [n (.read body buffer)]
          (cond (neg? n) true
                (> (+ total n) limit) false
                :else (do (.write out buffer 0 n) (recur (+ total n)))))))))

(defn- plain [status message]
  {:status status :headers {"Content-Type" "text/plain; charset=utf-8"}
   :body (ByteArrayInputStream. (.getBytes (str message "\n") "UTF-8"))})

(defn- with-slot [^Semaphore slots f]
  ;; Never wait for capacity while holding a repository or the host fence.
  (if (.tryAcquire slots)
    (try (f) (finally (.release slots)))
    (plain 503 "Git uploads are busy. Try again shortly.")))

(defn- with-upload [slots root request use!]
  (with-slot slots
    (fn []
      (let [tmp (Files/createTempFile ^java.nio.file.Path root ".simmis-push-" ".pack" (make-array FileAttribute 0))]
        (try
          (if (receive-body! (.toFile tmp) (:body request))
            (with-open [body (io/input-stream (.toFile tmp))] (use! body))
            (plain 413 "This push is too large. Push it in several steps."))
          (finally (Files/deleteIfExists tmp)))))))

(defn- lfs [host memory]
  ;; Git and the desktop share the Memory's store. Look it up once per batch.
  (let [conn (delay ((:file-conn host) memory))
        existing (delay (large/store @conn false))]
    (fn [_ create?] (if create? (large/store @conn true) @existing))))

(defn handler
  "A Ring handler for the addresses of `address`. `host` is that of
   `operations/invoke!`."
  [{:keys [organization branches] :as host}]
  (let [slots (Semaphore. 4)]
    (fn [{:keys [uri origin] :as request}]
      (let [actor (some->> (server/credentials request) :secret organization/digest
                           (organization/token-person @organization) str)
            name (second (re-find #"^/git/([^/]+?)(?:\.git)?/" (or uri "")))
            [memory space] (when (and actor name) (memory-at @organization (access/id actor) name))
            lfs? (str/includes? (or uri "") "/info/lfs/")
            may? (fn [op] (and (some? memory)
                               (not (and lfs? (= :review space) (= :write op)))
                               (access/memory-can? host actor (cond (= :review space) :decide (= :write op) :propose :else :read) memory)))
            serve (fn [request options]
                    ((server/handler (merge {:prefix prefix :realm "Simmis" :max-pack-bytes exchange/max-pack
                                             :principal (constantly actor) :may? (comp may? :op)
                                             :lfs (when lfs? (lfs host memory))
                                             :origin origin :max-file-bytes contract/max-large-bytes
                                             :open (fn [_] (branches/serve branches memory space))}
                                            options))
                     request))]
        (when (may? :read) (organization/serve-git! organization (access/id memory)))
        (cond
          (and lfs? (may? :read) (hidden/some? ((:file-conn host) memory)))
          (plain 403 "Git LFS is unavailable while this Memory has hidden files.")
          (and lfs? (= :shared space) (= :put (:request-method request)) (may? :write))
          (with-slot slots
            (fn []
              (try (large/with-room! ((:file-conn host) memory) (or (some-> (get-in request [:headers "content-length"]) parse-long) 0)
                     #(serve request nil))
                   (catch clojure.lang.ExceptionInfo e
                     (case (:reason (ex-data e))
                       :space (plain 507 "The disk of the server is nearly full.")
                       :limit (plain 413 "This file is too large.")
                       (throw e))))))
          (and (may? :read) (hidden/some? ((:file-conn host) memory))
               (or (str/ends-with? uri "/git-upload-pack")
                   (str/includes? (or (:query-string request) "") "git-upload-pack")))
          (plain 403 "This Memory has hidden files, which a clone would contain. Until they are erased or shown again, it can only be pushed to.")
          (not (and (str/ends-with? uri "/git-receive-pack") (may? :write)))
          (serve request nil)
          (large/full? organization)
          (plain 507 "The disk of the server is nearly full.")
          :else
          (with-upload slots (exchange/scratch-root ((:file-conn host) memory)) request
            (fn [body]
              ;; The response here is the short receive-pack status, never the uploaded pack.
              (branches/call (with-checker host memory) memory {:create? true :space space}
                (fn [repository]
                  (update (serve (assoc request :body body)
                                 {:open (constantly (:objects repository))
                                  :may-update? #(allowed-update? host memory repository %)
                                  :on-push #(pushed! host origin memory repository actor %)})
                          :body (fn [body] (with-open [^java.io.InputStream in body]
                                             (ByteArrayInputStream. (.readAllBytes in))))))))))))))

(defn ring-request
  "An HTTP request as a Ring map."
  [^HttpExchange exchange]
  (let [uri (.getRequestURI exchange)]
    {:request-method (keyword (str/lower-case (.getRequestMethod exchange)))
     :uri (.getPath uri) :query-string (.getRawQuery uri)
     :headers (into {} (map (fn [[k v]] [(str/lower-case k) (str/join "," v)])) (.getRequestHeaders exchange))
     :body (.getRequestBody exchange)}))

(defn answer!
  "Send a Ring response."
  [^HttpExchange exchange {:keys [status headers body]}]
  (doseq [[k v] headers] (.set (.getResponseHeaders exchange) k (str v)))
  (if body
    (with-open [^java.io.InputStream in body]
      (let [length (some-> (get headers "Content-Length") str parse-long)]
        ;; Zero is as long as it takes.
        (.sendResponseHeaders exchange status (cond (nil? length) 0 (zero? length) -1 :else length))
        (when-not (= 0 length) (with-open [out (.getResponseBody exchange)] (io/copy in out)))))
    (.sendResponseHeaders exchange status -1)))

(defn exchange!
  "Answer one HTTP request with `handler`. `origin` is the address that people
   know this server by."
  [handler ^HttpExchange exchange origin]
  (with-open [exchange exchange]
    (answer! exchange (handler (assoc (ring-request exchange) :origin origin)))))

(defn propose!
  "Make the changes of an agent or of an edit in Simmis a proposal, see
   `branches/propose!`. The caller authorizes and lets people know. What somebody
   `asked?` for who does not decide is a draft: they see it first and propose it."
  [{:keys [organization] :as host} actor memory {:keys [asked?] :as given}]
  (organization/serve-git! organization (access/id memory))
  (let [first? (and asked? (not (access/memory-can? host actor :decide memory)))]
    (some-> (branches/propose! (with-checker host memory) memory actor
                               (cond-> (dissoc given :asked?) first? (assoc :status :draft)))
            (assoc :memory memory))))

;; Commands. They take a while, so never call them inside the fence.

(defn- named [host row]
  (cond-> row
    (:author row) (assoc :author-name (person host (:author row)))
    (:decided-by row) (assoc :decided-name (person host (:decided-by row)))))

(defn- may-read?
  "Whether `actor` can read this proposal: whoever reads the Memory if it was
   pushed there, otherwise its reviewers and who made it."
  [host actor memory {:keys [space author]}]
  (and (access/memory-can? host actor :read memory)
       (or (= :shared space) (= actor author) (access/memory-can? host actor :decide memory))))

(defn playtest-source
  "One viewer of an immutable pair. Recheck room and proposal access each
   time. A change in the live Memory may hide a file even in an old commit."
  [{:keys [branches fence file-conn] :as host} memory path pin principals!]
  (require! (and (string? path) (str/ends-with? path ".model.clj")
                 (string? (:proposal pin)) (parse-uuid (:proposal pin))
                 (pos-int? (:version pin)) (string? (:tip pin))) :invalid)
  (files/check-path! path)
  (let [scene (str/replace path #"\.model\.clj$" ".scene.js")
        check! (fn []
                 (locking fence
                   (let [people (principals!)
                         row (branches/row branches memory (:proposal pin))]
                     (require! (and row (seq people) (every? #(may-read? host % memory row) people)) :denied)
                     (require! (pending? row) :stale))))
        cache (atom nil)]
    (fn []
      (check!)
      (let [live (file-conn memory)
            tx (:max-tx @live)
            prior @cache]
        (if (and tx (= tx (:tx prior)))
          (:pair prior)
          (let [[rules code] (mapv files/decode (branches/playtest-files branches memory pin [path scene]))
                ;; Only a renderer needs media. Recheck access around the
                ;; complete read, including when the pair came from the cache.
                pair (cond-> {:text rules :code code}
                       (and code (str/includes? code "// @asset"))
                       (assoc :load-assets
                              (fn []
                                (check!)
                                (let [before (:max-tx @live)
                                      base (str/replace path #"\.model\.clj$" "")
                                      result (assets/bundle base code
                                                            #(first (branches/playtest-files branches memory pin [%])))]
                                  (check!)
                                  (require! (= before (:max-tx @live)) :stale)
                                  result))))]
            (check!)
            (require! (and rules code) :missing)
            (require! (= tx (:max-tx @live)) :stale)
            (reset! cache {:tx tx :pair pair})
            pair))))))

(defn- placed
  "Say in which room and thread people discuss a proposal, if `actor` can enter
   the room. The thread may have no message yet."
  [host actor {:keys [memory] :as row}]
  (let [desk (desk-of host memory row)]
    (if (and desk (access/can? desk actor :read))
      (assoc row :room (:room-id desk) :thread (str (thread row)))
      (dissoc row :room :thread :runs))))

(defn- find-row
  "One proposal that `actor` can read, with its `:memory`. Never waits."
  [{:keys [organization branches] :as host} actor id]
  (some (fn [memory]
          (let [memory (str (:id memory))
                row (branches/row branches memory id)]
            (when (and row (may-read? host actor memory row)) (assoc row :memory memory))))
        (:memories (organization/directory @organization (access/id actor)))))

(defn in-room
  "One proposal that people discuss in this `room`, with its `:memory` and
   `:thread-id`. Never waits."
  [host actor room id]
  (let [{:keys [memory] :as row} (find-row host actor id)
        {:keys [room-id control]} (when row (desk-of host memory row))]
    (require! (and row (= room room-id)) :denied)
    (assoc row :thread-id (str (thread row)) :started? (boolean (speaker/lookup-message control (thread row)))
           :check-failure (branches/check-failure (with-checker host memory) memory (:tip row)))))

(defn discuss!
  "Begin the thread of a proposal unless there is one. Returns its id."
  [host {:keys [memory] :as row}]
  (str (root! (:control (desk-of host memory row)) row)))

(defn rows
  "Those of the proposals `ids` that `actor` can read."
  [host actor ids]
  (into [] (keep #(some->> (find-row host actor %) (placed host actor) (named host)))
        ids))

(defn listing
  "The proposals that `actor` can read, for the directory. Never waits."
  ([{:keys [organization] :as host} actor]
   (listing host actor (:memories (organization/directory @organization (access/id actor)))))
  ([{:keys [branches] :as host} actor memories]
    (vec (for [{:keys [id title]} memories
               :let [memory (str id) entries (seq (branches/listing branches memory))]
               :when entries
               :let [decide? (access/memory-can? host actor :decide memory)]
               row entries :when (may-read? host actor memory row)]
           (assoc (placed host actor (named host (assoc row :memory memory)))
                  :memory-title title :decide? decide? :mine? (= actor (:author row)))))))

(defn- source-id [^bytes bytes]
  (when (<= 1 (alength bytes) sci-program/max-source-bytes)
    (str (hasch/uuid bytes))))

(defn- compared
  "The changes of a proposal for people. `main` has what the Memory has now,
   while that matters."
  [conn {:keys [changes] :as proposal}]
  (let [main (atom @conn)
        pending? (pending? proposal)
        head (files/head main)]
    (mapv (fn [{:keys [path before after] :as change}]
            (if-not (contains? change :before)
              change
              ;; The comparison contains either the complete decoded UTF-8 file
              ;; or no text. Never derive a program identity from a merged page.
              (let [source (when (and (= :draft (:status proposal)) after (str/ends-with? path ".clj"))
                             (source-id (.getBytes ^String after "UTF-8")))
                    now (when pending? (files/source main path head))
                    state (cond (not pending?) {:state :base}
                                (= now before) {:state :base}
                                (= now after) {:state :submitted}
                                (nil? now) {:state :absent}
                                :else {:state :changed :text now})]
                (cond-> (assoc change :comparison (comparison/review-file (partial files/source main)
                                                                          {:files {path state} :revision head} change))
                  source (assoc :source-id source)
                  pending? (assoc :main state)))))
          changes)))

(defn- wiki-impact
  "How the links between pages change, and which messages the new text cites."
  [conn changes]
  (let [pages (filter #(and (kg/markdown? (:path %)) (contains? % :before)) changes)]
    (when (<= 1 (count pages) 24)
      (try
        (let [db @conn
              staged (d/db-with db (kg/changes db (into {} (for [{:keys [path after]} pages] [path [after (hasch/uuid after)]]))))
              paths (set (map :path pages))]
          (into [] (comp (map (fn [{:keys [path before after]}]
                                (assoc (kg/link-impact db staged paths path) :sources (maintenance/sources-added before after))))
                         (filter #(some seq ((juxt :links :sources) %))))
                pages))
        ;; Why it cannot be merged is told elsewhere.
        (catch clojure.lang.ExceptionInfo e (when-not (:reason (ex-data e)) (throw e)))))))

(defn- people-and-agents
  "Who can work on a proposal: the last posts of its thread, and the agents that
   `actor` may ask for another version."
  [{:keys [state models] :as desk} actor thread {:keys [space] :as row}]
  (cond-> {}
    thread
    (assoc :thread thread
           :discussion (mapv #(select-keys % [:id :author :text :time])
                             (:chat (conversation/window desk {:thread thread :actor actor :limit 6}))))
    (and models (= :review space) (pending? row) (or (access/can? desk actor :admin) (= actor (:author row))))
    (merge (let [s @state routes (remove #{"rehearsal"} (:routes models))
                 owner? (access/can? desk actor :admin)
                 available (for [{:keys [id handle active] :as a} (agents/visible s)
                                 :when (and active (access/asks? desk actor id))]
                             {:id id :handle handle :route (:route (agents/effective s a))})]
             (cond-> {:manage-agents? owner?
                      :funded? (nil? (:unfunded (allowance/funds desk false)))
                      ;; Others can ask only as the owner configured the agent.
                      :agents (vec (for [{:keys [route] :as a} available
                                         model (cond (some #{route} routes) [route] owner? (sort routes))]
                                     (assoc a :route model :usual? (= model route))))}
               ;; A deterministic program can run without a paid model.
               (and owner? (= :draft (:status row)) (some #{"rehearsal"} (:routes models)))
               (assoc :rehearsal-agents (mapv #(assoc % :route "rehearsal") available)))))))

(defn read!
  "One proposal in full, or with `:side` one of its files `before` or `after`, or
   with `:effects` what it changes in them and what in the Memory uses that, or
   with `:findings` what checks find in its code that they did not before."
  [{:keys [fence branches file-conn] :as host} actor {:keys [memory proposal path side effects findings] :as request}]
  (let [row (branches/row branches memory proposal)
        may! #(require! (may-read? host actor memory row) :denied)
        _ (may!)]
    (cond
      effects
      (let [{:keys [files more?]} (branches/compared branches memory proposal request)
            found (meaning/effects (file-conn memory) files)]
        (locking fence (may!))
        {:effects (update found :more? #(or % more?))})

      findings
      (let [found (meaning/findings (branches/both-files branches memory proposal request))]
        (locking fence (may!))
        {:findings found})

      side
      (let [bytes (branches/file branches memory proposal request)]
        (locking fence (may!))
        {:document (merge {:path path :side side}
                          (when-let [id (and (= side "after") (source-id bytes))] {:source-id id})
                          (files/contents (file-conn memory) bytes))})

      :else
      (let [found (branches/detail (with-checker host memory) memory proposal request)
            _ (require! found :missing)
            conn (file-conn memory)
            impact (when (pending? found) (wiki-impact conn (:changes found)))
            found (cond-> (assoc found :changes (compared conn found)) (seq impact) (assoc :wiki-impact impact))]
        (locking fence
          (may!)
          (let [desk (desk-of host memory row)
                enter? (and desk (access/can? desk actor :read))
                thread (when (and enter? (speaker/lookup-message (:control desk) (thread row))) (str (thread row)))]
            {:proposal
             (-> (named host (placed host actor (assoc found :space (:space row) :memory memory)))
                 (assoc :propose? (access/memory-can? host actor :propose memory)
                        :decide? (access/memory-can? host actor :decide memory)
                        :missing (decision/missing
                                  {:status (:status found) :seen (get-in found [:shown :oid]) :tip (:tip found)
                                   :parent (:builds-on found) :merge (:merge found) :steps (:steps found)
                                   :agrees? (access/memory-can? host actor :decide memory)
                                   ;; Only people whom one meets in the room of the proposal anyway.
                                   :people (when enter?
                                             (for [{:keys [name] who :actor} (access/members desk)
                                                   :when (and (not= who actor) (access/memory-can? host who :decide memory))]
                                               name))})
                        :mine? (= actor (:author found)))
                 (dissoc :thread :steps)
                 (update :versions (partial mapv #(cond-> (assoc % :by-name (person host (:by %))) (not enter?) (dissoc :run))))
                 (update :commits (partial mapv #(assoc % :author-name (or (organization/person-name (:organization host) (:author %))
                                                                           (:author %)))))
                 (cond-> (explain (:merge found)) (assoc-in [:merge :explanation] (explain (:merge found)))
                         (or (= :shared (:space row)) (access/memory-can? host actor :decide memory))
                         (assoc :git (address (some #(when (= memory (str (:id %))) %)
                                                    (:memories (organization/directory @(:organization host) (access/id actor))))
                                              (:space row))))
                 (merge (when enter? (people-and-agents desk actor thread row))))}))))))

(defn save-draft!
  "Save an edited page in a draft, a new one unless `proposal` names it. The room
   hears nothing. `authorize!` checks the room that the page is open in."
  [{:keys [fence branches file-conn organization notify!] :as host} actor
   {:keys [command memory proposal room] :as request} authorize!]
  (let [may! (fn []
               (authorize!)
               (require! (and (access/memory-can? host actor :read memory) (access/memory-can? host actor :propose memory)) :denied)
               (when proposal
                 (let [row (branches/row branches memory proposal)]
                   (require! (and row (may-read? host actor memory row)
                                  (or (= actor (:author row)) (access/memory-can? host actor :decide memory))) :denied))))
        _ (may!)
        _ (organization/serve-git! organization (access/id memory))
        {:keys [id title version tip]}
        (branches/save-draft! branches memory actor
                              (merge (draft/change (file-conn memory) request)
                                     {:command command :proposal proposal :room room})
                              (fn [publish!] (locking fence (may!) (publish!))))]
    (notify!)
    {:receipt {:command command :memory memory :proposal id :title title :version version :tip tip}}))

;; The Memory with a proposal in it

(defn- readable-row! [{:keys [branches] :as host} actor memory proposal]
  (let [row (branches/row branches memory proposal)]
    (require! (and row (access/memory-can? host actor :read memory) (may-read? host actor memory row)) :denied)
    row))

(defn viewed
  "The Memory with a proposal in it, as a connection for reading and with the
   `:paths` that conflict and the `:steps` that were overtaken, see `branches/view!`. Never waits."
  [{:keys [branches] :as host} actor memory proposal]
  (readable-row! host actor memory proposal)
  (let [{:keys [db paths steps error] :as found} (branches/view branches memory proposal)]
    (when-not found (throw (ex-info "Not there yet" {:reason :preparing})))
    (when error (throw (ex-info "This proposal does not fit the Memory" {:reason (:reason error) :problem (:path error)})))
    {:conn (atom db) :paths paths :steps steps}))

(def ^:private longest-look-ms 5000)

(defn prepare-view!
  "Bring `viewed` up to date. That can take long, or somebody else is changing the
   proposals of this Memory. Then those who watch are told once it is there."
  [{:keys [branches fence notify!] :as host} actor memory proposal]
  (locking fence (readable-row! host actor memory proposal))
  (when-not (branches/view branches memory proposal)
    (let [there (promise)]
      (.start (Thread/ofVirtual)
              #(try (branches/view! branches memory proposal)
                    ;; The second to deliver, if nobody waits any more.
                    (finally (when-not (deliver there true) (notify!)))))
      (when (= :late (deref there longest-look-ms :late))
        (deliver there :late)))))

(defn change!
  "Do what `write!` does to the Memory in a proposal, or in a new draft without
   `proposal`. Who may propose but not change this one gets a draft that builds on
   it. `authorize!` checks the room that the page is open in."
  [{:keys [fence branches organization notify!] :as host} actor {:keys [command memory proposal basis room]} authorize! write!]
  (let [may! (fn []
               (authorize!)
               (require! (and (access/memory-can? host actor :read memory) (access/memory-can? host actor :propose memory)) :denied)
               (when proposal (readable-row! host actor memory proposal)))
        row (locking fence (may!))
        own? (boolean (and row (or (= actor (:author row)) (access/memory-can? host actor :decide memory))))
        _ (organization/serve-git! organization (access/id memory))
        reply (volatile! nil)
        {:keys [id title version tip revision status]}
        (branches/change! (with-checker host memory) memory actor
                          {:command command :proposal proposal :own? own? :basis basis :room room}
                          (fn [child] (let [made (write! child)] (vreset! reply (:reply made)) made))
                          (fn [publish!] (locking fence (may!) (publish!))))]
    (when (and own? (= :open status))
      (locking fence
        (tell-room! host memory (branches/row branches memory id) [:updated version nil]
                    (str (person host actor) " saved version " version "."))))
    (notify!)
    (update @reply :receipt merge {:command command :memory memory :proposal id :title title :version version :tip tip :revision revision})))

(defn decide!
  "Accept, reject or withdraw exactly the version that the person has seen, or
   propose or discard a draft."
  [{:keys [fence branches notify!] :as host} actor {:keys [command memory proposal tip decision title]}]
  (require! (access/memory-can? host actor :read memory) :denied)
  (let [{:keys [branch author agent] :as found} (branches/row branches memory proposal)
        _ (require! found :missing)
        may! (fn []
               (require! (or (access/memory-can? host actor :decide memory)
                             (and (#{"proposed" "discarded" "withdrawn"} decision) (= actor author)
                                  (access/memory-can? host actor :propose memory))) :denied))
        fence! (fn [publish!] (locking fence (may!) (publish!)))
        _ (may!)
        result (case decision
                 "proposed" (branches/open-draft! (with-checker host memory) memory proposal tip title fence!)
                 "accepted"
                 (branches/accept! (with-checker host memory) memory actor proposal tip
                                   (str (:title found) "\n\nMerges the branch " branch
                                        (when author (str " by " (when agent (str agent " for ")) (person host author))) ".")
                                   fence!)
                 (branches/close! branches memory actor proposal tip (keyword decision) fence!))]
    (locking fence
      (tell-room! host memory result decision
                  (str (person host actor) (case decision "withdrawn" " withdrew" (str " " decision)) " this proposal.")))
    (notify!)
    {:receipt {:command command :proposal proposal :decision decision :revision (:revision result)}}))
