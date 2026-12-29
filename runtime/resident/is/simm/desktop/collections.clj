(ns is.simm.desktop.collections
  "Authorized Memory adapters. Only opaque IDs and display values cross the
   transport. A saved collection selects fields, never executable code."
  (:require [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]
            [datahike.api :as d]
            [geschichte.repo :as repo]
            [hasch.core :as hasch]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.schema.crm :as crm]
            [is.simm.schema.managed :as m]
            [is.simm.schema.value :as value]
            [is.simm.schema.writer :as writer]
            [jsonista.core :as json])
  (:import [com.fasterxml.jackson.core JsonParser$Feature]
           [com.fasterxml.jackson.databind DeserializationFeature]
           [java.nio.charset StandardCharsets]))

(defn- ensure! [value reason]
  (when-not value (throw (ex-info (name reason) {:reason reason})))
  value)

(def ^:private mapper
  (doto (json/object-mapper)
    (.configure JsonParser$Feature/STRICT_DUPLICATE_DETECTION true)
    (.configure DeserializationFeature/FAIL_ON_TRAILING_TOKENS true)))

(defn parse-json
  "Exactly one JSON value, without repeated keys."
  [text]
  (ensure! text :invalid)
  (try (json/read-value text mapper)
       (catch Exception _ (ensure! false :invalid))))

(defn- uuid [x]
  (ensure! (and (string? x) (= x (str (parse-uuid x))) (parse-uuid x)) :invalid))

(defn page-path?
  "Whether an ordinary page can be kept there, which can have types."
  [path]
  (boolean (and (string? path) (kg/markdown? path)
                (not (m/reserved? path)))))

(defn managed? [path]
  (and path (or (= path m/path) (m/record-id path) (m/view-path? path))))

(def starter
  (-> crm/schema
      (update :objects into [:matter :document :deadline])
      (update :attrs into
              [{:name :matter/title :dom :matter :codom :String :required true}
               {:name :matter/stage :dom :matter :codom :String}
               {:name :document/title :dom :document :codom :String :required true}
               {:name :deadline/title :dom :deadline :codom :String :required true}
               {:name :deadline/due :dom :deadline :codom :Date}])
      (update :attr-types conj :Date)
      (update :homs into
              [{:name :matter/client :dom :matter :codom :party :required true}
               {:name :document/matter :dom :document :codom :matter :required true}
               {:name :deadline/matter :dom :deadline :codom :matter :required true}])))

(defn- with-evidence
  "Additive vocabulary. Claims and external matches have their own identity
   and evidence. Neither changes the identity or fields of the subject."
  [{:keys [schema ids]} command]
  (let [roles [:evidence :claim :alignment]
        attrs [{:name :evidence/locator :dom :evidence :codom :String :required true}
               {:name :evidence/revision :dom :evidence :codom :String :required true}
               {:name :claim/statement :dom :claim :codom :String :required true}
               {:name :claim/status :dom :claim :codom :String :required true}
               {:name :claim/as-of :dom :claim :codom :String}
               {:name :alignment/iri :dom :alignment :codom :String :required true}]
        homs (into [{:name :claim/sources :dom :claim :codom :evidence :required true :cardinality :many}
                    {:name :claim/supersedes :dom :claim :codom :claim :cardinality :many}]
                   (for [t (:objects schema) :when (empty? (get-in schema [:requires t]))]
                     {:name (keyword "claim" (name t)) :dom :claim :codom t :cardinality :many}))
        keys* (concat roles (map :name attrs) (map :name homs))]
    (ensure! (and (not-any? ids keys*) (apply distinct? keys*)) :conflict)
    {:schema (-> schema (update :objects into roles) (update :attrs into attrs)
                 (update :homs into homs) (assoc-in [:requires :alignment] #{:claim}))
     :ids (into ids (for [k keys*] [k (hasch/uuid [::evidence command k])]))}))

(defn- label [k] (str/capitalize (str/replace (name k) "-" " ")))

(defn fields [{:keys [ids]} plan]
  (mapv (fn [{:keys [name dom codom required cardinality] :as f}]
          (cond-> {:id (str (ids name)) :key (subs (str name) 1) :role (clojure.core/name dom)
                   :label (or (:label f) (label name))
                   :many (= cardinality :many) :required (boolean required)
                   :kind (value/kind f)}
            (:choices f) (assoc :choices (:choices f))
            (ids codom) (assoc :target (clojure.core/name codom))))
        (:fields plan)))

(defn- title
  "What a record is called: its name or title, else its first required text,
   else the name of its page, else its type with the first required value, as in
   Agreement 2026."
  [entity {:keys [bindings fields]} path]
  (let [plain (filterv #(and (value/kinds (:codom %)) (not= :many (:cardinality %))) fields)
        required (filterv :required plain)
        saved #(get entity (bindings (:name %)))]
    (or (some saved (filter (comp #{"name" "title"} name :name) plain))
        (some saved (filter #(= :String (:codom %)) required))
        (when (and path (not (m/record-id path))) (str/replace (kg/basename path) #"(?i)\.(md|markdown)$" ""))
        (some #(when-some [v (saved %)] (str (label (:dom %)) " " (value/text v))) required)
        (str (:simmis.row/id entity)))))

(defn summary
  "`pages` finds where records are kept, see `m/path-of`."
  [e plan pages]
  (let [path (m/path-of pages (:simmis.row/id e))]
    {:id (str (:simmis.row/id e)) :title (title e plan path) :path path}))

(defn members "The rows that have a type, also through another one." [db type-id]
  (map #(d/entity db (:e %)) (d/datoms db :avet :simmis.row/type type-id)))

(defn- descriptor [snapshot rev path]
  (when (m/view-path? path)
    (let [bytes (ensure! (hidden/read-at snapshot (parse-uuid rev) path) :missing)]
      (edn/read-string (String. ^bytes bytes StandardCharsets/UTF_8)))))

(defn- cell [e plan pages aliases {:keys [id kind many]}]
  (let [v (get e (get (:bindings plan) (aliases (uuid id))))]
    (mapv #(if (= "ref" kind) (summary % plan pages) (value/text %))
          (cond (nil? v) [] many v :else [v]))))

(defn table [db pages definition plan fs view {:keys [as-type property equals after-path]}]
  (let [ids (:ids definition)
        aliases (set/map-invert ids)
        t (or (aliases (:role view)) (some #(when (= as-type (name %)) %) (keys (:memberships plan)))
              (when-not as-type (or (some #{:person} (get-in definition [:schema :objects]))
                                    (first (get-in definition [:schema :objects])))))
        types (ensure! (get-in plan [:memberships t]) :invalid)
        columns (filterv #(and (types (keyword (:role %)))
                               (or (nil? view) (contains? (:columns view) (uuid (:id %))))) fs)
        filter-id (or property (some-> (:filter view) str))
        filter-value (or equals (:equals view))
        _ (ensure! (and (= (some? filter-id) (some? filter-value))
                        (or (nil? filter-id) (some #(= filter-id (:id %)) columns))) :invalid)
        ;; People may write an amount as 12.5 or 12.50, and see yes or no.
        written (case (:kind (first (filter #(= filter-id (:id %)) columns)))
                  "decimal" #(or (value/parse :Decimal %) %)
                  "boolean" #(get {"yes" "true" "no" "false"} (str/lower-case %) %)
                  identity)
        same? #(= (some-> filter-value written) (if (map? %) (:id %) (written %)))
        ;; Domain IDs retain their order when replay allocates fresh local EIDs.
        start (when after-path (uuid after-path))
        rows (->> (if start
                    (take-while #(= :simmis.row/id (:a %))
                                (d/seek-datoms db :avet :simmis.row/id start))
                    (d/datoms db :avet :simmis.row/id))
                  (remove #(= start (:v %)))
                  (map #(d/entity db (:e %)))
                  (filter #(contains? (:simmis.row/type %) (ids t)))
                  (map (fn [e] (assoc (summary e plan pages) :cells
                                      (into {} (map (fn [f] [(:id f) (cell e plan pages aliases f)]) columns)))))
                  (filter #(or (nil? filter-id)
                               (some same? (get-in % [:cells filter-id]))))
                  (take 51) vec)]
    {:role (name t) :columns columns :rows (vec (take 50 rows))
     :next (when (> (count rows) 50) (:id (nth rows 49)))
     :property filter-id :equals filter-value}))

(defn- with-files
  "Offer files where the types that somebody edits have a property for one."
  [{:keys [roles fields] :as model} snapshot rev {:keys [editing-roles reference-search]}]
  (let [editing (some-> editing-roles (str/split #",") set)
        applicable (set (mapcat :includes (filter #(contains? editing (:id %)) roles)))
        needle (some-> reference-search str/lower-case)]
    (cond-> model
      (some #(and (= "file" (:kind %)) (applicable (:role %))) fields)
      (assoc :files (->> (keys (repo/tree-at snapshot (parse-uuid rev)))
                         (remove m/reserved?)
                         (filter #(or (nil? needle) (str/includes? (str/lower-case %) needle)))
                         sort (take 100) vec)))))

(defn editor-model [{:keys [ids schema] :as definition} plan db pages cmd]
  (let [fs (fields definition plan)
      roles (mapv (fn [t] {:id (name t) :label (label t)
                           :includes (mapv name (sort (get-in plan [:memberships t])))}) (:objects schema))
      editing (some-> (:editing-roles cmd) (str/split #",") set)
      applicable (set (mapcat :includes (filter #(contains? editing (:id %)) roles)))
      needle (some-> (:reference-search cmd) str/lower-case)
      options (into {} (for [target (distinct (keep :target (filter #(applicable (:role %)) fs)))]
                         [target (->> (members db (ids (keyword target)))
                                      (map #(summary % plan pages))
                                      (filter #(or (nil? needle) (str/includes? (str/lower-case (:title %)) needle)
                                                   (str/includes? (:id %) needle)))
                                      (take 101) vec)]))]
    {:roles roles :fields fs :options options}))

(defn display-record [definition id path {:keys [roles values body card]}]
  (let [aliases (set/map-invert (:ids definition))]
    {:card (mapv str card) :id (str id) :path path :body body
     :title (title (assoc values :simmis.row/id id) {:bindings (:ids definition)
                                                           :fields (get-in definition [:schema :attrs])}
                   path)
     :roles (mapv (comp name aliases) (sort roles))
     :values (into {} (for [[k v] values]
                        [(str k) (if (vector? v) (mapv value/text v) (value/text v))]))}))

(defn- preview [snapshot rev path]
  ;; A citation reads two blobs even at an old revision. Reference labels
  ;; and incoming edges belong to the full viewer.
  (let [id (ensure! (m/record-id path) :invalid)
        definition (ensure! (m/read-definition snapshot rev) :missing)
        plan (m/compile-definition definition)
        row (ensure! (m/read-record snapshot rev id definition) :missing)
        record (display-record definition id path row)
        selected (set (:card record))
        model (editor-model definition plan nil nil {})
        fs (filterv #(and (contains? (:values record) (:id %))
                          (or (empty? selected) (selected (:id %)))) (:fields model))]
    {:revision rev :path path
     :domain {:fields fs :roles (:roles model)
              :record (-> record (dissoc :body)
                          (update :values select-keys (map :id fs)))}}))

(defn graph-db [snapshot rev record?]
  ;; Resolve the publication transaction, never an intermediate file stage.
  ;; Historical table pagination relies on ordered AVET seek. Keep the
  ;; reconstruction oracle there until temporal seeks pass the page test.
  (cond (= rev (files/head snapshot)) @snapshot
        record? (m/visible snapshot rev (ensure! (kg/at @snapshot rev) :unavailable) false)
        :else (m/visible snapshot rev (:db (m/reconstruct snapshot rev)) true)))

(defn name-records
  "Label only generated paths in this admitted listing, using the same rows as
   a table at its revision. Never read a blob for each file in the tree."
  [snapshot {:keys [revision files] :as result}]
  (if (some #(m/record-id (:path %)) files)
    (let [plan (m/compile-definition (m/read-definition snapshot revision))
          db (graph-db snapshot revision true)]
      (assoc result :files
             (mapv (fn [{:keys [path] :as file}]
                     (if-let [e (when-let [id (m/record-id path)] (d/entity db [:simmis.row/id id]))]
                       (assoc file :title (title e plan path))
                       file)) files)))
    result))

(defn incoming [db pages definition plan id]
  (let [e (ensure! (d/entity db [:simmis.row/id id]) :missing)]
    (for [{k :name} (get-in definition [:schema :homs])
          datom (d/datoms db :avet ((:bindings plan) k) (:db/id e))
          :let [source (:simmis.row/id (d/entity db (:e datom)))]]
      {:field (label k) :property (subs (str k) 1)
       :field-id (str (get-in definition [:ids k])) :id (str source)
       :path (m/path-of pages source)})))

(defn naming-file
  "The first records that have this file as a property, in the current revision."
  [snapshot rev path]
  (when (= rev (files/head snapshot))
    (when-let [definition (m/read-definition snapshot rev)]
      (vec (take 100 (for [[id k file] (m/file-references @snapshot (m/compile-definition definition)) :when (= file path)]
                       {:field (label k) :path (m/path-of @snapshot id)}))))))

(defn browse [conn {:keys [revision path if-head] :as cmd}]
  (let [snapshot (atom @conn) head (files/head snapshot) rev (or revision head)]
    (cond
      (= (files/state snapshot) if-head) {:unchanged? true}
      (:compact cmd) {:revision rev :head head :document (preview snapshot rev path)}
      :else
      (let [{:keys [ids schema] :as definition} (ensure! (m/read-definition snapshot rev) :missing)
            plan (m/compile-definition definition)
            db (graph-db snapshot rev (m/record-id path))
            pages (m/graph snapshot rev)
            {:keys [fields] :as model} (with-files (editor-model definition plan db pages cmd) snapshot rev cmd)
            fs fields
            doc {:revision rev :path path}
            id (m/record-id path)
            aliases (set/map-invert ids)
            document
            (if id
              (let [source (ensure! (files/source snapshot path rev) :missing)
                    row (m/parse-record definition id source)
                    e (ensure! (d/entity db [:simmis.row/id id]) :missing)
                    sources (incoming db pages definition plan id)
                    refs (into {} (for [f fs :when (:target f)
                                        target (cell e plan pages aliases f)]
                                    [(:id target) target]))
                    record (assoc (display-record definition id path row) :references refs)]
                (assoc (merge doc (files/navigation snapshot rev path)) :incoming (mapv #(select-keys % [:field :path]) (take 100 sources)) :links (files/links snapshot rev path)
                       :record-source source :domain (assoc model :record record)))
              (assoc doc :domain (assoc model :table (table db pages definition plan fs (descriptor snapshot rev path) cmd))))]
        (merge (files/history snapshot)
               {:revision rev :head head :document document :backlinks (files/backlinks snapshot rev path)
                :files (mapv (fn [p] {:path p}) (filter (set (keys (hidden/tree-at snapshot (parse-uuid rev))))
                                                      (files/link-targets (:links document))))})))))

(defn page-model
  "What a form needs to show and change the types of an ordinary page."
  [snapshot rev path cmd]
  (if-let [definition (when (page-path? path) (m/read-definition snapshot rev))]
    (let [[id row] (m/record-at snapshot rev definition path)
          plan (m/compile-definition definition)
          pages (m/graph snapshot rev)
          db (graph-db snapshot rev true)
          model (with-files (editor-model definition plan db pages cmd) snapshot rev cmd)
          entity (when id (d/entity db [:simmis.row/id id]))
          aliases (set/map-invert (:ids definition))]
      (cond-> model
        id (assoc :record (-> (display-record definition id path row)
                              (dissoc :body)
                              (assoc :references (into {} (for [f (:fields model) :when (and entity (:target f))
                                                                target (cell entity plan pages aliases f)]
                                                            [(:id target) target])))))
        entity (assoc :incoming (vec (take 100 (incoming db pages definition plan id))))))
    (when (page-path? path) {:roles [] :fields [] :options {}})))

(defn decode-record [definition raw]
  (let [{:strs [roles values body]} raw
        _ (ensure! (and (= #{"roles" "values" "body"} (set (keys raw))) (vector? roles)
                        (every? string? roles) (map? values) (string? body)) :invalid)
        fs (fields definition (m/compile-definition definition))
        by-id (into {} (map (juxt :id identity) fs))
        by-role (into {} (for [t (get-in definition [:schema :objects])] [(name t) ((:ids definition) t)]))]
    {:roles (set (map #(ensure! (by-role %) :invalid) roles)) :body body
     :values (into {} (for [[k v] values
                            :let [{:keys [kind many]} (ensure! (by-id k) :invalid)
                                  parse (fn [x]
                                          ;; Tools may send numbers and yes/no as such.
                                          (let [x (cond-> x (and (or (boolean? x) (number? x))
                                                                 (#{"integer" "decimal" "boolean"} kind)) str)]
                                            (if (= "ref" kind)
                                              (uuid x)
                                              (let [v (value/parse (if (= "choice" kind) :String (value/by-kind kind)) x)]
                                                (ensure! (some? v) :invalid)
                                                v))))]]
                        [(uuid k) (if many (do (ensure! (vector? v) :invalid) (mapv parse v)) (parse v))]))}))

(defn parse-record [definition text]
  (decode-record definition (parse-json text)))

(def ^:private no-types
  {:schema {:name :Memory :objects [] :requires {} :attrs [] :homs [] :attr-types [] :equations []} :ids {}})

(defn- extend-definition [{:keys [ids schema] :as prior}
                          {:keys [as-type property kind target choices command]}]
  (let [role! (fn [s] (ensure! (some #(when (= (name %) s) %) (:objects schema)) :invalid))
        ;; A type can also stand for itself.
        parent (when (or as-type (not= kind "type")) (role! as-type))
        _ (ensure! (and (string? property) (re-matches #"[a-z][a-z0-9-]{0,63}" property)
                        (= (= "ref" kind) (some? target))
                        (= (= "choice" kind) (some? choices))) :invalid)
        k (if (= kind "type") (keyword property) (keyword as-type property))
        add-field (fn [section field]
                    (update schema section conj (merge {:name k :dom parent} field)))
        add-value (fn [codom field]
                    (cond-> (add-field :attrs (assoc field :codom codom))
                      (not-any? #{codom} (:attr-types schema)) (update :attr-types conj codom)))
        more-choices (fn [attrs]
                       (mapv (fn [field]
                               (if (= k (:name field))
                                 (update field :choices #(vec (distinct (into % choices))))
                                 field)) attrs))]
    (if (and choices (some #(and (= k (:name %)) (:choices %)) (:attrs schema)))
      ;; Naming a choice property again only adds choices. None goes away.
      (assoc prior :schema (update schema :attrs more-choices))
      (do (ensure! (not (contains? ids k)) :conflict)
          (assoc prior :ids (assoc ids k (hasch/uuid [::extension command k]))
                 :schema (case kind
                           "type" (cond-> (update schema :objects conj k) parent (assoc-in [:requires k] #{parent}))
                           "ref" (add-field :homs {:codom (role! target)})
                           "choice" (add-value :String {:choices (vec choices)})
                           (add-value (ensure! (value/by-kind kind) :invalid) {})))))))

(defn write!
  "Called inside the desktop's current membership fence. Route and generation
   participate in the same receipt fingerprint as normal file edits."
  [conn actor {:keys [op command basis path text as-type property equals] :as cmd}]
  (let [commit (select-keys cmd [:room :memory :generation :command :basis])
        install! #(writer/install! conn actor commit %)
        snapshot (atom @conn)
        prior (m/read-definition snapshot basis)]
    (case op
      :install-crm
      (do (ensure! (and (= path m/path) (nil? prior)) :conflict)
          (install! {:schema starter
                     :ids (into {} (for [k (concat (:objects starter)
                                                   (map :name (concat (:attrs starter) (:homs starter))))]
                                     [k (hasch/uuid [::starter command k])]))}))
      :install-evidence
      (do (ensure! (= path m/path) :invalid)
          (install! (with-evidence (ensure! prior :no-schema) command)))
      :extend-crm
      (do (ensure! (= path m/path) :invalid)
          (install! (extend-definition (or prior no-types) cmd)))
      :save-entity
      (let [payload (parse-json text)
            _ (ensure! (or (m/record-id path) (page-path? path)) :invalid)
            keep? (not (contains? payload "body"))
            _ (ensure! (or (not keep?) (not (m/record-id path))) :invalid)
            record (decode-record (ensure! prior :missing) (merge {"body" ""} (dissoc payload "card")))
            card (if (contains? payload "card")
                   (do (ensure! (vector? (payload "card")) :invalid-card)
                       (mapv uuid (payload "card")))
                   (:card (second (m/record-at snapshot basis prior path))))]
        (writer/save-page! conn actor (assoc commit :path path)
                           (cond-> record keep? (dissoc :body) (seq card) (assoc :card card))))
      :save-collection
      (let [_ (ensure! (and prior (m/view-path? path)) :invalid)
            role (some #(when (= as-type (name %)) %) (get-in prior [:schema :objects]))
            _ (ensure! role :invalid)
            plan (m/compile-definition prior)
            columns (set (map (comp (:ids prior) :name) (:fields (crm/describe plan #{role}))))
            view {:role ((:ids prior) role) :columns columns
                  :filter (when property (uuid property)) :equals equals}]
        (ensure! (and (= (some? property) (some? equals))
                      (or (nil? property) (columns (:filter view)))) :invalid)
        (files/commit-source! conn actor
                              (assoc cmd :text (m/source-text view))
                              (fn [snap]
                                (ensure! (nil? (get (repo/tree-at snap (parse-uuid basis)) path)) :conflict)))))))
