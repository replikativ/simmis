(ns is.simm.desktop.hidden
  "Files that nobody may read any more, also not in earlier versions.

   What is hidden is a path together with a content, so a new file of the same
   name is not. The bytes stay in the store until an erasure. All branches of a
   Memory share one store, but a branch only knows what was hidden before it
   began. So every reader asks the Memory itself, by the id of the store.

   Whoever reads a revision goes through `tree-at`, `read-at`, `source-view` or
   `graph` here, never through Geschichte directly."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [geschichte.query :as query]
            [geschichte.repo :as repo]
            [geschichte.workspace :as ws]
            [hasch.core :as hasch]
            [is.simm.desktop.knowledge :as kg])
  (:refer-clojure :exclude [some?]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(def ^:private schema
  [{:db/ident :hidden/key :db/valueType :db.type/string :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :hidden/path :db/valueType :db.type/string :db/cardinality :db.cardinality/one :db/index true}
   {:db/ident :hidden/content :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one :db/index true}
   {:db/ident :hidden/by :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :hidden/at :db/valueType :db.type/instant :db/cardinality :db.cardinality/one}])

(defonce ^{:private true :doc "The connection to each open Memory, by store."} memories (atom {}))

(defn- store-id [db] (get-in (:config db) [:store :id]))

(defn install! [conn]
  (when-not (d/entity @conn [:db/ident :hidden/key]) (d/transact conn schema)))

(defn open! [conn] (swap! memories assoc (store-id @conn) conn))
(defn close! [conn] (swap! memories dissoc (store-id @conn)))

(defn- entry [db path]
  (let [e (d/entity db [:geschichte.stage/path path])]
    (when (= :present (:geschichte.stage/state e)) (:geschichte.content/id (:geschichte.stage/content e)))))

(defn pairs
  "Every hidden `[path content]` of the Memory that `db` belongs to. What the
   Memory has now is not hidden, however it came back."
  [db]
  (let [db (or (some-> (get @memories (store-id db)) deref) db)]
    (if (d/entity db [:db/ident :hidden/key])
      (into #{} (comp (map #(d/entity db (:e %))) (map (juxt :hidden/path :hidden/content))
                      (remove (fn [[path content]] (= content (entry db path)))))
            (d/datoms db :aevt :hidden/path))
      #{})))

(defn some? [conn] (boolean (seq (pairs @conn))))

(defn version
  "Changes with what is hidden, which makes no revision. Nil if nothing is."
  [conn]
  (let [hidden (pairs @conn)] (when (seq hidden) (str (hasch/uuid hidden)))))

(defn- without [hidden tree]
  (if (seq hidden) (into (empty tree) (remove (fn [[path {:keys [content]}]] (hidden [path content]))) tree) tree))

(defn source-view [conn source]
  (let [hidden (pairs @conn)] (update (repo/source-view conn source) :tree #(without hidden %))))

(defn tree-at [conn commit]
  (let [hidden (pairs @conn)] (without hidden (repo/tree-at conn commit))))

(defn read-at [conn commit path]
  (when-not (when-let [hidden (seq (filter #(= path (first %)) (pairs @conn)))]
              (some #{[path (:content (get (repo/tree-at conn commit) path))]} hidden))
    (repo/read-at conn commit path)))

(defn graph
  "What `knowledge/at` knows of a revision, without the hidden pages and what
   they say."
  [db revision]
  (when-let [graph (kg/at db revision)]
    (let [hidden (pairs db)
          entities (into #{} (for [path (distinct (map first hidden))
                                   :let [tree-content (:kg/content (d/entity graph [:kg/page path]))]
                                   :when (or (nil? tree-content) (hidden [path tree-content]))
                                   datom (d/datoms graph :avet :kg/file path)]
                               (:e datom)))]
      (if (seq entities) (d/filter graph (fn [_ datom] (not (entities (:e datom))))) graph))))

(defn mask
  "`text` without the names of hidden files."
  ([db] (let [names (sort-by (comp - count) (distinct (map first (pairs db))))]
          (fn [text] (when text (reduce #(str/replace %1 %2 "a hidden file") text names)))))
  ([db text] ((mask db) text)))

(defn listing
  "The hidden files, the last first."
  [conn]
  (let [db @conn current (pairs db)]
    (->> (d/datoms db :aevt :hidden/path) (map #(d/entity db (:e %)))
         (filter #(current [(:hidden/path %) (:hidden/content %)]))
         (group-by :hidden/path)
         (mapv (fn [[path rows]] (let [{:hidden/keys [by at]} (last (sort-by :hidden/at rows))]
                                   {:path path :versions (count rows) :by by :at (inst-ms at)})))
         (sort-by (juxt (comp - :at) :path)) vec)))

(defn- trees
  "The files of every commit there is, also of proposals and of work that is
   still going on."
  [conn]
  (let [main @conn
        ;; Most commits are on several branches. Without a snapshot nobody has
        ;; read the files of a commit yet.
        found (reduce (fn [found db]
                        (reduce (fn [found {:geschichte.commit/keys [id snapshot]}]
                                  (if (or (nil? snapshot) (found id)) found (assoc found id db)))
                                found (query/commits db)))
                      {} (cons main (map #(d/branch-as-db main %) (ws/list conn))))]
    (map (fn [[id db]] (repo/tree-at (atom db) id)) found)))

(defn plan
  "Hide everything that was ever called one of `paths` or was ever in a folder
   of that name, and what was the same under a name that is gone. Returns the
   `:facts`, and in `:copies` the current files that have the same content and
   stay."
  [conn paths actor]
  (let [asked (set paths)
        all (into #{} (comp cat (map (fn [[path {:keys [content size]}]] [path content size]))) (trees conn))
        paths (into asked (comp (map first) (filter (fn [path] (some #(str/starts-with? path (str % "/")) asked)))) all)
        ;; Every empty file is the same.
        contents (into #{} (keep (fn [[path content size]] (when (and (paths path) (pos? size)) content))) all)
        now (into {} (map (fn [[path e]] [path (:content e)])) (repo/tree-at conn nil))
        stays? (fn [path content] (and (not (paths path)) (= content (now path))))
        rows (for [[path content] all :when (or (paths path) (and (contents content) (not (stays? path content))))] [path content])
        at (java.util.Date.)]
    (doseq [path asked]
      (check (some (fn [[known]] (or (= known path) (str/starts-with? known (str path "/")))) rows) :missing))
    {:copies (vec (sort (for [[path content] now :when (and (contents content) (stays? path content))] path)))
     :facts (mapv (fn [[path content]] {:hidden/key (str content ":" path) :hidden/path path :hidden/content content
                                        :hidden/by actor :hidden/at at}) rows)}))

(defn show-facts
  "Take back that `paths` are hidden."
  [db paths]
  (let [rows (mapcat #(d/datoms db :avet :hidden/path %) paths)]
    (check (seq rows) :missing)
    (mapv (fn [row] [:db/retractEntity (:e row)]) rows)))

;; The index of what files define has the text of all versions, and assistants
;; may query it.

(defn- changes-of
  "The entries of the index about hidden versions, with their commits."
  [db hidden]
  (let [paths (into #{} (map first) hidden)
        content (memoize (fn [id] (try (into {} (repo/tree-at (atom db) id)) (catch clojure.lang.ExceptionInfo _ {}))))]
    (for [path paths
          change (d/q '[:find [?c ...] :in $ ?path :where [?c :code.change/path ?path]] db path)
          :let [{commit :code.change/commit} (d/entity db change)
                commits (cons commit (:geschichte.commit/parents commit))]
          :when (some #(hidden [path (:content (get (content (:geschichte.commit/id %)) path))]) commits)]
      {:change change :commit (:db/id commit)})))

(defn forget-text!
  "Take hidden versions out of the index of definitions and uses."
  [conn]
  (let [db @conn hidden (pairs db)]
    (when (seq hidden)
      (let [changes (into #{} (map :change) (changes-of db hidden))
            forms (into #{} (mapcat #(concat (d/datoms db :eavt % :code.change/added) (d/datoms db :eavt % :code.change/removed))) changes)
            used? (fn [form] (or (seq (d/datoms db :avet :code.file/forms form))
                                 (some (complement changes) (map :e (mapcat #(d/datoms db :avet % form) [:code.change/added :code.change/removed])))))
            gone (into (vec changes) (remove used?) (distinct (map :v forms)))]
        (when (seq gone) (d/transact conn (mapv #(vector :db/retractEntity %) gone)))))))

(defn recall-tx
  "Have the index read all of history again, once something is shown. It takes
   a commit that it has read to say the same of the commits before it."
  [db]
  (for [attribute [:code.commit/readers :code.ref/readers] row (d/datoms db :aevt attribute)]
    [:db/retract (:e row) attribute (:v row)]))
