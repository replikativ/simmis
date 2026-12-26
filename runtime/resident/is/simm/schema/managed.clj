(ns is.simm.schema.managed
  "Host adapter for a single versioned vocabulary per Memory.
   The host supplies the connection, actor and policy fence. Room code sees
   only the scoped operations."
  (:require [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.walk :as walk]
            [datahike.api :as d]
            [datahike.db :as db]
            [geschichte.repo :as repo]
            [is.simm.desktop.files :as files]
            [is.simm.schema.crm :as crm]
            [is.simm.schema.page :as page]
            [is.simm.schema.value :as value]
            [katzen.acset.datahike :as kd])
  (:import [java.nio.charset StandardCharsets]))

(def path "Schema/managed.edn")

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn read-definition [snapshot basis]
  (when-not (= "empty" basis)
    (let [revision (parse-uuid basis)]
      (check (and revision (repo/commit-by-id snapshot revision)) :missing)
      (when-let [raw (repo/read-at snapshot revision path)]
        (edn/read-string (String. ^bytes raw StandardCharsets/UTF_8))))))

(defn- key? [k]
  (and (keyword? k) (re-matches #"[a-z][a-z0-9-]{0,63}" (name k))))

(defn- validate! [{:keys [objects attrs homs requires attr-types equations] :as s}]
  ;; Restrict this pilot to the vocabulary understood by both bindings.
  (check (and (= #{:name :objects :requires :attrs :homs :attr-types :equations} (set (keys s)))
              (simple-keyword? (:name s)) (vector? objects) (<= 1 (count objects) 32)
              (every? #(and (simple-keyword? %) (key? %)) objects)
              (map? requires) (every? set? (vals requires))
              (vector? attrs) (vector? homs) (<= (+ (count attrs) (count homs)) 128)
              (= [] equations) (vector? attr-types) (every? value/kinds attr-types))
         :invalid)
  (doseq [{:keys [name required label] :as field} (concat attrs homs)]
    (check (and (every? #{:name :dom :codom :required :label :cardinality :choices} (keys field))
                (qualified-keyword? name) (key? name)
                (re-matches #"[a-z][a-z0-9-]{0,63}" (namespace name))
                (or (nil? required) (boolean? required))
                (or (nil? label) (and (string? label) (<= 1 (count label) 100))))
           :invalid)))

(defn- names-of [{:keys [objects attrs homs]}]
  (into (set objects) (map :name) (concat attrs homs)))

(defn compile-definition [{:keys [schema ids]}]
  (validate! schema)
  (check (and (= (names-of schema) (set (keys ids)))
              (every? uuid? (vals ids)) (apply distinct? (vals ids))) :invalid-identity)
  (crm/plan schema #(keyword "simmis.property" (str "p-" (ids %)))))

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

(defn- prepare [snapshot basis definition]
  (let [old (read-definition snapshot basis)
        before (when old (compile-definition old))
        next-plan (compile-definition definition)
        owned (set (vals (:bindings before)))]
    (when old (compatible! old before next-plan definition))
    {:columns (installation-tx @snapshot (:native next-plan) owned (nil? old))
     :tx [:db.fn/call installation-tx (:native next-plan) owned (nil? old)]}))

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
  ;; Historical files may still use retired aliases or the old encoding.
  (check (string? text) :invalid-record)
  (let [record (checked-record (page/decode definition id text))]
    (check (= text (page/encode definition id record)) :invalid-record)
    record))

(defn parse-record [definition id text]
  ;; Archived revisions retain their original bytes. Never rewrite on read.
  (if-let [[_ fields body] (and (string? text)
                                (re-matches #"(?s)```simmis-record\n(.*?)\n```\n(.*)" text))]
    (let [data (edn/read-string fields)]
      (check (and (map? data) (not (contains? data :body)) (= fields (source-text data))) :invalid-record)
      (checked-record (assoc data :body body)))
    (checked-record (page/decode definition id text))))

(defn read-record
  ([snapshot revision id]
   (read-record snapshot revision id (read-definition snapshot revision)))
  ([snapshot revision id definition]
   (when-let [raw (repo/read-at snapshot (parse-uuid revision) (record-path id))]
     (parse-record definition id (String. ^bytes raw StandardCharsets/UTF_8)))))

(defn- records [snapshot revision definition]
  (into {}
        (for [p (keys (repo/tree-at snapshot (parse-uuid revision)))
              :when (.startsWith ^String p "Entities/")]
          (let [id (record-id p)]
            (check id :invalid-record)
            [id (read-record snapshot revision id definition)]))))

(defn- decoded [definition plan rows]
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

(defn- replacement [definition plan id prior row fresh]
  (let [before (row-facts definition plan prior)
        after (row-facts definition plan row)
        lookup [:simmis.row/id id]
        ref (fresh lookup lookup)]
    (into (if prior [] [[:db/add ref :simmis.row/id id]])
          (for [[op facts] [[:db/retract (set/difference before after)]
                            [:db/add (set/difference after before)]]
                [attr value] facts]
            [op ref attr (fresh value value)]))))

(defn- model-at [snapshot revision]
  (let [definition (read-definition snapshot revision)]
    (check definition :no-schema)
    (assoc (logical definition (records snapshot revision definition))
           :definition definition :basis revision)))

(defn describe-record [definition plan id record]
  (let [{:keys [roles values]} (get (decoded definition plan {id record}) id)]
    (assoc (crm/describe plan roles) :values values)))

(defn adoption-tx
  "Validate the final managed graph as a whole, including inbound references.
   Only emit changed rows. Resolve new references via transaction-local IDs,
   never via physical entity IDs from the fork."
  [parent basis child revision paths]
  (let [install? (contains? paths path)
        changed (filter #(.startsWith ^String % "Entities/") paths)]
    (when (or install? (seq changed))
      (let [{:keys [definition plan world]} (model-at child revision)
            schema (when install? (:tx (prepare parent basis definition)))
            installed? (d/entity @parent [:db/ident :simmis.row/id])
            rows (for [p changed
                       :let [id (record-id p)
                             _ (check (world id) :invalid-record)
                             prior (when-not (= "empty" basis) (read-record parent basis id))
                             entity (when installed? (d/entity @parent [:simmis.row/id id]))
                             _ (check (= (some? prior) (some? entity)) :binding-missing)]]
                   [id (when prior (describe-record definition plan id prior))])
            fresh (into {} (map-indexed (fn [i [id]] [[:simmis.row/id id] (- (inc i))])
                                        (remove second rows)))]
        (into (if schema [schema] [])
              (mapcat (fn [[id prior]] (replacement definition plan id prior (world id) fresh)))
              rows)))))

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

(defn record-changes
  "Validate a bounded batch against the destination, including references
   between new records and unchanged incoming references. No fork EIDs."
  [snapshot basis records]
  (let [definition (read-definition snapshot basis)
        _ (check definition :no-schema)
        aliases (set/map-invert (:ids definition))
        plan (compile-definition definition)
        db @snapshot
        describe (partial describe-record definition plan)
        rows (into {} (for [[id record] records] [id (describe id record)]))
        prior (into {} (for [id (keys rows)
                             :let [old (read-record snapshot basis id definition)
                                   entity (d/entity db [:simmis.row/id id])]]
                         (do (check (= (some? old) (some? entity)) :binding-missing)
                             [id (when old (describe id old))])))
        fresh (into {} (map-indexed (fn [i id] [[:simmis.row/id id] (- (inc i))])
                                    (remove prior (keys rows))))
        targets (fn [id]
                  (when (uuid? id)
                    (or (:types (rows id))
                        (set (map aliases (:simmis.row/type (d/entity db [:simmis.row/id id])))))))]
    (doseq [[id row] rows]
      (crm/validate-row! id row targets)
      (doseq [{:keys [name codom]} (get-in definition [:schema :homs])
              :when (and (contains? (:types (prior id)) codom) (not (contains? (:types row) codom)))
              edge (d/datoms db :avet ((:bindings plan) name) (:db/id (d/entity db [:simmis.row/id id])))]
        (check (contains? rows (:simmis.row/id (d/entity db (:e edge)))) :invalid-value)))
    (into [] (mapcat (fn [[id row]] (replacement definition plan id (prior id) row fresh))) rows)))

(defn- write-record! [conn actor route command basis id record]
  (let [definition (read-definition (atom @conn) basis)]
    (files/commit-source!
     conn actor (merge route {:command command :basis basis :path (record-path id)
                              :text (record-text definition id record)})
     (fn [snapshot] (constantly (record-changes snapshot basis {id record}))))))

(defn operations
  "Bind one Memory. with-access runs the thunk under the host's current
   access fence, including on receipt retries. Never give SCI the connection."
  ([conn actor with-access] (operations conn actor with-access {}))
  ([conn actor with-access route]
   (let [route (select-keys route [:room :memory :generation])]
    {:save-record!
   (fn [command basis id record]
     (with-access :edit #(write-record! conn actor route command basis id record)))
   :record
   (fn [revision id]
     (with-access :read
       (fn []
         (let [snapshot (atom @conn)
               basis (or revision (files/head snapshot))
               definition (read-definition snapshot basis)
               row (when definition (read-record snapshot basis id definition))]
           (check row :missing)
           (let [plan (compile-definition definition)
                 asserted (get-in (decoded definition plan {id row}) [id :roles])]
             {:basis basis :record row :types (:types (crm/describe plan asserted))})))))
   :discover
   (fn [revision]
     (with-access :read
       (fn []
         (let [snapshot (atom @conn)
               basis (or revision (files/head snapshot))
               definition (read-definition snapshot basis)]
           (cond-> {:basis basis :definition definition}
             definition (assoc :memberships (:memberships (compile-definition definition))))))))
   :preview
   (fn [schema renames]
     (with-access :read
       (fn []
         (let [snapshot (atom @conn)
               basis (files/head snapshot)
               previous (:ids (read-definition snapshot basis))
               _ (validate! schema)
               names (names-of schema)
               _ (check (and (map? renames) (every? names (keys renames))
                             (every? #(contains? previous %) (vals renames))) :invalid-rename)
               ids (into {} (for [k names]
                              [k (or (get previous (get renames k k)) (random-uuid))]))
               definition {:schema schema :ids ids}]
           {:basis basis :definition definition
            :columns (mapv :db/ident (:columns (prepare snapshot basis definition)))}))))
   :install!
   (fn [command {:keys [basis definition]}]
     (with-access :install
       (fn []
         (check (= #{:schema :ids} (set (keys definition))) :invalid)
         (files/commit-source!
          conn actor (merge route {:command command :path path :basis basis :text (source-text definition)})
          (fn [snapshot]
            (let [{:keys [tx]} (prepare snapshot basis definition)]
              (fn [_] [tx])))))))})))
