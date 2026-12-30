(ns is.simm.desktop.files
  "One dedicated Geschichte main branch per Memory. The host admits a path
   and orders publication with policy changes. Each workspace owns its entire
   working tree and index. Readers see only published commits."
  (:require [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [datahike.api :as d]
            [datahike.experimental.diff :as delta]
            [geschichte.repo :as repo]
            [geschichte.git.checkout :as checkout]
            [geschichte.code :as code]
            [is.simm.desktop.books :as books]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.grid :as grid]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.office :as office]
            [is.simm.desktop.package :as package]
            [hasch.core :as hasch]
            [is.simm.desktop.search-index :as finder]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.large :as large]
            [is.simm.desktop.legacy :as legacy]
            [is.simm.desktop.meaning :as meaning]
            [is.simm.desktop.notebook :as notebook]
            [is.simm.desktop.outline :as outline]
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
   {:db/ident :file-save/revision :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one}
   ;; The commit that accepting a proposal made, from which its review is found.
   {:db/ident :file-save/published :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one :db/unique :db.unique/value}])


(defn publishing-review [conn revision]
  (some-> (d/entity @conn [:file-save/published (parse-uuid revision)]) :file-save/id str))

(declare install-search!)

(defn install! [conn]
  (repo/init! conn {:name "Memory"})
  (check (= repo/default-branch (repo/current-ref conn)) :unavailable)
  (when-not (d/entity @conn [:db/ident :file-save/id])
    (d/transact conn schema))
  (when-not (d/entity @conn [:db/ident :kg/name])
    (check (nil? (repo/head-commit conn)) :unavailable)
    (d/transact conn kg/schema))
  (hidden/install! conn)
  (install-search! conn)
  (code/install! conn)
  ;; Publishing needs an index that is at the head and made by these versions of
  ;; the readers.
  (meaning/index! conn))

(defn- memory-store-id [id] (hasch/uuid [::store (str id)]))

(defn- open! [root id]
  (check (uuid-text? id) :invalid)
  (let [folder (io/file (.getCanonicalFile (io/file root)) (str "memory-" id))
        _ (check (= folder (.getCanonicalFile folder)) :invalid)
        path (.getPath folder)
        config {:schema-flexibility :write :keep-history? true
                :store {:backend :file :path path :id (memory-store-id id)}}]
    (when-not (d/database-exists? config) (d/create-database config))
    (let [conn (d/connect config)]
      (try (install! conn) (books/guard! conn) (hidden/open! conn) conn
           (catch Throwable e (d/release conn) (throw e))))))

(def ^:private names
  "How the open stores name people: a function of a person's id, by store."
  (atom {}))

(defn- store-id [conn] (get-in (:config @conn) [:store :id]))

(defn connection-for?
  "A borrowed file store must belong to the authorized Memory."
  [conn id]
  (and conn (= (memory-store-id id) (store-id conn))))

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
     (try (serve lookup)
          (finally
            (let [all (locking stores (vals (first (reset-vals! stores nil))))
                  _ (swap! names #(apply dissoc % (map store-id all)))
                  failures (doall (keep #(try (hidden/close! %) (large/close! %) (books/unguard! %) (d/release %) nil (catch Throwable e e)) all))]
              (when (seq failures) (throw (first failures)))))))))

(defn with-store [root id f]
  (with-stores root #(f (% id))))

(defn head [conn]
  (or (some-> (repo/head-commit conn) :geschichte.commit/id str) "empty"))

(defn state
  "What a reader compares to know whether there is anything new: the head, what is
   hidden and which large files are here."
  [conn]
  (str/join "/" (remove nil? [(head conn) (hidden/version conn) (large/version conn)])))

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
     {:revision r :files (mapv (fn [[path entry]] (with-meta {:path path :size (:size entry)} entry)) entries)})))

(defn- sized "With the sizes of large files instead of those of their pointers." [snapshot files]
  (mapv #(if-let [entry (meta %)] (assoc % :size (large/size snapshot entry)) %) files))

(defn listing
  "Project one directory or path search from a published tree. Reads no blobs but
   those that may stand for a large file."
  [snapshot {:keys [files revision]} {:keys [folder search after-path]}]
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
    {:revision revision
     :files (sized snapshot (take 100 entries))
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
   like most binary formats, are too long to handle as text, or stand for a large
   file."
  [^bytes raw]
  (when (and raw (<= (alength raw) (long max-text-bytes)))
    (try (let [text (str (.decode (.newDecoder StandardCharsets/UTF_8) (java.nio.ByteBuffer/wrap raw)))]
           (when (and (neg? (.indexOf text 0)) (not (large/pointer raw))) text))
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
  (check (not (managed/reserved? path)) :invalid))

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

(defn large-bytes
  "Resolve the pointer at the requested published revision, including the current
   visibility check. An object ID alone never grants a Run access."
  [conn {:keys [path revision offset length]}]
  (check-path! path)
  (let [snapshot (atom @conn)
        pointer (large/pointer (file-bytes snapshot path (revision! snapshot revision)))]
    (check pointer :missing)
    (large/read-bytes conn pointer offset length)))

(defn contents
  "What is sent of a file: its bytes, or what is known of a large one, which is
   fetched by itself."
  [conn raw]
  (if-let [pointer (large/pointer raw)]
    {:large (large/about conn pointer)}
    {:base64 (.encodeToString (java.util.Base64/getEncoder) ^bytes raw)}))

(defn download [snapshot {:keys [path revision]}]
  (check-path! path)
  (let [r (revision! snapshot revision)
        raw (file-bytes snapshot path r)]
    (merge {:path path :revision r} (contents snapshot raw))))

(defn grid [snapshot {:keys [path revision]}]
  (check-path! path)
  (check (= :xlsx (office/format-of path)) :invalid)
  (let [r (revision! snapshot revision)]
    {:path path :revision r :grid (grid/describe (file-bytes snapshot path r))}))

(defn- binary-document
  "A file that is not shown as text."
  [snapshot path revision]
  (let [raw (file-bytes snapshot path revision)]
    (if-let [pointer (large/pointer raw)]
      {:path path :revision revision :binary true :size (:size pointer) :large (large/about snapshot pointer)}
      (cond-> {:path path :revision revision :binary true :size (alength ^bytes raw)}
        (office/office? path) (assoc :office (office/preview path raw))
        (and (not (binary? path)) (<= (alength ^bytes raw) (long max-text-bytes))) (merge (some->> (legacy/text raw) (hash-map :legacy)))))))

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
      (merge {:path path :revision r :text text :links (if (kg/markdown? path) (links snapshot r path) [])}
             (preview path text)))))

(defn- enrich [snapshot {:keys [revision path] :as doc}]
  (cond-> doc (kg/markdown? path) (merge (navigation snapshot revision path))))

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
    (check (or path (not focused)) :invalid)
    (check (or (nil? (:after-path cmd)) folder search) :invalid)
    (if (= (state snapshot) if-head)
      {:unchanged? true}
      (let [tree (tree snapshot revision)
            result (cond
                     (or folder search) (listing snapshot tree cmd)
                     path (let [doc (enrich snapshot (document snapshot cmd))
                                targets (into (link-targets (:links doc)) (keep :path (vals (:destinations doc))))]
                            (cond-> (assoc (merge (history snapshot) tree)
                                           :document doc :backlinks (backlinks snapshot (:revision tree) path))
                              focused (assoc :completions (mapv :path (take 100 (:files tree))))
                              focused (update :files #(filterv (comp targets :path) %))))
                     :else (merge (history snapshot) tree))]
        (assoc (cond-> result (not (or folder search)) (update :files (partial sized snapshot)))
               :head current :state (state snapshot))))))

(defn receipt [conn actor command]
  (boolean (and actor (uuid-text? command)
                (= actor (:file-save/actor (d/entity @conn [:file-save/id (parse-uuid command)]))))))

(defn saved-path
  "Where the command `id`, which wrote one file, put it."
  [conn id]
  (let [snapshot @conn revision (:file-save/revision (d/entity snapshot [:file-save/id (parse-uuid id)]))
        tree #(if % (repo/tree-at conn %) {})
        before (tree (:geschichte.commit/id (first (:geschichte.commit/parents (repo/commit-by-id conn revision)))))]
    (some #(when-not (or (= large/attributes-path %) (contains? before %)) %) (keys (tree revision)))))

(defn saved-revision "What the command `id` made, whoever gave it, or nil."
  [conn id] (some-> (:file-save/revision (d/entity @conn [:file-save/id (parse-uuid id)])) str))

(defn replaced?
  "Whether what is at `path` now came there after the file that the command `id` had put there was gone."
  [conn id path]
  (let [snapshot (atom @conn) saved (:file-save/revision (d/entity @snapshot [:file-save/id (parse-uuid id)]))]
    (loop [at (some-> (head snapshot) parse-uuid) gone? false]
      (if (or (nil? at) (= saved at))
        (and (some? at) gone?)
        (let [{:geschichte.commit/keys [parents] recorded :geschichte.commit/snapshot} (repo/commit-by-id snapshot at)
              there? (if recorded (some? (revision-entry (revision-db snapshot (str at)) path)) (contains? (repo/tree-at snapshot at) path))]
          (recur (:geschichte.commit/id (first parents)) (or gone? (not there?))))))))

(defn large-path!
  "Refuse a path that no large file can have."
  [path]
  (binary-path! path)
  (check (not (managed/reserved? path)) :invalid)
  ;; The contents of these are read, for which they would be too large.
  (check (not (office/office? path)) :limit))

(defn- with-attributes
  "The files to write, with what tells Git clients which of them stand for large ones.
   `delete?` says that files may go."
  [snapshot revision sources delete?]
  (let [path large/attributes-path
        large? #(and (bytes? %) (some? (large/pointer %)))
        {pointers true ordinary false} (group-by (comp large? val) sources)
        now (if (contains? sources path) (get sources path)
                (when-not (= revision "empty") (repo/read-at snapshot (parse-uuid revision) path)))
        text (if (bytes? now) (decode now) now)]
    ;; Never write over one that cannot be read as text.
    (check (or (empty? pointers) text (nil? now)) :attributes)
    (if (or (seq pointers) text)
      (let [next-text (large/attributes text (map key pointers) (map key ordinary))]
        (cond-> sources (not= text next-text) (assoc path (if (and delete? (= "" next-text)) nil next-text))))
      sources)))

(defn- publish [db plan row facts]
  (into (conj (repo/prepared-commit-tx db plan) row) facts))

(defn- prepare! [conn author message writes]
  ;; This store owns the working tree and index. Whatever an interrupted
  ;; preparation has left in them is undone, also on an unborn branch.
  (try (repo/prepare-files conn writes {:author author :message message :discard-changes? true})
       (catch clojure.lang.ExceptionInfo e
         (check (not= :geschichte.tree/path-conflict (:type (ex-data e))) :conflict)
         (throw e))))

(defn publish-batch!
  "The one way to change a Memory in place. `plan!` gets the Memory as it is and
   returns `[files facts]`: content by path, nil where a file goes, and what else
   to record in the same transaction. A command that was published before returns
   its first receipt and plans nothing. `:onto` is a later revision than the basis
   of the command, for a plan that compares every file itself. The caller holds
   the policy fence for live changes or owns a private workspace and checks
   permission before publishing it."
  [conn actor {:keys [command basis path] :as cmd} plan! & {:keys [message onto]}]
  (check (and (string? actor) (not (str/blank? actor)) (uuid-text? command)
              (or (= "empty" basis) (uuid-text? basis))) :invalid)
  (let [basis (or onto basis)
        id (parse-uuid command)
        digest (hasch/uuid (if (or (:correction cmd) (:edits cmd) (#{:edit-block :arrange-files :run-action} (:op cmd)))
                             [actor cmd]
                             [actor (:room cmd) (:memory cmd) (:generation cmd)
                              ;; A new large file goes onto what others saved during its upload.
                              (when-not (and (::large (meta cmd)) (:create-only cmd)) basis) path
                              (cond (::large (meta cmd)) [:large (::large (meta cmd)) (:create-only cmd)]
                                    (:base64 cmd) [:upload (:base64 cmd) (:create-only cmd)]
                                    :else (:text cmd))]))]
    (locking conn
      (let [revision
            (if-let [prior (d/entity @conn [:file-save/id id])]
              (do (check (= digest (:file-save/digest prior)) :conflict)
                  (:file-save/revision prior))
              (do (check (= basis (head conn)) :stale)
                  (when (:create-only cmd)
                    (check (or (= basis "empty") (nil? (get (repo/tree-at conn (parse-uuid basis)) path))) :conflict))
                  (let [snapshot (atom @conn)
                        [sources recorded] (plan! snapshot)
                        sources (with-attributes snapshot basis sources (= :arrange-files (:op cmd)))
                        writes (into {}
                                     (for [[p value] sources]
                                       [p (cond
                                            (and (nil? value) (= :arrange-files (:op cmd)))
                                            (do (check-path! p) nil)
                                            (or (binary? p) (bytes? value))
                                            (do (binary-path! p) (binary-bytes p value))
                                            :else (write-bytes p value))]))
                        message (or message (str "Save " path))
                        readers (meaning/index! conn)
                        ;; Somebody else can have made what this person answers for.
                        plan (prepare! conn (or (::author (meta cmd)) (author conn actor)) message writes)
                        target (or (get-in plan [:commit :geschichte.commit/id]) (:head plan))
                        row {:file-save/id id :file-save/actor actor
                             :file-save/digest digest :file-save/revision target}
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
                        facts (into (into (into (vec rows) recorded)
                                          (kg/changes @snapshot
                                                      (into {} (comp named (map (fn [[p [t content]]] [p [(text t) content]]))) docs)))
                                    (finder/changes @snapshot (update-vals (into {} named sources) text)))]
                    (check (= basis (or (some-> (:head plan) str) "empty")) :stale)
                    (d/transact conn [[:db.fn/call publish plan row
                                       (cond-> (into facts semantic)
                                         (not= target (:head plan)) (conj {:kg/cut (str target)}))]])
                    ;; The commit may have changed how files are called.
                    (meaning/index! conn)
                    target)))]
        {:receipt (cond-> {:command command :revision (str revision)}
                    path (assoc :path path))}))))

(defn commit-source!
  "Save a file as text. `refuse!` may look at the Memory first, and throws."
  [conn actor {:keys [path text] :as cmd} & [refuse!]]
  (check (utf8? text) :invalid)
  ;; That would be read as the large file that it stands for.
  (check (not (large/pointer (.getBytes ^String text StandardCharsets/UTF_8))) :invalid)
  (publish-batch! conn actor cmd (fn [snapshot] (when refuse! (refuse! snapshot)) [{path text}])))

(defn- decode-upload [encoded]
  (check (string? encoded) :invalid)
  (check (<= (count encoded) contract/max-base64) :limit)
  (try (.decode (java.util.Base64/getDecoder) ^String encoded)
       (catch IllegalArgumentException _ (check false :invalid))))

(defn save!
  "Save one file as a command says, or with `::large` in its metadata one that
   `large/put!` has stored."
  [conn actor {:keys [path basis] :as cmd}]
  (check-path! path)
  (check (not (managed/reserved? path)) :invalid)
  (if-let [file (::large (meta cmd))]
    (do (check (not-any? #(contains? cmd %) [:text :base64 :inline :correction :edits]) :invalid)
        (large-path! path)
        (check (nil? (:state (large/about conn file))) :missing)
        (publish-batch! conn actor cmd (fn [_] [{path (large/pointer-bytes file)}])))
  (if-let [edits (:edits cmd)]
    (do (check (and (= :xlsx (office/format-of path))
                    (not-any? #(contains? cmd %) [:text :base64 :inline :correction])) :invalid)
        (publish-batch! conn actor cmd
          (fn [snapshot] [{path (grid/edit (if (:create-only cmd) (grid/create ["Sheet1"]) (file-bytes snapshot path basis)) edits)}])))
  (if-let [correction (:correction cmd)]
    (do (check (and (#{:docx :odt :odp :pptx} (office/format-of path))
                    (not-any? #(contains? cmd %) [:text :base64 :inline :create-only])) :invalid)
        (publish-batch! conn actor cmd
          (fn [snapshot]
            [{path (package/correct (file-bytes snapshot path basis) correction (:replacement correction))}])))
    (let [upload? (contains? cmd :base64)
        _ (check (and (not= upload? (contains? cmd :text))
                      (or upload? (not (:create-only cmd)))
                      (not (and upload? (:inline cmd)))) :invalid)
        raw (when upload? (decode-upload (:base64 cmd)))]
    (if (or (binary? path) (and raw (nil? (decode raw))))
      (do (check upload? :invalid)
          (publish-batch! conn actor cmd (fn [_] [{path raw}])))
      (let [text (if raw (decode raw) (:text cmd))]
        (commit-source!
         conn actor (assoc cmd :text text)
         (fn [snapshot]
           (when (:inline cmd)
             (check (kg/markdown? path) :invalid)
             (outline/check-inline! (source snapshot path basis) text)))))))))))

(defn save-isolated!
  "Prepare the whole save on a private descendant. Only the caller can
   authorize moving the live head. Never call back while holding live."
  [live snapshot actor {:keys [command] :as cmd} authorize!]
  (let [basis (d/commit-id snapshot)
        recorded? #(d/entity % [:file-save/id (parse-uuid command)])
        publish (fn [target reply]
                  (locking live
                    (if (recorded? @live)
                      ;; Reuse the original digest check even on a racing retry.
                      (save! live actor cmd)
                      (do (check (and target (= basis (d/commit-id @live))) :stale)
                          (d/compare-and-fast-forward! live basis target)
                          reply))))]
    (if (recorded? snapshot)
      (authorize! #(publish nil nil))
      (checkout/with-workspace! (atom snapshot)
        (fn [child]
          (let [reply (save! child actor cmd)
                target (d/commit-id @child)]
            (authorize! #(publish target reply))))))))
