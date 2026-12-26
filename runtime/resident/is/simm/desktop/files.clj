(ns is.simm.desktop.files
  "One dedicated Geschichte main branch per Memory. The host admits a path
   and holds its policy fence until publication. This store owns its entire
   working tree and index. Readers see only published commits."
  (:require [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [datahike.api :as d]
            [datahike.experimental.diff :as delta]
            [geschichte.repo :as repo]
            [geschichte.code :as code]
            [is.simm.desktop.books :as books]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.grid :as grid]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.office :as office]
            [is.simm.desktop.package :as package]
            [hasch.core :as hasch]
            [is.simm.desktop.search-index :as finder]
            [is.simm.desktop.forms :as forms]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.meaning :as meaning]
            [is.simm.desktop.notebook :as notebook]
            [is.simm.desktop.outline :as outline]
            [is.simm.desktop.properties :as properties]
            [is.simm.schema.managed :as managed])
  (:import [java.nio.charset StandardCharsets]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- uuid-text? [s]
  (and (string? s) (some-> (parse-uuid s) str (= s))))

(def ^:private schema
  [{:db/ident :file-save/id :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one :db/unique :db.unique/value}
   {:db/ident :file-save/actor :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :file-save/digest :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one}
   {:db/ident :file-save/revision :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one}])

(def ^:private adoption-attribute
  {:db/ident :file-save/adoption :db/valueType :db.type/string :db/cardinality :db.cardinality/one})

;; A no-op adoption can point to an existing head. Only an adoption that
;; created a commit owns the reverse link, with one indexed lookup per commit.
(def ^:private publication-attribute
  {:db/ident :file-save/published :db/valueType :db.type/uuid
   :db/cardinality :db.cardinality/one :db/unique :db.unique/value})

(defn publishing-review [conn revision]
  (some-> (d/entity @conn [:file-save/published (parse-uuid revision)]) :file-save/id str))

(declare install-search!)

(defn install! [conn]
  (repo/init! conn {:name "Memory"})
  (check (= repo/default-branch (repo/current-ref conn)) :unavailable)
  (when-not (d/entity @conn [:db/ident :file-save/id])
    (d/transact conn schema))
  (when-not (d/entity @conn [:db/ident :file-save/adoption])
    (d/transact conn [adoption-attribute]))
  (when-not (d/entity @conn [:db/ident :file-save/published])
    (d/transact conn [publication-attribute]))
  (when-not (d/entity @conn [:db/ident :kg/name])
    (check (nil? (repo/head-commit conn)) :unavailable)
    (d/transact conn kg/schema))
  (when-not (d/entity @conn [:db/ident :property/id])
    (d/transact conn properties/schema))
  (hidden/install! conn)
  (install-search! conn)
  (code/install! conn)
  ;; Publishing needs an index that is at the head and made by these versions of
  ;; the readers.
  (meaning/index! conn))

(defn- open! [root id]
  (check (or (= id ::review) (uuid-text? id)) :invalid)
  (let [folder (io/file (.getCanonicalFile (io/file root)) (if (= id ::review) "review-blobs" (str "memory-" id)))
        _ (check (= folder (.getCanonicalFile folder)) :invalid)
        path (.getPath folder)
        config {:schema-flexibility :write :keep-history? true
                :store {:backend :file :path path :id (hasch/uuid [::store (str id)])}}]
    (when-not (d/database-exists? config) (d/create-database config))
    (let [conn (d/connect config)]
      (try (if (= id ::review) (repo/init! conn {:name "Review"}) (do (install! conn) (books/guard! conn) (hidden/open! conn))) conn
           (catch Throwable e (d/release conn) (throw e))))))

(def ^:private names
  "How the open stores name people: a function of a person's id, by store."
  (atom {}))

(defn- store-id [conn] (get-in (:config @conn) [:store :id]))

(defn author
  "Whom a commit names as its author, for Git: the person's name, with their id
   in place of an address. A person's address is nobody else's business."
  [conn actor]
  (let [name-of (get @names (store-id conn))
        name (some-> name-of (apply [actor]) (str/replace #"[\p{Cntrl}<>]+" " ") str/trim not-empty)]
    (if name (str name " <" actor "@people.simmis.invalid>") actor)))

(defn slug
  "A short form of `text` for addresses and branches."
  [text]
  (let [plain (-> (java.text.Normalizer/normalize (or text "") java.text.Normalizer$Form/NFD)
                  (str/replace #"\p{M}" "") str/lower-case (str/replace #"[^a-z0-9]+" "-"))]
    (str/replace (subs plain 0 (min 40 (count plain))) #"^-+|-+$" "")))

(defn author-id
  "The person whom `author` named, or else the name the commit gives."
  [author]
  (or (second (re-find #"<([^<>@]+)@people\.simmis\.invalid>$" (or author "")))
      (second (re-matches #"(.*\S)\s*<[^<>]*>" (or author "")))
      author))

(defn with-stores
  "Inside the host's exclusive profile lease, serve receives a lazy lookup
   function. Finish all uses of the returned connections before leaving serve.
   `:name-of` gives a person's name by id, for the commits they make."
  ([root serve] (with-stores root nil serve))
  ([root {:keys [name-of]} serve]
   (let [stores (atom {})
         lookup (fn [id]
                  (locking stores
                    (check @stores :unavailable)
                    (or (get @stores id)
                        (let [conn (open! root id)]
                          (when name-of (swap! names assoc (store-id conn) name-of))
                          (swap! stores assoc id conn)
                          conn))))]
     ;; Unadopted bytes must never enter a queryable Memory or the room journal.
     (try (serve lookup)
          (finally
            (let [all (locking stores (vals (first (reset-vals! stores nil))))
                  _ (swap! names #(apply dissoc % (map store-id all)))
                  failures (doall (keep #(try (hidden/close! %) (books/unguard! %) (d/release %) nil (catch Throwable e e)) all))]
              (when (seq failures) (throw (first failures)))))))))

(defn archive-store [lookup]
  (lookup ::review))

(defn with-store [root id f]
  (with-stores root #(f (% id))))

(defn head [conn]
  (or (some-> (repo/head-commit conn) :geschichte.commit/id str) "empty"))

(defn state
  "What a reader compares to know whether there is anything new: the head, and
   what is hidden."
  [conn]
  (str/join "/" (remove nil? [(head conn) (hidden/version conn)])))

(defn revision! [conn revision]
  (let [r (or revision (head conn))]
    (check (or (= r "empty")
               (and (uuid-text? r) (repo/commit-by-id conn (parse-uuid r))))
           :missing)
    r))

(defn tree
  ([conn] (tree conn nil))
  ([conn revision]
   (let [snapshot (atom @conn)
         r (revision! snapshot revision)
         entries (when-not (= r "empty") (hidden/tree-at snapshot (parse-uuid r)))]
     {:revision r :files (mapv (fn [[path entry]] {:path path :size (:size entry)}) entries)})))

(defn listing
  "Project one directory or path search from a published tree, without blobs."
  [{:keys [files revision]} {:keys [folder search after-path]}]
  (let [prefix (if (= folder "/") "" (str folder "/"))
        needle (some-> search str/trim str/lower-case)
        _ (check (and (not (and folder search)) (or folder (seq needle))) :invalid)
        entries (->> files
                     (keep (fn [{:keys [path] :as file}]
                             (cond
                               needle (when (str/includes? (str/lower-case path) needle) file)
                               (str/starts-with? path prefix)
                               (if-let [i (str/index-of path "/" (count prefix))]
                                 {:path (subs path 0 i) :folder? true}
                                 file))))
                     distinct (sort-by :path)
                     (drop-while #(and after-path (not (pos? (compare (:path %) after-path)))))
                     (take 101) vec)]
    {:revision revision :files (vec (take 100 entries))
     :next (when (> (count entries) 100) (:path (nth entries 99)))}))

(defn- commit-rows [db commits]
  (let [mask (hidden/mask db)]
   (mapv (fn [commit]
          {:revision (str (:geschichte.commit/id commit))
           :parents (mapv (comp str :geschichte.commit/id) (:geschichte.commit/parents commit))
           :message (mask (:geschichte.commit/message commit))
           :author (author-id (:geschichte.commit/author commit))
           :time (.getTime ^java.util.Date (:geschichte.commit/time commit))})
         commits)))

(defn history [conn]
  (let [snapshot (atom @conn)]
    {:revision (head snapshot)
     :history (commit-rows @snapshot (repo/log snapshot {:limit 100}))}))

(defn history-window
  "Continue Geschichte's breadth-first walk. The frontier consists of
   unconsumed starts followed by newly encountered parents in log order.
   Keep IDs only. Never retain the connection or DB in a continuation."
  [snapshot {:keys [frontier seen] :or {seen #{}}}]
  (let [commits (repo/log snapshot {:limit 100 :exclude seen
                                    :starts (mapv #(hash-map :geschichte.commit/id %) frontier)})
        visited (into seen (map :geschichte.commit/id) commits)
        pending (into [] (comp (remove visited) (distinct))
                      (concat frontier (map :geschichte.commit/id (mapcat :geschichte.commit/parents commits))))]
    (check (every? :geschichte.commit/id commits) :stale)
    {:history (commit-rows @snapshot commits)
     :next (when (seq pending) {:frontier pending :seen visited})}))

(defn revision-db
  "The stage at a logical commit, including unmodified entries. Never use
   the branch's current index to interpret an earlier revision."
  [snapshot revision]
  (let [cid (:geschichte.commit/snapshot (repo/commit-by-id snapshot (parse-uuid revision)))]
    (check cid :unavailable)
    (let [db (d/commit-as-db snapshot cid)]
      (check db :unavailable)
      db)))

(defn revision-entry [db path]
  (let [entry (d/entity db [:geschichte.stage/path path])]
    (when (= :present (:geschichte.stage/state entry))
      {:content (:geschichte.content/id (:geschichte.stage/content entry))
       :size (:geschichte.stage/size entry)
       :mode (:geschichte.stage/mode entry)})))

(defn changed-paths
  "Compare a workspace to its own ancestor. Persistent index differences
   supply candidates only. Compare logical entries to exclude staged
   rewrites, including a change later reverted in the same workspace. The
   ancestor may have seen more transactions, if it moved without changing files."
  [before basis after revision]
  (cond
    (= basis revision) []
    (= "empty" basis) (vec (keys (hidden/tree-at after (parse-uuid revision))))
    :else
    (let [a (revision-db before basis)
          b (revision-db after revision)
          ;; `diff` wants the one with fewer transactions first.
          {:keys [added removed]} (if (> (:max-tx a) (:max-tx b))
                                    (set/rename-keys (delta/diff b a) {:added :removed :removed :added})
                                    (delta/diff a b))
          paths (fn [db datoms]
                  (into #{} (comp (filter #(= "geschichte.stage" (namespace (:a %))))
                                  (map :e) (distinct)
                                  (keep #(:geschichte.stage/path (d/entity db %))))
                        datoms))]
      (into [] (filter #(not= (revision-entry a %) (revision-entry b %)))
            (into (sorted-set) (concat (paths a removed) (paths b added)))))))

(defn- utf8? [^String s]
  (and (string? s) (.canEncode (.newEncoder StandardCharsets/UTF_8) s)))

(def max-text-bytes
  "What is shown, edited, compared and searched as text."
  (* 256 1024))

(def max-bytes "Of any file. Larger text is kept like other bytes." contract/max-bytes)

(defn binary?
  "Whether files called so never hold text. Others may still have contents
   that are not: see `decode`."
  [path]
  (or (office/office? path)
      (boolean (re-find #"(?i)\.(pdf|png|jpe?g|gif|webp|avif|ico|zip|gz|tgz|bz2|xz|zst|7z|tar|jar|doc|xls|ppt|mp3|mp4|m4a|ogg|wav|webm|mov|woff2?|ttf|otf|class|so|dylib|dll|exe|wasm|sqlite|db)$" path))))

(defn decode
  "The text that a file's bytes are, or nil: they are no UTF-8, have a NUL
   like most binary formats, or are too long to handle as text."
  [^bytes raw]
  (when (and raw (<= (alength raw) (long max-text-bytes)))
    (try (let [text (str (.decode (.newDecoder StandardCharsets/UTF_8) (java.nio.ByteBuffer/wrap raw)))]
           (when (neg? (.indexOf text 0)) text))
         (catch java.nio.charset.CharacterCodingException _ nil))))

(defn check-path! [path]
  ;; Require exact paths. Geschichte normalizes several aliases on input.
  (check (and (utf8? path) (<= (count path) 512)
              (not (re-find #"[\\:\p{Cntrl}]" path))
              (every? #(and (not (str/blank? %)) (not (#{"." ".." ".git"} (str/lower-case %))))
                      (str/split path #"/" -1)))
         :invalid))

(defn binary-path! [path]
  (check-path! path)
  (check (not (re-find #"^(Entities|Collections|Schema|Types)/" path)) :invalid))

(defn binary-bytes [path value]
  (check (bytes? value) :invalid)
  (check (<= (alength ^bytes value) max-bytes) :limit)
  (if (office/office? path) (office/validate! path value) value))

(defn write-bytes
  "The same path, encoding and size limits for a template and a user edit."
  [path text]
  (check-path! path)
  (check (and (not (binary? path)) (utf8? text)) :invalid)
  (let [bytes (.getBytes ^String text StandardCharsets/UTF_8)]
    (check (<= (alength bytes) (long max-text-bytes)) :limit)
    bytes))

(defn source
  "The text of a file, or nil if there is none: no such file, or other bytes."
  [snapshot path revision]
  (when (and (not (binary? path)) (not= revision "empty") (repo/commit-by-id snapshot (parse-uuid revision)))
    (decode (hidden/read-at snapshot (parse-uuid revision) path))))

(defn- install-search! [conn]
  ;; Existing published trees are indexed once under the exclusive store
  ;; lease. A restart may repeat an unfinished batch without duplicating it.
  (finder/install! conn)
  (when-not (d/entity @conn [:db/ident :finder/ready])
    (let [snap (atom @conn)
          {:keys [revision files]} (tree snap)]
      (doseq [batch (partition-all 32 files)]
        (d/transact conn (finder/changes @conn
                           (for [{:keys [path]} batch]
                             [path (source snap path revision)]))))
      (d/transact conn [{:db/ident :finder/ready}]))))

(defn- projection [snapshot revision]
  (if (= revision (head snapshot))
    @snapshot
    (hidden/graph @snapshot revision)))

(defn navigation
  "Where the links and pictures of a note lead."
  [snapshot revision path]
  (let [db (projection snapshot revision)
        entries (delay (hidden/tree-at snapshot (parse-uuid revision)))
        ;; The graph knows pages only.
        file #(when (and (not (kg/markdown? %)) (contains? @entries %)) %)]
    (check db :unavailable)
    {:destinations (kg/destinations db path file) :fragments (kg/fragments db path)}))

(defn links [snapshot revision path]
  (let [db (projection snapshot revision)]
    (check db :unavailable)
    (kg/links db path)))

(defn backlinks [conn revision path]
  (if-let [db (projection (atom @conn) revision)] (kg/backlinks db path) []))

(defn location [snapshot revision id]
  (let [db (projection snapshot (revision! snapshot revision))
        path (when db (:kg/file (kg/resolve-id db (parse-uuid id))))]
    (check path :missing)
    path))

(defn publication
  "Resolve a Memory selector to a published Geschichte revision. A Datahike
   commit can also represent staging work, so follow its published HEAD.
   For wall time select a whole publication by its Datahike transaction."
  [snapshot {:keys [revision db-commit as-of]}]
  (check (<= (count (filter some? [revision db-commit as-of])) 1) :invalid)
  (let [db @snapshot
        r (cond
            db-commit
            (do (check (uuid-text? db-commit) :invalid)
                (let [at (d/commit-as-db db (parse-uuid db-commit))]
                  (check at :missing)
                  (head (atom at))))
            (some? as-of)
            (do (check (and (integer? as-of) (<= 0 as-of Long/MAX_VALUE)) :invalid)
                (some->> (d/datoms db :aevt :kg/cut)
                         (filter #(<= (inst-ms (:db/txInstant (d/entity db (:tx %)))) as-of))
                         (reduce (fn [latest cut]
                                   (if (or (nil? latest) (> (:tx cut) (:tx latest))) cut latest)) nil)
                         :v))
            :else (revision! snapshot revision))
        cut (when r (first (d/datoms db :avet :kg/cut r)))]
    (check cut :missing)
    {:revision r :published-at (inst-ms (:db/txInstant (d/entity db (:tx cut))))
     :publication-tx (:tx cut)}))

(defn search
  "The desktop and agent see the same Scriptum generation for this snapshot.
   An older revision must never fall through to a search of today's content."
  [conn terms revision]
  (let [snapshot (atom @conn)
        current (head snapshot)]
    (check (seq terms) :invalid)
    (check (or (nil? revision) (= current revision)) :stale)
    (assoc (finder/find-files @snapshot terms) :revision current)))

(defn knowledge [conn {:keys [path identity alias query revision db-commit as-of] :as cmd}]
  (check (= 1 (count (filter some? [path identity alias query]))) :invalid)
  (if (some? query)
    (do (check (and (string? query) (<= 1 (count query) 128)
                    (nil? db-commit) (nil? as-of)) :invalid)
        (search conn (finder/words query) revision))
    (do
      (check (and (or (nil? alias) (and (string? alias) (not (str/blank? alias)) (<= (count alias) 256)))
                  (or (nil? identity) (uuid-text? identity))) :invalid)
      (when path (check-path! path))
      (let [snapshot (atom @conn)
            {:keys [revision] :as publication} (publication snapshot cmd)
            db (hidden/graph @snapshot revision)]
        (check db :unavailable)
        (merge (if alias (kg/candidates db alias) (kg/inspect db path identity)) publication {:head (head snapshot)})))))

(defn preview
  "Derive editor ranges for supplied text only. No store access or evaluation."
  [path text]
  (let [parsed (when (kg/markdown? path) (outline/parse text))
        units (notebook/units path text parsed)]
    (cond-> {}
      parsed (assoc :sections (outline/sections parsed) :body-from (:body-from parsed))
      (seq units) (assoc :units (vec (take 24 units))))))

(defn- file-bytes [snapshot path revision]
  (let [raw (when-not (= revision "empty") (hidden/read-at snapshot (parse-uuid revision) path))]
    (check raw :missing)
    raw))

(defn download [snapshot {:keys [path revision]}]
  (check-path! path)
  (let [r (revision! snapshot revision)
        raw (file-bytes snapshot path r)]
    {:path path :revision r :base64 (.encodeToString (java.util.Base64/getEncoder) raw)}))

(defn grid [snapshot {:keys [path revision]}]
  (check-path! path)
  (check (= :xlsx (office/format-of path)) :invalid)
  (let [r (revision! snapshot revision)]
    {:path path :revision r :grid (grid/describe (file-bytes snapshot path r))}))

(defn- binary-document
  "A file that is not shown as text."
  [snapshot path revision]
  (let [raw (file-bytes snapshot path revision)]
    (cond-> {:path path :revision revision :binary true :size (alength ^bytes raw)}
      (office/office? path) (assoc :office (office/preview path raw)))))

(defn compact-document
  "One published file, without directory, backlinks, history or form expansion."
  [snapshot {:keys [path revision]}]
  (check-path! path)
  (let [r (revision! snapshot revision)
        text (source snapshot path r)]
    (if (nil? text)
      (binary-document snapshot path r)
      (do
        (cond-> {:path path :revision r :text text}
          (kg/markdown? path)
          (merge (let [parsed (outline/parse text)]
                   {:sections (outline/sections parsed) :body-from (:body-from parsed)
                    :fragments (when-let [db (projection snapshot r)] (kg/fragments db path))})))))))

(defn document [conn {:keys [path revision]}]
  (check-path! path)
  (let [snapshot (atom @conn)
        r (revision! snapshot revision)
        text (source snapshot path r)]
    (if (nil? text)
      (binary-document snapshot path r)
      (do
        (if-let [form (when (kg/markdown? path) (forms/project path text r (partial source snapshot)))]
          {:path path :revision r :text text :form form :links (if (:body form) (links snapshot r path) [])}
          (merge {:path path :revision r :text text :links (if (kg/markdown? path) (links snapshot r path) [])}
                 (preview path text)))))))

(defn- enrich [snapshot doc cmd]
  (let [{:keys [revision path form text]} doc
        entries (hidden/tree-at snapshot (parse-uuid revision))
        type? (forms/schema-path? path)
        definition (:as-type cmd)
        _ (when definition
            (check (and (not (:binary doc)) (nil? form) (forms/schema-path? definition) (contains? entries definition)) :invalid))
        shape (if definition
                (assoc (:form (document snapshot {:revision revision :path definition}))
                       :body text :record path :assigning? true)
                form)
        _ (when (and (or (:property cmd) (:equals cmd)) (not type?)) (check false :invalid))]
    (cond-> (assoc doc :incoming (properties/incoming @snapshot entries path))
      (kg/markdown? path)
      (merge (navigation snapshot revision path))
      (and (nil? form) (kg/markdown? path)) (assoc :types (vec (take 100 (filter forms/schema-path? (keys entries)))))
      shape (assoc :form shape)
      type? (assoc :table (properties/table @snapshot entries shape cmd))
      (some #(= "ref" (:type %)) (:fields shape))
      (assoc :candidates (vec (take 100 (remove forms/schema-path? (keys entries))))))))

(defn link-targets [links]
  (into #{} (mapcat (fn [link]
                      (let [p (first (str/split link #"#" 2))]
                        [p (str p ".md")]))) links))

(defn browse
  "Project a listing, a document or a Memory overview from one snapshot.
   A focused read returns metadata only for the document's wiki targets."
  [conn {:keys [revision path folder search focused if-head] :as cmd}]
  (let [snapshot (atom @conn)
        current (head snapshot)]
    (check (not (and path (or folder search))) :invalid)
    (check (or path (not (or focused (:as-type cmd) (:property cmd) (:equals cmd)))) :invalid)
    (check (or (nil? (:after-path cmd)) folder search (forms/schema-path? path)) :invalid)
    (if (= (state snapshot) if-head)
      {:unchanged? true}
      (let [tree (tree snapshot revision)
            result (cond
                     (or folder search) (listing tree cmd)
                     path (let [doc (enrich snapshot (document snapshot cmd) cmd)
                                targets (into (link-targets (:links doc)) (keep :path (vals (:destinations doc))))]
                            (cond-> (assoc (merge (history snapshot) tree)
                                           :document doc :backlinks (backlinks snapshot (:revision tree) path))
                              focused (assoc :completions (mapv :path (take 100 (:files tree))))
                              focused (update :files #(filterv (comp targets :path) %))))
                     :else (merge (history snapshot) tree))]
        (assoc result :head current :state (state snapshot))))))

(defn receipt [conn actor command]
  (boolean (and actor (uuid-text? command)
                (= actor (:file-save/actor (d/entity @conn [:file-save/id (parse-uuid command)]))))))

(defn- publish [db plan row additions]
  (into (conj (repo/prepared-commit-tx db plan) row) additions))

(defn- prepare! [conn author message writes]
  ;; This store owns the working tree and index. Whatever an interrupted
  ;; preparation has left in them is undone, also on an unborn branch.
  (try (repo/prepare-files conn writes {:author author :message message :discard-changes? true})
       (catch clojure.lang.ExceptionInfo e
         (check (not= :geschichte.tree/path-conflict (:type (ex-data e))) :conflict)
         (throw e))))

(defn- publish-batch!
  "Under the caller’s policy fence, plan from one admitted cut. Prepare all
   paths together. Never recompute a successful command against a later head."
  [conn actor {:keys [command basis path] :as cmd} cut plan! onto & [message]]
  (check (and (string? actor) (not (str/blank? actor)) (uuid-text? command)
              (or (= "empty" basis) (uuid-text? basis))) :invalid)
  (let [basis (or onto basis)
        id (parse-uuid command)
        digest (hasch/uuid (if (or cut (:correction cmd) (:edits cmd) (#{:edit-block :arrange-files :run-action} (:op cmd)))
                             [actor cmd]
                             [actor (:room cmd) (:memory cmd) (:generation cmd) basis path
                              (if (:base64 cmd) [:upload (:base64 cmd) (:create-only cmd)] (:text cmd))]))]
    (locking conn
      (let [revision
            (if-let [prior (d/entity @conn [:file-save/id id])]
              (do (check (= digest (:file-save/digest prior)) :conflict)
                  (:file-save/revision prior))
              (do (check (= basis (head conn)) :stale)
                  (when (:create-only cmd)
                    (check (or (= basis "empty") (nil? (get (repo/tree-at conn (parse-uuid basis)) path))) :conflict))
                  (let [snapshot (atom @conn)
                        [sources additions] (plan! snapshot)
                        writes (into {}
                                     (for [[p value] sources]
                                       [p (cond
                                            (and (nil? value) (or cut (= :arrange-files (:op cmd))))
                                            (do (check-path! p) nil)
                                            (and (= :edit-block (:op cmd)) (= "rename" (:kind cmd)) (= p path))
                                            (do (check-path! p) (check (nil? value) :invalid) nil)
                                            (or (binary? p) (bytes? value))
                                            (do (binary-path! p) (binary-bytes p value))
                                            :else (write-bytes p value))]))
                        message (if cut (str "Adopt Memory revision " (:revision cut))
                                    (or message (str "Save " path)))
                        readers (meaning/index! conn)
                        ;; Somebody else can have made what this person answers for.
                        plan (prepare! conn (or (::author (meta cmd)) (author conn actor)) message writes)
                        target (or (get-in plan [:commit :geschichte.commit/id]) (:head plan))
                        row (cond-> {:file-save/id id :file-save/actor actor
                                     :file-save/digest digest :file-save/revision target}
                              (and cut (not= target (:head plan))) (assoc :file-save/published target)
                              cut (assoc :file-save/adoption (binding [*print-length* nil *print-level* nil]
                                                                  (pr-str cut))))
                        index (repo/index-tree conn)
                        semantic (when (:commit plan)
                                   (or (code/commit-tx @conn plan writes {:readers readers})
                                       (throw (ex-info "Memory index needs repair" {:reason :unavailable}))))
                        docs (into {} (for [[p text] sources
                                           :let [content (get-in index [p :content])]]
                                       (do (check (if text content (nil? content)) :unavailable) [p [text content]])))
                        ;; Links and search know the text of a file. One that no
                        ;; longer has any leaves them.
                        text #(when-not (bytes? %) %)
                        named (remove (comp binary? key))
                        rows (managed/changes @snapshot (update-vals (into {} sources) text) #(contains? index %))
                        facts (into (into (into (vec rows) (additions docs))
                                          (kg/changes @snapshot
                                                      (into {} (comp named (map (fn [[p [t content]]] [p [(text t) content]]))) docs)))
                                    (finder/changes @snapshot (update-vals (into {} named sources) text)))]
                    (check (= basis (or (some-> (:head plan) str) "empty")) :stale)
                    (d/transact conn [[:db.fn/call publish plan row
                                       (cond-> (into facts semantic)
                                         cut (conj [:db.fn/call kg/verify-projection-tx
                                                    (vec (keys (:changes cut))) (:graph cut)])
                                         (not= target (:head plan)) (conj {:kg/cut (str target)}))]])
                    ;; The commit may have changed how files are called.
                    (meaning/index! conn)
                    target)))]
        {:receipt (cond-> {:command command :revision (str revision)}
                    cut (assoc :adoption cut)
                    path (assoc :path path))}))))

(defn publish-files! [conn actor {:keys [path] :as cmd} plan!]
  (publish-batch! conn actor cmd nil
                  (fn [snapshot]
                    (let [[sources additions] (plan! snapshot)]
                      [sources (fn [docs] (additions (second (docs path))))])) nil))

(defn publish-changes!
  "Publish content by path. The caller names the change for the history."
  [conn actor cmd message plan! & [onto]]
  (publish-batch! conn actor cmd nil plan! onto message))

(defn- adoption-command [command cut]
  {:command command :basis (:basis cut) :adoption cut})

(defn adopted? [conn reviewer command cut]
  (and (receipt conn reviewer command)
       (= (hasch/uuid [reviewer (adoption-command command cut)])
          (:file-save/digest (d/entity @conn [:file-save/id (parse-uuid command)])))))

(defn review-decision
  "Approval and rejection compete for the same unique Memory receipt.
   A rejection records the reviewer and cut without changing the Git head."
  [conn actor id cut]
  (when-let [prior (d/entity @conn [:file-save/id (parse-uuid id)])]
    (cond
      (adopted? conn actor id cut) :approved
      (= (hasch/uuid [actor :rejected id cut]) (:file-save/digest prior)) :rejected
      :else (throw (ex-info "Conflicting review receipt" {:reason :conflict})))))

(defn publish-adoption!
  "Host only. The reviewed cut identifies the whole change, including deletions.
   Recovery with the same command never needs to reopen the child."
  ([conn actor command cut plan!] (publish-adoption! conn actor command cut plan! nil))
  ([conn actor command cut plan! onto]
   ;; The decision retains its original identity. An explicit rebase must
   ;; additionally match the reviewed destination and revalidate each path.
   (publish-batch! conn actor (adoption-command command cut) cut plan! onto)))

(defn commit-source!
  ([conn actor cmd] (commit-source! conn actor cmd (constantly (constantly []))))
  ([conn actor {:keys [path text] :as cmd} admit]
   (check (utf8? text) :invalid)
   (publish-files! conn actor cmd (fn [snapshot] [{path text} (admit snapshot)]))))

(defn- decode-upload [encoded]
  (check (string? encoded) :invalid)
  (check (<= (count encoded) contract/max-base64) :limit)
  (try (.decode (java.util.Base64/getDecoder) ^String encoded)
       (catch IllegalArgumentException _ (check false :invalid))))

(defn save! [conn actor {:keys [path basis] :as cmd}]
  (check-path! path)
  (check (not (re-find #"^(Entities|Collections|Schema)/" path)) :invalid)
  (if-let [edits (:edits cmd)]
    (do (check (and (= :xlsx (office/format-of path))
                    (not-any? #(contains? cmd %) [:text :base64 :inline :correction])) :invalid)
        (publish-files! conn actor cmd
          (fn [snapshot] [{path (grid/edit (if (:create-only cmd) (grid/create ["Sheet1"]) (file-bytes snapshot path basis)) edits)} (constantly [])])))
  (if-let [correction (:correction cmd)]
    (do (check (and (#{:docx :odt :odp :pptx} (office/format-of path))
                    (not-any? #(contains? cmd %) [:text :base64 :inline :create-only])) :invalid)
        (publish-files! conn actor cmd
          (fn [snapshot]
            (let [raw (file-bytes snapshot path basis)
                  edited (package/correct raw correction (:replacement correction))]
              [{path edited} (constantly [])]))))
    (let [upload? (contains? cmd :base64)
        _ (check (and (not= upload? (contains? cmd :text))
                      (or upload? (not (:create-only cmd)))
                      (not (and upload? (:inline cmd)))) :invalid)
        raw (when upload? (decode-upload (:base64 cmd)))]
    (if (or (binary? path) (and raw (nil? (decode raw))))
      (do (check upload? :invalid)
          (publish-files! conn actor cmd (fn [_] [{path raw} (constantly [])])))
      (let [text (if raw (decode raw) (:text cmd))]
        (commit-source!
         conn actor (assoc cmd :text text)
         (fn [snapshot]
           (when (:inline cmd)
             (check (kg/markdown? path) :invalid)
             (outline/check-inline! (source snapshot path basis) text))
           (let [form (when (kg/markdown? path)
                        (forms/admit! path text basis (fn [p r] (check-path! p) (source snapshot p r))))]
             (fn [content] (properties/facts content form)))))))))))
