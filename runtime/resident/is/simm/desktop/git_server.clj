(ns is.simm.desktop.git-server
  "Memories at addresses that Git understands. People sign in with an access
   token, clone what they can read, and push branches where they may propose.
   `branches` keeps what they push."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.discourse :as discourse]
            [geschichte.server :as server]
            [hasch.core :as hasch]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.branches :as branches]
            [is.simm.desktop.comparison :as comparison]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.speaker :as speaker])
  (:import [com.sun.net.httpserver HttpExchange]
           [java.io ByteArrayInputStream File]))

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(def prefix "/git")

(defn address
  "Where a Memory is, without the host, or with `:review` its repository for
   reviewers. The title makes it readable. Only the start of the id counts, so an
   address survives a new title."
  [{:keys [id title]} & [space]]
  (let [slug (-> (java.text.Normalizer/normalize (or title "") java.text.Normalizer$Form/NFD)
                 (str/replace #"\p{M}" "") str/lower-case
                 (str/replace #"[^a-z0-9]+" "-") (str/replace #"^-+|-+$" ""))
        slug (subs slug 0 (min 40 (count slug)))]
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
           :managed (str (listed paths) " defines what records hold, or is a record that it removes. Change those in Simmis.")
           :record (str (listed paths)
                        (case detail
                          (:stale :no-schema) " needs a type that this Memory does not have in this form. Merge main into the branch and adapt it."
                          :conflict " would become a record of another type."
                          :invalid-value " holds a value or reference that its type does not allow."
                          " is not a valid record of its type."))
           :referenced (str (listed paths) " is still used by " (listed by) ".")
           :special (str (listed paths) " is a symbolic link or submodule. Only ordinary files are possible.")
           :unrelated "its history has no commit in common with main. Start from a clone of this Memory."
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

(defn- room-of
  "The open room that a Memory came with."
  [host memory]
  (some (fn [desk] (when (= memory (:native-id desk)) desk)) (vals ((:desks host)))))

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

(defn- tell-room!
  "Say in the room of a proposal what happened to it. Call under the fence."
  [host memory {:keys [id title branch] :as proposal} step text]
  (when-let [{:keys [control]} (desk-of host memory proposal)]
    (let [root (thread proposal)
          post (fn [text] (assoc (discourse/message :automation :team text nil {:role :assistant}) :thread-root-id root))]
      (when-not (speaker/lookup-message control root)
        (speaker/ensure-post! control (assoc (post (str "Proposal · " title "\n\nBranch `" branch "`")) :id root)))
      (speaker/ensure-post! control (assoc (post text) :id (hasch/uuid [::step id step]) :in-reply-to root)))))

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

(defn- received
  "The body of a push in a file, so that a slow client keeps nobody waiting.
   Nil if it is too large."
  ^File [{:keys [body]}]
  (let [file (File/createTempFile "simmis-push-" ".pack")
        limit (+ branches/max-pack (* 1024 1024))]
    (try
      (with-open [out (io/output-stream file)]
        (let [buffer (byte-array 65536)]
          (loop [total 0]
            (let [n (.read ^java.io.InputStream body buffer)]
              (cond (neg? n) file
                    (> (+ total n) limit) (do (.delete file) nil)
                    :else (do (.write out buffer 0 n) (recur (+ total n))))))))
      (catch Throwable e (.delete file) (throw e)))))

(defn- plain [status message]
  {:status status :headers {"Content-Type" "text/plain; charset=utf-8"}
   :body (ByteArrayInputStream. (.getBytes (str message "\n") "UTF-8"))})

(defn handler
  "A Ring handler for the addresses of `address`. `host` is that of
   `operations/invoke!`."
  [{:keys [organization branches] :as host}]
  (fn [{:keys [uri origin] :as request}]
    (let [actor (some->> (server/credentials request) :secret organization/digest
                         (organization/token-person @organization) str)
          name (second (re-find #"^/git/([^/]+?)(?:\.git)?/" (or uri "")))
          [memory space] (when (and actor name) (memory-at @organization (access/id actor) name))
          may? (fn [op] (and (some? memory)
                             (access/memory-can? host actor (cond (= :review space) :decide (= :write op) :propose :else :read) memory)))
          serve (fn [request options]
                  ((server/handler (merge {:prefix prefix :realm "Simmis" :max-pack-bytes branches/max-pack
                                           :principal (constantly actor) :may? (comp may? :op)
                                           :open (fn [_] (branches/serve branches memory space))}
                                          options))
                   request))]
      (when (may? :read) (organization/serve-git! organization (access/id memory)))
      (if-not (and (str/ends-with? uri "/git-receive-pack") (may? :write))
        (serve request nil)
        (if-let [file (received request)]
          (try
            ;; Nobody else may change this repository until the push is answered.
            ;; It is served from another thread, which must not ask for it again.
            (with-open [body (io/input-stream file)]
              (branches/call branches memory {:create? true :space space}
                (fn [repository]
                  (update (serve (assoc request :body body)
                                 {:open (constantly (:objects repository))
                                  :may-update? #(allowed-update? host memory repository %)
                                  :on-push #(pushed! host origin memory repository actor %)})
                          :body (fn [body] (with-open [^java.io.InputStream in body]
                                             (ByteArrayInputStream. (.readAllBytes in))))))))
            (finally (.delete file)))
          (plain 413 "This push is too large. Push it in several steps."))))))

(defn exchange!
  "Answer one HTTP request with `handler`. `origin` is the address that people
   know this server by."
  [handler ^HttpExchange exchange origin]
  (with-open [exchange exchange]
    (let [uri (.getRequestURI exchange)
          {:keys [status headers body]}
          (handler {:request-method (keyword (str/lower-case (.getRequestMethod exchange)))
                    :uri (.getPath uri) :query-string (.getRawQuery uri) :origin origin
                    :headers (into {} (map (fn [[k v]] [(str/lower-case k) (str/join "," v)])) (.getRequestHeaders exchange))
                    :body (.getRequestBody exchange)})]
      (doseq [[k v] headers] (.set (.getResponseHeaders exchange) k (str v)))
      (if body
        (with-open [^java.io.InputStream in body]
          (.sendResponseHeaders exchange status 0) ; as long as it takes
          (with-open [out (.getResponseBody exchange)] (io/copy in out)))
        (.sendResponseHeaders exchange status -1)))))

(defn propose!
  "Make the changes of an agent or of an edit in Simmis a proposal, see
   `branches/propose!`. The caller authorizes and lets people know."
  [{:keys [organization branches]} actor memory given]
  (organization/serve-git! organization (access/id memory))
  (some-> (branches/propose! branches memory actor given) (assoc :memory memory)))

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

(defn- placed
  "Leave out the room if `actor` cannot enter it."
  [{:keys [lookup] :as host} actor {:keys [room] :as row}]
  (cond-> row
    (and room (not (some-> (lookup room) (access/can? actor :read)))) (dissoc :room :thread :runs)))

(defn listing
  "The proposals that `actor` can read, for the directory. Never waits."
  [{:keys [organization branches] :as host} actor]
  (let [db @organization]
    (vec (for [{:keys [id title]} (:memories (organization/directory db (access/id actor)))
               :let [memory (str id) decide? (access/memory-can? host actor :decide memory)]
               row (branches/listing branches memory) :when (may-read? host actor memory row)]
           (assoc (placed host actor (named host row)) :memory memory :memory-title title :decide? decide?)))))

(defn read!
  "One proposal in full."
  [{:keys [fence branches] :as host} actor {:keys [memory proposal] :as request}]
  (let [row (branches/row branches memory proposal)
        may! #(require! (may-read? host actor memory row) :denied)
        _ (may!)
        found (some-> (branches/detail branches memory proposal request)
                      (update :changes (partial mapv #(cond-> % (contains? % :before)
                                                        (assoc :comparison (comparison/project %))))))]
    (require! found :missing)
    (locking fence
      (may!)
      {:proposal
       (-> (named host found)
           (assoc :memory memory :decide? (access/memory-can? host actor :decide memory)
                  :mine? (= actor (:author found)))
           (update :versions (partial mapv #(assoc % :by-name (person host (:by %)))))
           (update :commits (partial mapv #(assoc % :author-name (or (organization/person-name (:organization host) (:author %))
                                                                     (:author %)))))
           (cond-> (explain (:merge found)) (assoc-in [:merge :explanation] (explain (:merge found))))
           (dissoc :thread)
           (as-> found
             (let [{:keys [room-id control] :as desk} (desk-of host memory found)
                   root (thread row)]
               (cond-> (placed host actor found)
                 (and desk (access/can? desk actor :read) (speaker/lookup-message control root))
                 (assoc :room room-id :thread (str root))))))})))

(defn decide!
  "Accept, reject or withdraw exactly the version that the person has seen."
  [{:keys [fence branches notify!] :as host} actor {:keys [command memory proposal tip decision]}]
  (require! (access/memory-can? host actor :read memory) :denied)
  (let [{:keys [title branch author agent] :as found} (branches/row branches memory proposal)
        _ (require! found :missing)
        may! (fn []
               (require! (or (access/memory-can? host actor :decide memory)
                             (and (= "withdrawn" decision) (= actor author)
                                  (access/memory-can? host actor :propose memory))) :denied))
        fence! (fn [publish!] (locking fence (may!) (publish!)))
        _ (may!)
        result (if (= "accepted" decision)
                 (branches/accept! branches memory actor proposal tip
                                   (str title "\n\nMerges the branch " branch
                                        (when author (str " by " (when agent (str agent " for ")) (person host author))) ".")
                                   fence!)
                 (branches/close! branches memory actor proposal tip (keyword decision) fence!))]
    (locking fence
      (tell-room! host memory result decision
                  (str (person host actor) (case decision "withdrawn" " withdrew" (str " " decision)) " this proposal.")))
    (notify!)
    {:receipt {:command command :proposal proposal :decision decision :revision (:revision result)}}))
