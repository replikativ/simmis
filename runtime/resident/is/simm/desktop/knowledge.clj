(ns is.simm.desktop.knowledge
  "One rebuildable Markdown projection per single-branch Memory. Only the
   admitted file writer publishes it. A path is never an explicit identity."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [geschichte.query :as query]
            [hasch.core :as hasch]
            [is.simm.documents.blocks :as blocks]
            [is.simm.documents.identity :as identity]
            [is.simm.documents.markdown :as md]
            [is.simm.documents.metadata :as metadata]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(def schema
  (mapv (fn [[attr type mode]]
          (cond-> {:db/ident attr :db/valueType (keyword "db.type" (name type))
                   :db/cardinality (if (= :many mode) :db.cardinality/many :db.cardinality/one)}
            mode (assoc :db/index true)
            (= :unique mode) (assoc :db/unique :db.unique/value)))
        [[:kg/cut :string :unique] [:kg/id :uuid :unique] [:kg/page :string :unique] [:kg/asset :string :unique]
         [:kg/file :string :index] [:kg/content :uuid] [:kg/kind :keyword]
         [:kg/explicit :boolean] [:kg/parent :uuid :index] [:kg/ordinal :long]
         [:kg/from :long] [:kg/to :long] [:kg/level :long]
         [:kg/types :uuid :many] [:kg/properties :uuid :many] [:kg/declarations :string]
         [:kg/source :uuid :index] [:kg/group :uuid :index] [:kg/target :string :index] [:kg/fragment :string]
         [:kg/destination :uuid :index] [:kg/label :string]]))

(defn markdown? [path] (boolean (re-find #"(?i)\.(md|markdown)$" path)))

(defn- declared [row {:keys [types bindings values] :as scope}]
  (cond-> row
    (seq types) (assoc :kg/types types)
    (seq bindings) (assoc :kg/properties (mapv :id (vals bindings)))
    (or (seq types) (seq bindings) (seq values)) (assoc :kg/declarations (pr-str scope))))

(defn- destination [fragment]
  (when (str/starts-with? (or fragment "") "^")
    (identity/canonical-uuid (subs fragment 1))))

(defn- edge [page revision path source {:keys [kind from to target fragment label]}]
  (let [id (destination fragment)]
    (cond-> {:kg/id (hasch/uuid [:link page revision from to])
             :kg/file path :kg/kind kind :kg/from from :kg/to to
             :kg/source source :kg/target (str/trim target)}
      fragment (assoc :kg/fragment fragment)
      label (assoc :kg/label label)
      id (assoc :kg/destination id))))

(defn- outline [page revision path groups scopes]
  ;; Thread the heading stack through siblings in one scope. Lists supply
  ;; their own nesting. A group boundary resets the local heading stack.
  (let [ordinals (volatile! {})
        rows (volatile! [])]
    (letfn [(visit [parent nodes]
              (reduce
               (fn [stack {:keys [kind from to heading-level syntax children id] :as node}]
                 (if (#{:BulletList :OrderedList} kind)
                   (do (visit (or (second (peek stack)) parent) children) stack)
                   (let [stack (if heading-level
                                 (loop [s stack]
                                   (if (and (seq s) (>= (first (peek s)) heading-level))
                                     (recur (pop s)) s)) stack)
                         owner (or (second (peek stack)) parent)
                         n (get @ordinals owner 0)
                         group? (= :explicit (:identity-status node))
                         key (or id (hasch/uuid [:outline page revision kind from to]))]
                     (vswap! ordinals assoc owner (inc n))
                     (vswap! rows conj
                             (declared (cond-> {:kg/id key :kg/file path :kg/kind (or kind :group)
                                               :kg/from from :kg/to to :kg/explicit group?
                                               :kg/parent owner :kg/ordinal n}
                                         heading-level (assoc :kg/level (long heading-level)))
                                       (get scopes key)))
                     (if group?
                       (visit key (sort-by :from (concat syntax children)))
                       (visit key (filter #(#{:BulletList :OrderedList} (:kind %)) children)))
                     (cond-> stack heading-level (conj [heading-level key])))))
               [] nodes))]
      (visit page (mapcat #(if (= :explicit (:identity-status %)) [%] (:syntax %)) groups))
      @rows)))

(defn- occurrences [page revision path rows refs]
  ;; Both streams are in source order. The last open range is the
  ;; innermost containing outline node, including nested list items.
  (loop [remaining rows, refs refs, stack [], result []]
    (if-let [r (first refs)]
      (let [[before after] (split-with #(<= (:kg/from %) (:from r)) remaining)
            stack (reduce (fn [s row]
                            (conj (drop-while #(<= (:kg/to %) (:kg/from row)) s) row))
                          stack before)
            stack (drop-while #(< (:kg/to %) (:to r)) stack)]
        (recur after (next refs) stack
               (conj result
                     (let [owner (some #(when (:kg/explicit %) (:kg/id %)) stack)]
                       (cond-> (edge page revision path (or (:kg/id (first stack)) page) r)
                         owner (assoc :kg/group owner))))))
      result)))

(defn project [repository path text content]
  (let [doc (md/parse text)
        {:keys [id identity-status]} (identity/document repository path doc)
        _ (check id :invalid)
        {:keys [blocks status]} (blocks/project id doc)
        _ (check (= :ready status) :invalid)
        ids (into #{} (comp (filter #(= :explicit (:identity-status %))) (map :id))
                  (mapcat #(tree-seq (comp seq :children) :children %) blocks))
        scopes (metadata/decode (get-in doc [:frontmatter :properties]) ids)
        _ (check (not= :invalid (:status scopes)) :invalid)
        page (declared {:kg/id id :kg/page path :kg/file path :kg/kind :page
                        :kg/content content :kg/explicit (= :explicit identity-status)}
                       (:page scopes))
        rows (outline id (:revision doc) path blocks (:blocks scopes))
        refs (md/references doc)]
    (into (into [page] rows) (occurrences id (:revision doc) path rows refs))))

(defn- by [db attr value]
  (map #(d/entity db (:e %)) (d/datoms db :avet attr value)))

(defn links [db path]
  (->> (by db :kg/file path)
       (filter #(= :wikilink (:kg/kind %)))
       (sort-by :kg/from)
       (map #(str (:kg/target %) (when-let [fragment (:kg/fragment %)] (str "#" fragment))))
       distinct vec))

(defn- replacement [db paths rows]
  (let [prior (into {} (map (juxt :kg/id identity)) (mapcat #(by db :kg/file %) paths))
        wanted (set (map :kg/id rows))]
    (check (= (count rows) (count wanted)) :conflict)
    (doseq [{id :kg/id :as row} rows]
      (if-let [old (prior id)]
        (check (and (= (:kg/kind old) (:kg/kind row))
                    (= (:kg/explicit old) (:kg/explicit row))) :conflict)
        (check (nil? (d/entity db [:kg/id id])) :conflict)))
    (into (vec (for [[id row] prior :when (not (wanted id))]
                 [:db.fn/retractEntity (:db/id row)]))
          (mapcat
           (fn [row]
             (if-let [old (prior (:kg/id row))]
               (let [eid (:db/id old)]
                 (conj (vec (for [{:keys [a v]} (d/datoms db :eavt eid)
                                  :when (or (not (contains? row a))
                                            (and (#{:kg/types :kg/properties} a)
                                                 (not (some #{v} (get row a)))))]
                              [:db/retract eid a v]))
                       (assoc row :db/id eid)))
               [row])))
          rows)))

(defn changes [db documents]
  ;; Check ownership over all affected pages. A moved group keeps its
  ;; entity, while an ID outside this set is still a conflict.
  (let [repository (:geschichte.repo/id (query/repository db))
        pages (filterv (comp markdown? key) documents)
        rows (mapcat (fn [[path [text content]]] (project repository path text content)) pages)]
    (into (replacement db (map key pages) rows)
          ;; Exact non-Markdown paths shadow extensionless wiki links too.
          (for [p (keys documents)
                :when (and (not (markdown? p)) (not (d/entity db [:kg/asset p])))]
            {:kg/asset p}))))

(defn at [db revision]
  (when-let [cut (first (d/datoms db :avet :kg/cut revision))]
    (d/as-of db (:tx cut))))

(defn resolve-id [db id]
  (let [e (d/entity db [:kg/id id])]
    (when (:kg/explicit e) e)))

(defn- exact [db path]
  (or (:kg/page (d/entity db [:kg/page path]))
      (:kg/asset (d/entity db [:kg/asset path]))))

(defn- target-page [db edge]
  (if-let [id (:kg/destination edge)]
    (:kg/file (resolve-id db id))
    (let [target (:kg/target edge)]
      (or (exact db target)
          (:kg/page (d/entity db [:kg/page (str target ".md")]))))))

(defn- incoming [db path]
  (let [short (str/replace path #"\.md$" "")
        names (cond-> [path] (and (not= short path) (not (exact db short))) (conj short))
        inbound (mapcat #(by db :kg/target %) names)
        anchored (for [row (by db :kg/file path) :when (:kg/explicit row)
                       edge (by db :kg/destination (:kg/id row))] edge)]
    (concat (remove :kg/destination inbound) anchored)))

(defn backlinks [db path]
  (into [] (comp (map :kg/file) (distinct) (take 100)) (incoming db path)))

(defn- summary [row]
  (into {} (for [[k v] (select-keys row [:kg/id :kg/file :kg/kind :kg/explicit :kg/parent
                                         :kg/ordinal :kg/from :kg/to :kg/level :kg/content
                                         :kg/types :kg/properties :kg/declarations
                                         :kg/target :kg/source :kg/group :kg/fragment :kg/label :kg/destination])]
             [(keyword (name k)) (if (set? v) (sort (map str v)) (if (uuid? v) (str v) v))])))

(defn inspect [db path id]
  (let [root (if id (resolve-id db (identity/canonical-uuid id)) (d/entity db [:kg/page path]))
        _ (check root :missing)
        file (:kg/file root)
        rows (by db :kg/file file)
        incoming-rows (take 101 (if (:kg/page root)
                                  (incoming db file)
                                  (by db :kg/destination (:kg/id root))))
        inside? #(or (nil? (:kg/from root))
                     (and (<= (:kg/from root) (:kg/from %)) (<= (:kg/to %) (:kg/to root))))]
    {:root (summary root)
     :incoming (mapv summary (take 100 incoming-rows))
     :more-incoming? (> (count incoming-rows) 100)
     :outline (->> rows
                   (filter #(and (:kg/parent %) (not= (:kg/id root) (:kg/id %)) (inside? %)))
                   (sort-by :kg/from) (mapv summary))
     :references (->> rows (filter #(and (:kg/source %) (inside? %))) (sort-by :kg/from)
                      (mapv #(assoc (summary %) :resolved (target-page db %))))}))
