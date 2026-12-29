(ns is.simm.schema.managed
  "One versioned vocabulary per Memory, and the pages typed with it. A page is
   typed by its header, wherever it is kept, and its row in the database always
   follows from its file: see `changes`. Nothing here writes to a Memory."
  (:require [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [datahike.api :as d]
            [datahike.db :as db]
            [geschichte.repo :as repo]
            [hasch.core :as hasch]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.schema.crm :as crm]
            [is.simm.schema.page :as page]
            [is.simm.schema.value :as value]
            [katzen.acset.datahike :as kd]
            [lesart.markdown.syntax :as md])
  (:import [java.nio.charset StandardCharsets]))

(def path "Schema/managed.edn")

(defn reserved?
  "Whether a path is in a folder of Simmis itself: records, saved views and the
   schema. These change through their own operations, not as ordinary files."
  [path]
  (boolean (re-find #"^(Entities|Collections|Schema)/" path)))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- head [snapshot]
  (or (some-> (repo/head-commit snapshot) :geschichte.commit/id str) "empty"))

(defn read-definition [snapshot basis]
  (when-not (= "empty" basis)
    (let [revision (parse-uuid basis)]
      (check (and revision (repo/commit-by-id snapshot revision)) :missing)
      (when-let [raw (repo/read-at snapshot revision path)]
        (edn/read-string (String. ^bytes raw StandardCharsets/UTF_8))))))

(defn- key? [k]
  (and (keyword? k) (re-matches #"[a-z][a-z0-9-]{0,63}" (name k))))

(def max-types 32)
(def max-properties 128)

(defn validate! [{:keys [objects attrs homs requires attr-types equations] :as s}]
  ;; Restrict this pilot to the vocabulary understood by both bindings.
  (check (and (= #{:name :objects :requires :attrs :homs :attr-types :equations} (set (keys s)))
              (simple-keyword? (:name s)) (vector? objects) (<= 1 (count objects) max-types)
              (every? #(and (simple-keyword? %) (key? %)) objects)
              (map? requires) (every? set? (vals requires))
              (vector? attrs) (vector? homs) (<= (+ (count attrs) (count homs)) max-properties)
              (= [] equations) (vector? attr-types) (every? value/kinds attr-types))
         :invalid)
  (doseq [{:keys [name required label] :as field} (concat attrs homs)]
    (check (and (every? #{:name :dom :codom :required :label :cardinality :choices} (keys field))
                (qualified-keyword? name) (key? name)
                (re-matches #"[a-z][a-z0-9-]{0,63}" (namespace name))
                (or (nil? required) (boolean? required))
                (or (nil? label) (and (string? label) (<= 1 (count label) 100))))
           :invalid)))

(defn names-of [{:keys [objects attrs homs]}]
  (into (set objects) (map :name) (concat attrs homs)))

(defn compile-definition [{:keys [schema ids]}]
  (validate! schema)
  (check (and (= (names-of schema) (set (keys ids)))
              (every? uuid? (vals ids)) (apply distinct? (vals ids))) :invalid-identity)
  (crm/plan schema #(keyword "simmis.property" (str "p-" (ids %)))))

(defn submitted-definition
  "The definition in a file that somebody may have written by hand."
  [text]
  (let [definition (try (edn/read-string text) (catch RuntimeException _) (catch StackOverflowError _))]
    (check (and (map? definition) (= #{:schema :ids} (set (keys definition)))
                (map? (:schema definition)) (map? (:ids definition))) :invalid)
    (try (compile-definition definition)
         (catch clojure.lang.ExceptionInfo e (throw e))
         (catch RuntimeException _ (check false :invalid)))
    definition))

(defn- contracts [{:keys [ids]} {:keys [fields memberships]}]
  (into (into {} (for [[t types] memberships] [(ids t) [:type (set (map ids types))]]))
        (for [{:keys [name dom codom cardinality required]} fields]
          [(ids name) [:field (ids dom) (get ids codom codom)
                       (or cardinality :one) (boolean required)]])))

(defn- compatible! [old before next-plan definition]
  (let [past (contracts old before)
        future (contracts definition next-plan)]
    (check (every? (fn [[k id]] (= id (get (:ids definition) k id))) (:ids old))
           :alias-rebound)
    (check (= past (select-keys future (keys past))) :migration-required)
    ;; Every saved value must still be a choice. More choices do no harm.
    (let [choices (fn [{:keys [ids]} {:keys [fields]}]
                    (into {} (for [{:keys [name choices]} fields] [(ids name) (some-> choices set)])))
          after (choices definition next-plan)]
      (doseq [[id before] (choices old before)]
        (check (and (= (some? before) (some? (after id))) (set/subset? before (after id)))
               :migration-required)))
    (doseq [{:keys [name required dom]} (:fields next-plan)]
      (when (and required (past ((:ids definition) dom)))
        (check (past ((:ids definition) name)) :migration-required)))))

(def row-schema
  [{:db/ident :simmis.row/id :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :simmis.row/type :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/many :db/index true}])

(defn- installation-tx [db native owned initial?]
  ;; Repeat physical checks inside publication. An existing compatible
  ;; attribute is not evidence that this vocabulary owns it.
  (let [columns (kd/schema-tx db native)
        missing (set (map :db/ident columns))]
    (doseq [{:keys [name]} (concat (:attrs native) (:homs native))]
      (if (owned name)
        (check (not (missing name)) :binding-missing)
        (check (missing name) :binding-occupied)))
    (let [installed (d/schema db)]
      (doseq [{:db/keys [ident] :as spec} row-schema]
        (let [actual (get installed ident)]
          (check (if initial? (nil? actual)
                     (and (= spec (select-keys actual (keys spec)))
                          (= (:db/unique spec) (:db/unique actual))))
                 :row-schema-conflict))))
    (if initial? (into columns row-schema) columns)))

(defn prepare [snapshot basis definition]
  (let [old (read-definition snapshot basis)
        before (when old (compile-definition old))
        next-plan (compile-definition definition)
        owned (set (vals (:bindings before)))]
    (when old (compatible! old before next-plan definition))
    {:columns (installation-tx @snapshot (:native next-plan) owned (nil? old))
     :tx [:db.fn/call installation-tx (:native next-plan) owned (nil? old)]}))

(defn merged
  "The definition with what `ours` and `theirs` both did to `base`, which can be
   nil. Nil if they changed the same type or property in different ways, except
   that both can add choices."
  [base ours theirs]
  (let [pick (fn [b o t] (cond (= o t) o (= b o) t (= b t) o :else (reduced nil)))
        each (fn [f b o t]
               (reduce (fn [found k]
                         (let [v (f (get b k) (get o k) (get t k))]
                           (cond (reduced? v) v (nil? v) found :else (assoc found k v))))
                       {} (distinct (concat (keys o) (keys t)))))
        field (fn [b o t]
                (let [choices (when (every? :choices [o t]) (vec (distinct (mapcat :choices [o t]))))
                      same #(cond-> % (and choices %) (assoc :choices choices))]
                  (pick (same b) (same o) (same t))))
        [sb so st] (map :schema [base ours theirs])
        ;; In the order of ours, and then what they added.
        among (fn [f k by]
                (let [sides (map #(into {} (map (juxt by identity)) (k %)) [sb so st])
                      found (apply each f sides)]
                  (when found (into [] (keep found) (distinct (map by (mapcat k [so st])))))))
        made {:ids (each pick (:ids base) (:ids ours) (:ids theirs))
              :schema {:name (:name so) :equations []
                       :objects (among pick :objects identity)
                       :requires (each pick (:requires sb) (:requires so) (:requires st))
                       :attr-types (vec (distinct (mapcat :attr-types [so st])))
                       :attrs (among field :attrs :name)
                       :homs (among field :homs :name)}}]
    (when (and (:ids made) (every? some? (vals (:schema made)))) made)))

(defn source-text [definition]
  ;; Receipts bind the bytes. Retrying a decoded plan must not depend on
  ;; how the transport iterated its keyword maps or requirement sets.
  (let [ordered (walk/postwalk (fn [x]
                                 (cond (map? x) (into (sorted-map) x)
                                       (set? x) (into (sorted-set) x)
                                       :else x))
                               definition)
        text (binding [*print-length* nil *print-level* nil *print-meta* false]
               (pr-str ordered))]
    (check (= definition (edn/read-string text)) :invalid)
    text))

(defn view-path? "Whether a path is that of a saved table." [path]
  (boolean (and (string? path) (re-matches #"Collections/[a-zA-Z0-9][a-zA-Z0-9 _-]{0,79}\.edn" path))))

(defn submitted-view
  "The saved table in a file, as Simmis writes it, if its types are known."
  [{:keys [schema ids]} text]
  (let [{:keys [role columns filter equals] :as view} (try (edn/read-string text) (catch RuntimeException _) (catch StackOverflowError _))
        properties (set (map (comp ids :name) (concat (:attrs schema) (:homs schema))))]
    (check (and (map? view) (= #{:role :columns :filter :equals} (set (keys view)))
                (some #(= role (ids %)) (:objects schema)) (set? columns) (every? properties columns)
                (= (some? filter) (some? equals)) (or (nil? filter) (contains? columns filter))
                (or (nil? equals) (string? equals)) (= text (source-text view))) :invalid-view)
    view))

(defn record-path [id]
  (check (uuid? id) :invalid-id)
  (str "Entities/" id ".md"))

(defn- checked-record [{:keys [roles values body card] :as record}]
  ;; Persistent IDs only. No path, current alias or local Datahike entity ID.
  (check (and (= #{:roles :values :body} (set (keys (dissoc record :card))))
              (or (not (contains? record :card))
                  (and (vector? card) (<= 1 (count card) 12)
                       (every? uuid? card) (apply distinct? card)))
              (set? roles) (every? uuid? roles)
              (map? values) (every? uuid? (keys values)) (string? body)) :invalid-record)
  record)

(defn record-text [definition id record]
  (let [source (page/encode definition id (checked-record record))]
    (check (= record (page/decode definition id source)) :invalid-record)
    source))

(defn record-id [path]
  (when (string? path)
    (when-let [id (some-> (re-matches #"Entities/([0-9a-f-]{36})\.md" path) second parse-uuid)]
      (when (= path (record-path id)) id))))

(defn submitted-record [definition id text]
  ;; Require the same readable aliases as the reviewer's current schema.
  ;; Historical files may still use retired aliases.
  (check (string? text) :invalid-record)
  (let [record (checked-record (page/decode definition id text))]
    (check (= text (page/encode definition id record)) :invalid-record)
    record))

(defn parse-record [definition id text]
  (checked-record (page/decode definition id text)))

(defn- typed-page
  "The id and record of a page outside `Entities/` whose header names types of
   this vocabulary. Types from elsewhere, as in an imported vault, say nothing."
  [definition text]
  (when-let [{:keys [types] :as declared} (and definition (page/declared text))]
    (let [known (filter (set (vals (:ids definition))) types)]
      (when (seq known)
        (check (= (count known) (count types)) :unknown-type)
        [(:id declared) (page/record definition declared)]))))

(defn page-record
  "`[id record]` if the file is a typed page."
  [definition path text]
  (cond (nil? text) nil
        (record-id path) (do (check definition :no-schema)
                             [(record-id path) (parse-record definition (record-id path) text)])
        (kg/markdown? path) (typed-page definition text)))

(defn graph
  "The pages of a Memory as they were at a revision, without the hidden ones."
  [snapshot revision]
  (if (= revision (head snapshot)) @snapshot (hidden/graph @snapshot revision)))

(defn path-of
  "Where the page with this id is kept."
  [graph id]
  (or (when graph (:kg/file (kg/resolve-id graph id))) (record-path id)))

(defn- text-at [snapshot revision path]
  (when-let [raw (hidden/read-at snapshot (parse-uuid revision) path)]
    (String. ^bytes raw StandardCharsets/UTF_8)))

(defn read-record
  ([snapshot revision id]
   (read-record snapshot revision id (read-definition snapshot revision)))
  ([snapshot revision id definition]
   (let [path (path-of (graph snapshot revision) id)]
     (second (page-record definition path (text-at snapshot revision path))))))

(defn record-at
  "`[id record]` of the typed page at a path, if it is one."
  [snapshot revision definition path]
  (when-not (= "empty" revision)
    (page-record definition path (text-at snapshot revision path))))

(defn page-id
  "The id that a page gets with its first types, unless it already has one."
  [path text seed]
  (or (record-id path)
      (when text (parse-uuid (str (get-in (md/frontmatter text) [:properties "simmis-id"]))))
      (hasch/uuid [::page path seed])))

(defn page-text
  "The text of the page at `path` with this record. `prior` is its text so far."
  [definition path prior id {:keys [roles body] :as record}]
  (if (record-id path)
    (record-text definition id record)
    (let [header (if prior (subs prior 0 (or (:to (md/frontmatter prior)) 0)) "")
          source (page/assign definition header id (checked-record record))]
      (check (= (when (seq roles) [id record]) (page-record definition path source)) :invalid-record)
      (check (str/ends-with? source body) :invalid-record)
      source)))

(defn- records [snapshot revision definition]
  (let [paths (keys (repo/tree-at snapshot (parse-uuid revision)))
        ;; Others may refer to a hidden page, so it takes part here. `visible`
        ;; takes it out of the result.
        graph (if (= revision (head snapshot)) @snapshot (kg/at @snapshot revision))
        text #(some-> ^bytes (repo/read-at snapshot (parse-uuid revision) %) (String. StandardCharsets/UTF_8))
        typed (when graph
                (set (d/q '[:find [?path ...] :where [?page :kg/types _] [?page :kg/page ?path]] graph)))]
    (into {}
          (for [p paths :when (or (str/starts-with? p "Entities/") (contains? typed p))
                :let [_ (check (or (record-id p) (not (str/starts-with? p "Entities/"))) :invalid-record)
                      found (page-record definition p (text p))]
                :when found]
            found))))

(defn decoded [definition plan rows]
  (let [aliases (set/map-invert (:ids definition))
        many (into #{} (keep #(when (= :many (:cardinality %)) (:name %))) (:fields plan))
        decode (fn [[id value]]
                 (let [k (aliases id)]
                   (if (many k)
                     (do (check (and (vector? value) (= (count value) (count (set value)))) :invalid-list)
                         [k (set value)])
                     [k value])))]
    (into {} (for [[id {:keys [roles values card]}] rows
                   :let [asserted (set (map aliases roles))]]
               (do
                 (when card
                   (let [allowed (set (map :name (:fields (crm/describe plan asserted))))]
                     (check (every? allowed (map aliases card)) :invalid-card)))
                 [id {:roles asserted
                      :values (into {} (map decode) values)}])))))

(defn- logical [definition rows]
  (let [plan (compile-definition definition)]
    {:plan plan :rows rows :world (crm/project plan (decoded definition plan rows))}))

(defn- row-facts [{:keys [ids]} {:keys [bindings]} {:keys [fields types values]}]
  (into (set (map #(vector :simmis.row/type (ids %)) types))
        (for [{:keys [name codom cardinality]} fields
              :when (contains? values name)
              value (if (= :many cardinality) (values name) [(values name)])]
          [(bindings name)
           (if (value/kinds codom) value [:simmis.row/id value])])))

(defn- model-at [snapshot revision]
  (let [definition (read-definition snapshot revision)]
    (check definition :no-schema)
    (assoc (logical definition (records snapshot revision definition))
           :definition definition :basis revision)))

(defn describe-record [definition plan id record]
  (let [{:keys [roles values]} (get (decoded definition plan {id record}) id)]
    (assoc (crm/describe plan roles) :values values)))

(defn reconstruct
  "Host-only reference implementation. Use just the selected Geschichte tree.
   Never expose the resulting DB or a connection to room code."
  [snapshot revision]
  (let [{:keys [definition plan world] :as model} (model-at snapshot revision)
        blank (db/empty-db nil {:schema-flexibility :write :keep-history? false})
        ready (d/db-with blank (installation-tx blank (:native plan) #{} true))
        seeded (if (seq world)
                 (d/db-with ready (mapv #(hash-map :simmis.row/id %) (keys world))) ready)
        tx (for [[id row] world [a v] (row-facts definition plan row)]
             [:db/add [:simmis.row/id id] a v])]
    (assoc model :db (if (seq tx) (d/db-with seeded (vec tx)) seeded))))

(defn- hidden-rows
  "The ids of the hidden pages that a revision has."
  [snapshot revision]
  (let [pairs (hidden/pairs @snapshot)]
    (when (seq pairs)
      (let [tree (repo/tree-at snapshot (parse-uuid revision)) graph (kg/at @snapshot revision)]
        (into #{} (for [[path content] pairs
                        :when (= content (:content (get tree path)))
                        :let [id (or (record-id path) (when graph (:kg/id (d/entity graph [:kg/page path]))))] :when id]
                    id))))))

(defn visible
  "`db`, the rows of a revision, without those of hidden pages and what refers
   to them. `own?` says that nobody else has this database, as after
   `reconstruct`. Then its indexes stay ordered."
  [snapshot revision db own?]
  (let [gone (into #{} (keep #(:db/id (d/entity db [:simmis.row/id %]))) (hidden-rows snapshot revision))
        schema (d/schema db)]
    (cond (empty? gone) db
          own? (d/db-with db (mapv #(vector :db/retractEntity %) gone))
          :else (d/filter db (fn [_ {:keys [e a v]}]
                               (not (or (gone e) (and (gone v) (= :db.type/ref (get-in schema [a :db/valueType]))))))))))

(defn- saved-facts
  "What the database says about a row, in the form of `row-facts`."
  [db owned id]
  (when-let [row (d/entity db [:simmis.row/id id])]
    (into #{} (for [{:keys [a v]} (d/datoms db :eavt (:db/id row))
                    :when (or (= :simmis.row/type a) (owned a))]
                [a (if (= :db.type/ref (get-in (d/schema db) [a :db/valueType]))
                     [:simmis.row/id (:simmis.row/id (d/entity db v))]
                     v)]))))

(defn- typed-row
  "The id of the row which a file at `path` has."
  [db path]
  (let [id (or (record-id path)
               (let [page (d/entity db [:kg/page path])] (when (:kg/explicit page) (:kg/id page))))]
    (when (and id (d/entity db [:simmis.row/id id])) id)))

(defn- check-incoming!
  "A row that is gone, or has lost a type, must not be what an unchanged row
   refers to. Changed rows are checked with their new targets."
  [db definition plan id lost gone? changed]
  (doseq [{:keys [name codom]} (get-in definition [:schema :homs]) :when (lost codom)
          edge (d/datoms db :avet ((:bindings plan) name) (:db/id (d/entity db [:simmis.row/id id])))
          :let [source (:simmis.row/id (d/entity db (:e edge)))]]
    (when-not (changed source)
      (throw (ex-info "Referenced" {:reason (if gone? :referenced :invalid-value) :at [source name]
                                    :by [(path-of db source)]})))))

(defn file-references
  "`[id property path]` for the files that rows name."
  [db {:keys [fields bindings]}]
  (for [{:keys [name codom]} fields :when (and (= :File codom) (d/entity db [:db/ident (bindings name)]))
        {:keys [e v]} (d/datoms db :aevt (bindings name))]
    [(:simmis.row/id (d/entity db e)) name v]))

(defn- check-files!
  "Every file that a row names has to be there after the commit."
  [db plan rows gone paths there?]
  (doseq [[id {:keys [fields values]}] rows
          {:keys [name codom cardinality]} fields :when (and (= :File codom) (contains? values name))
          path (if (= :many cardinality) (values name) [(values name)])]
    (when-not (there? path)
      (throw (ex-info "Missing file" {:reason :invalid-value :at [id name] :path (paths id)}))))
  (doseq [[id name path] (file-references db plan)
          :when (not (or (rows id) (gone id) (there? path)))]
    (throw (ex-info "Referenced" {:reason :referenced :at [id name] :path path :by [(path-of db id)]}))))

(defn changes
  "The facts of the rows that a commit changes in the Memory `db`. `docs` maps
   every changed path to its new text, or to nil if the file is gone. `there?`
   says whether the Memory has a file afterwards. Everything that publishes
   files goes through here, so no file can say something else than its row,
   whoever wrote it. New rows may refer to each other."
  ([db docs]
   (let [tree (delay (let [snapshot (atom db) basis (head snapshot)]
                       (when-not (= "empty" basis) (repo/tree-at snapshot (parse-uuid basis)))))]
     (changes db docs #(if (contains? docs %) (some? (docs %)) (contains? @tree %)))))
  ([db docs there?]
   (let [snapshot (atom db)
         basis (head snapshot)
         prior (read-definition snapshot basis)
         definition (if (contains? docs path)
                      (do (check (docs path) :managed) (submitted-definition (docs path)))
                      prior)
         named (fn [path f]
                 (try (f) (catch clojure.lang.ExceptionInfo e
                            (throw (ex-info (ex-message e) (merge {:path path} (ex-data e)) e)))))
         found (into {} (for [[p text] docs
                              :let [row (named p #(page-record definition p text))] :when row]
                          [p row]))
         paths (into {} (map (fn [[p [id]]] [id p])) found)
         installed? (d/entity db [:db/ident :simmis.row/id])
         before (when installed? (into #{} (keep #(typed-row db %)) (keys docs)))]
     (check (= (count paths) (count found)) :conflict)
     (when (and (empty? found) (empty? before) (= prior definition)
                (some #(= :File (:codom %)) (get-in definition [:schema :attrs])))
       (check-files! db (compile-definition definition) {} #{} {} there?))
     (when (or (seq found) (seq before) (not= prior definition))
       (check definition :no-schema)
       (let [plan (compile-definition definition)
             schema (when (not= prior definition) (:tx (prepare snapshot basis definition)))
             ids (:ids definition)
             aliases (set/map-invert ids)
             owned (set (vals (:bindings plan)))
             rows (into {} (for [[p [id record]] found]
                             [id (named p #(describe-record definition plan id record))]))
             gone (remove rows before)
             old? #(and installed? (some? (d/entity db [:simmis.row/id %])))
             types-of #(when (old? %) (set (keep aliases (:simmis.row/type (d/entity db [:simmis.row/id %])))))
             targets (fn [id]
                       (when (uuid? id)
                         (cond (rows id) (:types (rows id)) (some #{id} gone) #{} :else (types-of id))))
             fresh (into {} (map-indexed (fn [i id] [[:simmis.row/id id] (- (inc i))])) (remove old? (keys rows)))]
         (doseq [[id row] rows]
           (named (paths id) #(crm/validate-row! id row targets)))
         (check-files! db plan rows (set gone) paths there?)
         (doseq [id (concat gone (filter old? (keys rows)))
                 :let [lost (set/difference (types-of id) (or (:types (rows id)) #{}))] :when (seq lost)]
           (named (or (paths id) (path-of db id))
                  #(check-incoming! db definition plan id lost (not (rows id)) (into (set gone) (keys rows)))))
         (vec (concat
               (when schema [schema])
               (for [id gone] [:db.fn/retractEntity [:simmis.row/id id]])
               (mapcat (fn [[id row]]
                         (let [was (if (old? id) (saved-facts db owned id) #{})
                               now (row-facts definition plan row)
                               lookup [:simmis.row/id id]
                               ref (fresh lookup lookup)]
                           (into (if (old? id) [] [[:db/add ref :simmis.row/id id]])
                                 (for [[op facts] [[:db/retract (set/difference was now)]
                                                   [:db/add (set/difference now was)]]
                                       [attr value] facts]
                                   [op ref attr (fresh value value)]))))
                       rows))))))))
