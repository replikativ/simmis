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
            [is.simm.schema.crm :as crm]
            [is.simm.schema.managed :as m]
            [is.simm.desktop.forms :as forms])
  (:import [java.nio.charset StandardCharsets]))

(defn- ensure! [value reason]
  (when-not value (throw (ex-info (name reason) {:reason reason})))
  value)

(defn- uuid [x]
  (ensure! (and (string? x) (= x (str (parse-uuid x))) (parse-uuid x)) :invalid))

(defn- entity-id [path]
  (some-> (second (re-matches #"Entities/([0-9a-f-]{36})\.md" path)) uuid))

(defn- collection? [path]
  (boolean (re-matches #"Collections/[a-zA-Z0-9][a-zA-Z0-9 _-]{0,79}\.edn" path)))

(defn managed? [path]
  (and path (or (= path m/path) (entity-id path) (collection? path))))

(def starter
  (-> crm/schema
      (update :objects into [:matter :document :deadline])
      (update :attrs into
              [{:name :matter/title :dom :matter :codom :String :required true}
               {:name :matter/stage :dom :matter :codom :String}
               {:name :document/title :dom :document :codom :String :required true}
               {:name :deadline/title :dom :deadline :codom :String :required true}
               {:name :deadline/due :dom :deadline :codom :String}])
      (update :homs into
              [{:name :matter/client :dom :matter :codom :party :required true}
               {:name :document/matter :dom :document :codom :matter :required true}
               {:name :deadline/matter :dom :deadline :codom :matter :required true}])))

(defn- label [k] (str/capitalize (str/replace (name k) "-" " ")))

(defn- fields [{:keys [ids]} plan]
  (mapv (fn [{:keys [name dom codom required cardinality] :as f}]
          (cond-> {:id (str (ids name)) :role (clojure.core/name dom)
                   :label (or (:label f) (label name))
                   :many (= cardinality :many) :required (boolean required)
                   :kind (case codom :String "text" :Long "integer" "ref")}
            (ids codom) (assoc :target (clojure.core/name codom))))
        (:fields plan)))

(defn- title [entity plan]
  (or (some #(get entity ((:bindings plan) %))
            [:party/name :matter/title :document/title :deadline/title])
      (when-let [y (get entity (get-in plan [:bindings :agreement/year]))] (str "Agreement " y))
      (str (:simmis.row/id entity))))

(defn- summary [e plan]
  {:id (str (:simmis.row/id e)) :title (title e plan)})

(defn- members [db type-id]
  (map #(d/entity db (:e %)) (d/datoms db :avet :simmis.row/type type-id)))

(defn- descriptor [snapshot rev path]
  (when (collection? path)
    (let [bytes (ensure! (repo/read-at snapshot (parse-uuid rev) path) :missing)]
      (edn/read-string (String. ^bytes bytes StandardCharsets/UTF_8)))))

(defn- cell [e plan aliases {:keys [id kind many]}]
  (let [v (get e (get (:bindings plan) (aliases (uuid id))))]
    (mapv #(if (= "ref" kind) (summary % plan) (str %))
          (cond (nil? v) [] many v :else [v]))))

(defn- table [db definition plan fs view {:keys [as-type property equals after-path]}]
  (let [ids (:ids definition)
        aliases (set/map-invert ids)
        t (or (aliases (:role view)) (some #(when (= as-type (name %)) %) (keys (:memberships plan)))
              (when-not as-type :person))
        types (ensure! (get-in plan [:memberships t]) :invalid)
        columns (filterv #(and (types (keyword (:role %)))
                               (or (nil? view) (contains? (:columns view) (uuid (:id %))))) fs)
        filter-id (or property (some-> (:filter view) str))
        filter-value (or equals (:equals view))
        _ (ensure! (and (= (some? filter-id) (some? filter-value))
                        (or (nil? filter-id) (some #(= filter-id (:id %)) columns))) :invalid)
        ;; Domain IDs retain their order when replay allocates fresh local EIDs.
        start (when after-path (uuid after-path))
        rows (->> (if start
                    (take-while #(= :simmis.row/id (:a %))
                                (d/seek-datoms db :avet :simmis.row/id start))
                    (d/datoms db :avet :simmis.row/id))
                  (remove #(= start (:v %)))
                  (map #(d/entity db (:e %)))
                  (filter #(contains? (:simmis.row/type %) (ids t)))
                  (map (fn [e] (assoc (summary e plan) :cells
                                      (into {} (map (fn [f] [(:id f) (cell e plan aliases f)]) columns)))))
                  (filter #(or (nil? filter-id)
                               (some (fn [v] (= filter-value (if (map? v) (:id v) v)))
                                     (get-in % [:cells filter-id]))))
                  (take 51) vec)]
    {:role (name t) :columns columns :rows (vec (take 50 rows))
     :next (when (> (count rows) 50) (:id (nth rows 49)))
     :property filter-id :equals filter-value}))

(defn editor-model [{:keys [ids schema] :as definition} plan db cmd]
  (let [fs (fields definition plan)
      roles (mapv (fn [t] {:id (name t) :label (label t)
                           :includes (mapv name (sort (get-in plan [:memberships t])))}) (:objects schema))
      editing (some-> (:editing-roles cmd) (str/split #",") set)
      applicable (set (mapcat :includes (filter #(contains? editing (:id %)) roles)))
      needle (some-> (:reference-search cmd) str/lower-case)
      options (into {} (for [target (distinct (keep :target (filter #(applicable (:role %)) fs)))]
                         [target (->> (members db (ids (keyword target)))
                                      (map #(summary % plan))
                                      (filter #(or (nil? needle) (str/includes? (str/lower-case (:title %)) needle)
                                                   (str/includes? (:id %) needle)))
                                      (take 101) vec)]))]
    {:roles roles :fields fs :options options}))

(defn browse [conn {:keys [revision path if-head] :as cmd}]
  (let [snapshot (atom @conn) head (files/head snapshot) rev (or revision head)]
    (if (= head if-head)
      {:unchanged? true}
      (let [{:keys [ids schema] :as definition} (ensure! (m/read-definition snapshot rev) :missing)
            plan (m/compile-definition definition)
            db (if (= rev head) @snapshot (:db (m/reconstruct snapshot rev)))
            {:keys [fields] :as model} (editor-model definition plan db cmd)
            fs fields
            doc {:revision rev :path path}
            id (entity-id path)
            aliases (set/map-invert ids)
            document
            (if id
              (let [{:keys [roles values body]} (ensure! (m/read-record snapshot rev id) :missing)
                    e (ensure! (d/entity db [:simmis.row/id id]) :missing)
                    incoming (for [{:keys [name]} (:homs schema)
                                   datom (d/datoms db :avet ((:bindings plan) name) (:db/id e))]
                               {:field (label name) :path (m/record-path (:simmis.row/id (d/entity db (:e datom))))})
                    refs (into {} (for [f fs :when (:target f)
                                        target (cell e plan aliases f)]
                                    [(:id target) target]))
                    record {:references refs :id (str id) :title (title e plan) :body body
                            :roles (mapv (comp name aliases) (sort roles))
                            :values (into {} (for [[k v] values]
                                               [(str k) (if (vector? v) (mapv str v) (str v))]))}]
                (assoc (merge doc (files/navigation snapshot rev path)) :incoming (vec (take 100 incoming)) :links (files/links snapshot rev path)
                       :domain (assoc model :record record)))
              (assoc doc :domain (assoc model :table (table db definition plan fs (descriptor snapshot rev path) cmd))))]
        (merge (files/history snapshot)
               {:revision rev :head head :document document :backlinks (files/backlinks snapshot rev path)
                :files (mapv (fn [p] {:path p}) (filter (set (keys (repo/tree-at snapshot (parse-uuid rev))))
                                                      (files/link-targets (:links document))))})))))

(defn parse-record [definition text]
  (let [{:strs [roles values body] :as raw} (forms/parse-json text)
        _ (ensure! (and (= #{"roles" "values" "body"} (set (keys raw))) (vector? roles)
                        (every? string? roles) (map? values) (string? body)) :invalid)
        fs (fields definition (m/compile-definition definition))
        by-id (into {} (map (juxt :id identity) fs))
        by-role (into {} (for [t (get-in definition [:schema :objects])] [(name t) ((:ids definition) t)]))]
    {:roles (set (map #(ensure! (by-role %) :invalid) roles)) :body body
     :values (into {} (for [[k v] values
                            :let [{:keys [kind many]} (ensure! (by-id k) :invalid)
                                  parse (fn [x] (ensure! (string? x) :invalid)
                                          (case kind "integer" (ensure! (parse-long x) :invalid)
                                                "ref" (uuid x) x))]]
                        [(uuid k) (if many (do (ensure! (vector? v) :invalid) (mapv parse v)) (parse v))]))}))

(defn- extend-definition [{:keys [ids schema] :as prior}
                          {:keys [as-type property kind target command]}]
  (let [role! (fn [s] (ensure! (some #(when (= (name %) s) %) (:objects schema)) :invalid))
        parent (role! as-type)
        _ (ensure! (and (string? property) (re-matches #"[a-z][a-z0-9-]{0,63}" property)
                        (= (= "ref" kind) (some? target))) :invalid)
        k (if (= kind "role") (keyword property) (keyword as-type property))
        _ (ensure! (not (contains? ids k)) :conflict)
        add-field (fn [section codom]
                    (update schema section conj {:name k :dom parent :codom codom}))]
    (assoc prior :ids (assoc ids k (hasch/uuid [::extension command k]))
           :schema (case kind
                     "role" (-> schema (update :objects conj k) (assoc-in [:requires k] #{parent}))
                     "text" (add-field :attrs :String)
                     "integer" (add-field :attrs :Long)
                     "ref" (add-field :homs (role! target))
                     (ensure! false :invalid)))))

(defn write!
  "Called inside the desktop's current membership fence. Route and generation
   participate in the same receipt fingerprint as normal file edits."
  [conn actor {:keys [op command basis path text as-type property equals] :as cmd}]
  (let [ops (m/operations conn actor (fn [_ f] (f)) cmd)
        snapshot (atom @conn)
        prior (m/read-definition snapshot basis)]
    (case op
      :install-crm
      (do (ensure! (and (= path m/path) (nil? prior)) :conflict)
          ((:install! ops) command
           {:basis basis :definition
            {:schema starter :ids (into {} (for [k (concat (:objects starter)
                                                            (map :name (concat (:attrs starter) (:homs starter))))]
                                             [k (hasch/uuid [::starter command k])]))}}))
      :extend-crm
      (do (ensure! (= path m/path) :invalid)
          ((:install! ops) command
           {:basis basis :definition (extend-definition (ensure! prior :missing) cmd)}))
      :save-entity
      ((:save-record! ops) command basis (ensure! (entity-id path) :invalid)
       (parse-record (ensure! prior :missing) text))
      :save-collection
      (let [_ (ensure! (and prior (collection? path)) :invalid)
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
                                (ensure! (nil? (get (repo/tree-at snap (parse-uuid basis)) path)) :conflict)
                                (constantly [])))))))
