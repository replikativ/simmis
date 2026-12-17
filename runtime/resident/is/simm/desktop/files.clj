(ns is.simm.desktop.files
  "One dedicated Geschichte main branch per Memory. The host admits a path
   and holds its policy fence until publication. This store owns its entire
   working tree and index. Readers see only published commits."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as d]
            [geschichte.repo :as repo]
            [hasch.core :as hasch]
            [is.simm.desktop.forms :as forms]
            [is.simm.desktop.notebook :as notebook]
            [is.simm.desktop.properties :as properties])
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

(def ^:private link-schema
  [{:db/ident :wiki/content :db/valueType :db.type/string :db/cardinality :db.cardinality/one
    :db/unique :db.unique/identity}
   {:db/ident :wiki/target :db/valueType :db.type/string :db/cardinality :db.cardinality/many
    :db/index true}])

(defn install! [conn]
  (repo/init! conn {:name "Memory"})
  (check (= repo/default-branch (repo/current-ref conn)) :unavailable)
  (when-not (d/entity @conn [:db/ident :file-save/id])
    (d/transact conn schema))
  (when-not (d/entity @conn [:db/ident :wiki/content])
    (d/transact conn link-schema))
  (when-not (d/entity @conn [:db/ident :property/id])
    (d/transact conn properties/schema)))

(defn- open! [root id]
  (check (or (#{"team" "studio"} id) (uuid-text? id)) :invalid)
  (let [folder (io/file (.getCanonicalFile (io/file root)) (str "memory-" id))
        _ (check (= folder (.getCanonicalFile folder)) :invalid)
        path (.getPath folder)
        config {:schema-flexibility :write :keep-history? true
                :store {:backend :file :path path :id (hasch/uuid [::store path])}}]
    (when-not (d/database-exists? config) (d/create-database config))
    (let [conn (d/connect config)]
      (try (install! conn) conn
           (catch Throwable e (d/release conn) (throw e))))))

(defn with-stores
  "Inside the host's exclusive profile lease, serve receives a lazy lookup
   function. Finish all uses of the returned connections before leaving serve."
  [root serve]
  (let [stores (atom {})
        lookup (fn [id]
                 (locking stores
                   (check @stores :unavailable)
                   (or (get @stores id)
                       (let [conn (open! root id)]
                         (swap! stores assoc id conn)
                         conn))))]
    (try (serve lookup)
         (finally
           (let [all (locking stores (vals (first (reset-vals! stores nil))))
                 failures (doall (keep #(try (d/release %) nil (catch Throwable e e)) all))]
             (when (seq failures) (throw (first failures))))))))

(defn with-store [root id f]
  (with-stores root #(f (% id))))

(defn head [conn]
  (or (some-> (repo/head-commit conn) :geschichte.commit/id str) "empty"))

(defn- revision! [conn revision]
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
         entries (when-not (= r "empty") (repo/tree-at snapshot (parse-uuid r)))]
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

(defn history [conn]
  (let [snapshot (atom @conn)]
    {:revision (head snapshot)
     :history (mapv (fn [commit]
                      {:revision (str (:geschichte.commit/id commit))
                       :message (:geschichte.commit/message commit)
                       :author (:geschichte.commit/author commit)
                       :time (.getTime ^java.util.Date (:geschichte.commit/time commit))})
                    (repo/log snapshot {:limit 100}))}))

(defn- utf8? [^String s]
  (and (string? s) (.canEncode (.newEncoder StandardCharsets/UTF_8) s)))

(defn- path! [path]
  ;; Require exact paths. Geschichte normalizes several aliases on input.
  (check (and (utf8? path) (<= (count path) 512)
              (re-find #"(?i)\.(md|markdown|clj|cljc|cljs|edn|bb|js|ts|json|py|txt|sup)$" path)
              (not (re-find #"[\\:\p{Cntrl}]" path))
              (every? #(and (not (str/blank? %)) (not (#{"." ".." ".git"} (str/lower-case %))))
                      (str/split path #"/" -1)))
         :invalid))

(defn- source [snapshot path revision]
  (when (and (not= revision "empty") (repo/commit-by-id snapshot (parse-uuid revision)))
    (when-let [raw (repo/read-at snapshot (parse-uuid revision) path)]
      (String. ^bytes raw StandardCharsets/UTF_8))))

(defn links [text]
  (->> (re-seq #"\[\[([^\[\]|\r\n]+)(?:\|[^\[\]\r\n]*)?\]\]" text)
       (map (comp str/trim second)) (remove str/blank?) distinct vec))

(defn link-row [content text]
  ;; Content identifiers are immutable. A historical read joins these hints
  ;; against the selected commit, never against the live working tree.
  (let [targets (into #{} (keep #(not-empty (first (str/split % #"#" 2)))) (links text))]
    (cond-> {:wiki/content (str content)}
      (seq targets) (assoc :wiki/target targets))))

(defn- markdown? [path] (boolean (re-find #"(?i)\.(md|markdown)$" path)))

(defn backlinks [conn revision path]
  (let [snapshot (atom @conn)
        entries (repo/tree-at snapshot (parse-uuid revision))
        short (str/replace path #"\.md$" "")
        names (cond-> [path] (and (not= short path) (not (contains? entries short))) (conj short))
        matches (set (d/q '[:find [?content ...] :in $ [?name ...]
                            :where [?e :wiki/target ?name] [?e :wiki/content ?content]]
                          @snapshot names))]
    (into [] (comp (filter #(contains? matches (str (:content (val %))))) (map key) (filter markdown?) (take 100)) entries)))

(defn document [conn {:keys [path revision]}]
  (path! path)
  (let [snapshot (atom @conn)
        r (revision! snapshot revision)
        text (source snapshot path r)]
    (check text :missing)
    (if-let [form (when (markdown? path) (forms/project path text r (partial source snapshot)))]
      {:path path :revision r :text text :form form :links (if-let [body (:body form)] (links body) [])}
      (let [units (notebook/units path text)]
        (cond-> {:path path :revision r :text text :links (if (markdown? path) (links text) [])}
          (seq units) (assoc :units (vec (take 24 units))))))))

(defn- enrich [snapshot doc cmd]
  (let [{:keys [revision path form text]} doc
        entries (repo/tree-at snapshot (parse-uuid revision))
        type? (forms/schema-path? path)
        definition (:as-type cmd)
        _ (when definition
            (check (and (nil? form) (forms/schema-path? definition) (contains? entries definition)) :invalid))
        shape (if definition
                (assoc (:form (document snapshot {:revision revision :path definition}))
                       :body text :record path :assigning? true)
                form)
        _ (when (and (or (:property cmd) (:equals cmd)) (not type?)) (check false :invalid))]
    (cond-> (assoc doc :incoming (properties/incoming @snapshot entries path))
      (and (nil? form) (markdown? path)) (assoc :types (vec (take 100 (filter forms/schema-path? (keys entries)))))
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
    (if (= current if-head)
      {:unchanged? true}
      (let [tree (tree snapshot revision)
            result (cond
                     (or folder search) (listing tree cmd)
                     path (let [doc (enrich snapshot (document snapshot cmd) cmd)
                                targets (link-targets (:links doc))]
                            (cond-> (assoc (merge (history snapshot) tree)
                                           :document doc :backlinks (backlinks snapshot (:revision tree) path))
                              focused (assoc :completions (mapv :path (take 100 (:files tree))))
                              focused (update :files #(filterv (comp targets :path) %))))
                     :else (merge (history snapshot) tree))]
        (assoc result :head current)))))

(defn receipt [conn actor command]
  (boolean (and actor (uuid-text? command)
                (= actor (:file-save/actor (d/entity @conn [:file-save/id (parse-uuid command)]))))))

(defn- publish [db plan row additions]
  (into (conj (repo/prepared-commit-tx db plan) row) additions))

(defn- prepare! [conn actor path bytes]
  ;; An interrupted preparation can leave private stages or untracked content.
  ;; Restore exactly the unpublished paths, including on an unborn branch.
  (let [{:keys [staged unstaged untracked]} (repo/status conn)
        dirty (distinct (concat staged unstaged untracked))]
    (when (seq dirty)
      (repo/restore-paths! conn dirty {:source :head :staged? true :worktree? true})))
  (doseq [p (keys (repo/index-tree conn))]
    (check (not (or (str/starts-with? path (str p "/")) (str/starts-with? p (str path "/"))))
           :conflict))
  (repo/write! conn path bytes)
  (repo/stage! conn [path])
  (repo/prepare-commit conn {:author actor :message (str "Save " path)}))

(defn commit-source!
  "Trusted host helper. The caller admits the exact path and supplies an
   admission function from snapshot to (content-id -> additional tx-data).
   Serialize preparation per Memory. Publish its receipt and Geschichte ref
   in one transaction. Replays refer to the original revision, even after
   further commits. Including the admitted attachment binds a retry to it."
  [conn actor {:keys [command basis path text room memory generation]} admit]
  (check (and (string? actor) (not (str/blank? actor)) (uuid-text? command)
              (or (= "empty" basis) (uuid-text? basis)) (utf8? text)) :invalid)
  (let [id (parse-uuid command)
        bytes (.getBytes ^String text StandardCharsets/UTF_8)
        _ (check (<= (alength bytes) 32768) :limit)
        digest (hasch/uuid [actor room memory generation basis path text])]
    (locking conn
      (let [revision
            (if-let [prior (d/entity @conn [:file-save/id id])]
              (do (check (= digest (:file-save/digest prior)) :conflict)
                  (:file-save/revision prior))
              (do (check (= basis (head conn)) :stale)
                  (let [snapshot (atom @conn)
                        additions (admit snapshot)
                        plan (prepare! conn actor path bytes)
                        target (or (get-in plan [:commit :geschichte.commit/id]) (:head plan))
                        row {:file-save/id id :file-save/actor actor
                             :file-save/digest digest :file-save/revision target}]
                    (check (= basis (or (some-> (:head plan) str) "empty")) :stale)
                    (let [content (get-in (repo/index-tree conn) [path :content])]
                      (check content :unavailable)
                      (d/transact conn [[:db.fn/call publish plan row (additions content)]]))
                    target)))]
        {:receipt {:command command :path path :revision (str revision)}}))))

(defn save! [conn actor {:keys [path text basis] :as cmd}]
  (path! path)
  (check (not (re-find #"^(Entities|Collections|Schema)/" path)) :invalid)
  (commit-source!
   conn actor cmd
   (fn [snapshot]
     (let [form (when (markdown? path)
                  (forms/admit! path text basis (fn [p r] (path! p) (source snapshot p r))))]
       (fn [content]
         (into [(link-row content (cond form (or (:body form) "") (markdown? path) text :else ""))]
               (properties/facts content form)))))))
