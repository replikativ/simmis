(ns is.simm.desktop.knowledge
  "One rebuildable Markdown projection per single-branch Memory. Only the
   admitted file writer publishes it. A path is never an explicit identity."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [geschichte.query :as query]
            [hasch.core :as hasch]
            [is.simm.documents.blocks :as blocks]
            [is.simm.documents.identity :as identity]
            [lesart.markdown.syntax :as md]
            [is.simm.documents.metadata :as metadata]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(def schema
  (mapv (fn [[attr type mode]]
          (cond-> {:db/ident attr :db/valueType (keyword "db.type" (name type))
                   :db/cardinality (if (= :many mode) :db.cardinality/many :db.cardinality/one)}
            mode (assoc :db/index true)
            (= :unique mode) (assoc :db/unique :db.unique/value)))
        [[:annotation/block :uuid :index] [:annotation/field :uuid :index]
         [:annotation/text :string :index] [:annotation/integer :long :index] [:annotation/ref :uuid :index]
         [:kg/cut :string :unique] [:kg/id :uuid :unique] [:kg/page :string :unique] [:kg/asset :string :unique]
         [:kg/file :string :index] [:kg/content :uuid] [:kg/kind :keyword]
         [:kg/explicit :boolean] [:kg/parent :uuid :index] [:kg/ordinal :long]
         [:kg/from :long] [:kg/to :long] [:kg/level :long]
         [:kg/types :uuid :many] [:kg/properties :uuid :many] [:kg/declarations :string]
         [:kg/source :uuid :index] [:kg/group :uuid :index] [:kg/target :string :index] [:kg/fragment :string :index]
         [:kg/name :string :many] [:kg/anchor :string :index] [:kg/href :string]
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

(defn basename [path] (last (str/split path #"/")))

(defn- names-for [path doc]
  (let [base (last (str/split path #"/"))
        aliases (get-in doc [:frontmatter :properties "aliases"])]
    (distinct (concat [base (str/replace base #"(?i)\.md$" "")]
                      (filter #(and (string? %) (not (str/blank? %)))
                              (if (sequential? aliases) aliases [aliases]))))))

(defn local-link [path {:keys [kind target] :as ref}]
  (if (not= kind :link) ref
      (when-not (re-find #"^(?:[a-zA-Z][a-zA-Z0-9+.-]*:|//)" target)
        (try
          (let [[raw fragment] (str/split target #"#" 2)
                decode #(java.net.URLDecoder/decode (str/replace % "+" "%2B") "UTF-8")
                root (.resolve (java.nio.file.Path/of "/" (into-array String [])) path)
                relative (if (empty? raw) root (.resolveSibling root (decode raw)))]
            (assoc ref :href target :fragment (some-> fragment decode)
                   :target (subs (str (.normalize relative)) 1)))
          (catch IllegalArgumentException _ nil)))))

(defn- edge [page revision path source {:keys [kind from to target fragment label href]}]
  (let [id (destination fragment)]
    (cond-> {:kg/id (hasch/uuid [:link page revision from to])
             :kg/file path :kg/kind kind :kg/from from :kg/to to
             :kg/source source :kg/target (str/trim target)}
      fragment (assoc :kg/fragment fragment)
      href (assoc :kg/href href)
      label (assoc :kg/label label)
      id (assoc :kg/destination id))))

(defn- outline [page revision path groups scopes source]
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
                         anchor (or (:anchor (blocks/paragraph-anchor source node))
                                    (when heading-level
                                      (-> (subs source from to) str/trim
                                          (str/replace #"^#{1,6}\s+" "")
                                          (str/replace #"\s+#+$" ""))))
                         key (or id (hasch/uuid [:outline page revision kind from to]))]
                     (vswap! ordinals assoc owner (inc n))
                     (vswap! rows conj
                             (declared (cond-> {:kg/id key :kg/file path :kg/kind (or kind :group)
                                               :kg/from from :kg/to to :kg/explicit group?
                                               :kg/parent owner :kg/ordinal n}
                                         anchor (assoc :kg/anchor (if heading-level anchor (str "^" anchor)))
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
                        :kg/name (vec (names-for path doc)) :kg/content content :kg/explicit (= :explicit identity-status)}
                       (:page scopes))
        rows (outline id (:revision doc) path blocks (:blocks scopes) text)
        refs (keep #(local-link path %) (md/link-references doc))]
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
        next-rows (into {} (map (juxt :kg/id identity)) rows)
        wanted (set (keys next-rows))]
    (check (= (count rows) (count wanted)) :conflict)
    (doseq [{id :kg/id :as row} rows]
      (if-let [old (prior id)]
        (check (and (= (:kg/kind old) (:kg/kind row))
                    (= (:kg/explicit old) (:kg/explicit row))) :conflict)
        (check (nil? (d/entity db [:kg/id id])) :conflict)))
    (into (vec (concat
                (for [[id row] prior :when (not (wanted id))]
                  [:db.fn/retractEntity (:db/id row)])
                ;; Only validated property commands can assert typed values.
                ;; A raw edit invalidates them, a move keeps them intact.
                (for [[id row] prior
                      :when (and (= :group (:kg/kind row))
                                 (not= (:kg/declarations row) (:kg/declarations (next-rows id))))
                      fact (by db :annotation/block id)]
                  [:db.fn/retractEntity (:db/id fact)])))
          (mapcat
           (fn [row]
             (if-let [old (prior (:kg/id row))]
               (let [eid (:db/id old)]
                 (conj (vec (for [{:keys [a v]} (d/datoms db :eavt eid)
                                  :when (or (not (contains? row a))
                                            (and (#{:kg/types :kg/properties :kg/name} a)
                                                 (not (some #{v} (get row a)))))]
                              [:db/retract eid a v]))
                       (assoc row :db/id eid)))
               [row])))
          rows)))

(defn at [db revision]
  (when-let [cut (first (d/datoms db :avet :kg/cut revision))]
    (d/as-of db (:tx cut))))

(defn resolve-id [db id]
  (let [e (d/entity db [:kg/id id])]
    (when (:kg/explicit e) e)))

(defn- exact [db path]
  (or (:kg/page (d/entity db [:kg/page path]))
      (:kg/asset (d/entity db [:kg/asset path]))))

(defn- unique-match [xs]
  (let [[one two] (take 2 xs)] (when-not two one)))

(defn page-for [db edge]
  (let [target (:kg/target edge)]
    (cond
      (empty? target) (:kg/file edge)
      (:kg/href edge) (exact db target)
      :else (or (exact db target)
                (exact db (str target ".md"))
                (:kg/page (unique-match (by db :kg/name target)))))))

(defn changes [db documents]
  ;; Check ownership over all affected pages. A moved group keeps its
  ;; entity, while an ID outside this set is still a conflict.
  (let [repository (:geschichte.repo/id (query/repository db))
        pages (filterv (comp markdown? key) documents)
        projected (mapcat (fn [[path [text content]]] (when text (project repository path text content))) pages)
        groups (into {} (for [r projected :when (= :group (:kg/kind r))] [(:kg/id r) (:kg/file r)]))
        ;; Initial binding needs a matching page. An arbitrary UUID in an
        ;; imported vault must not jump to an unrelated Memory-wide block.
        rows (for [row projected]
               (if-let [id (:kg/destination row)]
                 (let [old (resolve-id db id)
                       file (or (groups id)
                                (when (and (= :group (:kg/kind old))
                                           (not (contains? documents (:kg/file old))))
                                  (:kg/file old)))]
                   (if (and file (or (= file (:kg/target row)) (= file (page-for db row))))
                     row (dissoc row :kg/destination)))
                 row))]
    (into (replacement db (map key pages) rows)
          ;; Exact non-Markdown paths shadow extensionless wiki links too.
          (for [[p [text]] documents
                :when (not (markdown? p))
                :let [old (d/entity db [:kg/asset p])]
                :when (not= (some? text) (some? old))]
            (if old [:db.fn/retractEntity (:db/id old)] {:kg/asset p})))))

(defn- bound-id [db edge]
  (or (:kg/destination edge)
      (when-let [id (destination (:kg/fragment edge))]
        (let [e (resolve-id db id)]
          (when (and (= :group (:kg/kind e)) (= (:kg/file e) (page-for db edge))) id)))))

(defn- target-page [db edge]
  (if-let [id (destination (:kg/fragment edge))]
    (when (bound-id db edge) (:kg/file (resolve-id db id)))
    (page-for db edge)))

(defn- block-incoming [db id]
  (filter #(= id (bound-id db %)) (by db :kg/fragment (str "^" id))))

(defn fragments [db path]
  (into {} (for [[k rows] (group-by :kg/anchor (by db :kg/file path))
                 :when (and k (= 1 (count rows)))]
             [k (:kg/from (first rows))])))

(defn destinations
  "`file` names one that is not in the graph, such as a PDF, if there is one."
  [db path & [file]]
  ;; Include unresolved occurrences so clients never guess after ambiguity.
  (into {}
        (for [edge (by db :kg/file path) :when (:kg/source edge)
              :let [fragment (:kg/fragment edge)
                    key (if-let [href (:kg/href edge)] (str "url:" href)
                          (str "wiki:" (:kg/target edge) (when fragment (str "#" fragment))))
                    page (or (target-page db edge) (when (and file (not fragment)) (file (:kg/target edge))))
                    id (bound-id db edge)
                    anchor (when (and page fragment (not id))
                             (unique-match (filter #(= fragment (:kg/anchor %)) (by db :kg/file page))))]]
          [key (when (and page (or (not fragment) id anchor))
                 (cond-> {:path page}
                   id (assoc :block (str id))
                   anchor (assoc :fragment fragment)))])))

(defn- incoming [db path]
  (let [short (str/replace path #"\.md$" "")
        names (distinct (concat [path short] (:kg/name (d/entity db [:kg/page path]))))
        inbound (concat (mapcat #(by db :kg/target %) names)
                        (filter #(= "" (:kg/target %)) (by db :kg/file path)))
        anchored (for [row (by db :kg/file path) :when (:kg/explicit row)
                       edge (block-incoming db (:kg/id row))] edge)]
    (concat
     (for [edge inbound
           :when (not (destination (:kg/fragment edge)))
           :let [resolved (page-for db edge)]
           :when (or (= path resolved)
                     (and (nil? resolved) (nil? (exact db path)) (not (:kg/href edge))
                          (some #{(:kg/target edge)} [short path])))]
       edge)
     anchored)))

(defn check-rename! [db path destination]
  ;; Changing name candidates can turn ambiguity into a silently wrong
  ;; destination or shadow a previously unique short link. Resolve these
  ;; references explicitly before renaming. Only inspect affected spellings.
  (let [old (set (:kg/name (d/entity db [:kg/page path])))
        future (set (names-for destination nil))
        exact-names (set [destination (str/replace destination #"\.md$" "")])]
    (doseq [name (distinct (concat old future exact-names))
            edge (by db :kg/target name)
            :when (and (not (:kg/href edge)) (not (:kg/destination edge)))
            :let [current (page-for db edge)]]
      (check (or (= path current)
                 (and (not (exact-names name))
                      (or (exact db name) (exact db (str name ".md"))
                          (and (not (old name)) (nil? current)))))
             :conflict))))

(defn check-move!
  "As for a rename. A page that keeps its file name also keeps every link
   that uses only this name, so just the full path can clash."
  [db path destination]
  (if (= (basename path) (basename destination))
    (doseq [name [destination (str/replace destination #"\.md$" "")]
            edge (by db :kg/target name)
            :when (and (not (:kg/href edge)) (not (:kg/destination edge)))]
      (check (#{path} (page-for db edge)) :conflict))
    (check-rename! db path destination)))

(defn relative-url [page destination]
  (let [root (java.nio.file.Path/of "/" (into-array String []))
        parent (.getParent (.resolve root ^String page))]
    (str/join "/" (for [component (.relativize parent (.resolve root ^String destination))]
                    (str/replace (java.net.URLEncoder/encode (str component) "UTF-8") "+" "%20")))))

(defn inbound [db path ids]
  (let [edges (if ids (mapcat #(block-incoming db %) ids) (incoming db path))]
    (map #(select-keys % [:kg/file :kg/from :kg/to :kg/target :kg/kind :kg/href :kg/fragment]) edges)))

(defn mentions
  "Pages with a link that spells out this path. Documents such as PDFs have
   no page of their own to resolve it."
  [db path]
  (into #{} (map :kg/file) (by db :kg/target path)))

(defn backlinks [db path]
  (into [] (comp (map :kg/file) (distinct) (take 100)) (incoming db path)))

(defn link-impact
  "Compare page bindings at the exact base and staged graph. Include a
   bounded sample of other pages that might need editorial follow-up."
  [before after changed path]
  (let [bindings (fn [db] (into {} (filter (fn [[k _]] (str/starts-with? k "wiki:")))
                               (destinations db path)))
        old (bindings before) new (bindings after)
        changes (for [k (sort (distinct (concat (keys old) (keys new))))
                      :when (not= (find old k) (find new k))]
                  {:link (subs k 5) :from (get old k) :to (get new k)
                   :status (cond (not (contains? new k)) :removed
                                 (nil? (get new k)) :unresolved
                                 (get old k) :redirected
                                 :else :linked)})
        related (->> (concat (incoming before path) (incoming after path))
                     (map :kg/file) (remove changed) distinct (take 11) vec)]
    {:path path :links (vec (take 32 changes)) :more-links? (boolean (nth changes 32 nil))
     :related (vec (take 10 related)) :more-related? (> (count related) 10)}))

(defn- summary [row]
  (into {} (for [[k v] (select-keys row [:kg/id :kg/file :kg/kind :kg/explicit :kg/parent
                                         :kg/ordinal :kg/from :kg/to :kg/level :kg/content
                                         :kg/types :kg/properties :kg/declarations
                                         :kg/target :kg/source :kg/group :kg/fragment :kg/label :kg/destination])]
             [(keyword (name k)) (if (set? v) (sort (map str v)) (if (uuid? v) (str v) v))])))

(defn candidates
  "Exact basename or declared alias. Never promote a name match to identity."
  [db alias]
  (let [rows (vec (take 21 (by db :kg/name alias)))]
    {:matches (mapv (fn [row]
                      (cond-> {:path (:kg/page row)}
                        (:kg/explicit row) (assoc :identity (str (:kg/id row)))))
                    (take 20 rows))
     :more? (> (count rows) 20)}))

(defn suggested-pages
  "Bounded editorial hints. An H1 can suggest a page but never changes
   canonical wiki-link resolution or identity."
  [db term]
  (let [names (map :kg/page (by db :kg/name term))
        headings (take 12 (by db :kg/anchor term))
        titles (keep #(when (= 1 (:kg/level %)) (:kg/file %)) headings)
        paths (vec (take 4 (distinct (concat names titles))))]
    (when (seq paths)
      {:mention term :paths (vec (take 3 paths))
       :ambiguous (boolean (or (next paths) (= 12 (count headings))))})))

(defn linked-page [db target]
  (when-let [path (page-for db {:kg/target target})]
    (when (markdown? path) path)))

(defn inspect [db path id]
  (let [root (if id (resolve-id db (identity/canonical-uuid id)) (d/entity db [:kg/page path]))
        _ (check root :missing)
        file (:kg/file root)
        rows (by db :kg/file file)
        incoming-rows (take 101 (if (:kg/page root)
                                  (incoming db file)
                                  (block-incoming db (:kg/id root))))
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

(defn adopt-annotations
  "Only carry typed assertions made by the trusted block editor. Raw source
   declarations alone are insufficient. changes retracts invalidated groups."
  [before after paths]
  (for [path paths
        group (by after :kg/file path)
        :when (= :group (:kg/kind group))
        :let [id (:kg/id group)
              old (resolve-id before id)]
        :when (not= (:kg/declarations old) (:kg/declarations group))
        fact (by after :annotation/block id)]
    (select-keys fact [:annotation/block :annotation/field :annotation/text
                       :annotation/integer :annotation/ref])))

(defn projection-id
  "Compare the reviewed graph with the publisher's graph independently of
   local entity and transaction numbers. Only touch the changed paths."
  [db paths]
  (let [facts (fn [eid]
                (into #{} (map (juxt :a :v)) (d/datoms db :eavt eid)))]
    (hasch/uuid
     (into #{} (for [path paths
                     row (by db :kg/file path)]
                 [(facts (:db/id row))
                  (when (= :group (:kg/kind row))
                    (into #{} (map #(facts (:e %))) (d/datoms db :avet :annotation/block (:kg/id row))))])))))

(defn verify-projection-tx [db paths expected]
  (check (= expected (projection-id db paths)) :projection-mismatch)
  [])
