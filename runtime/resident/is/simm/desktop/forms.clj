(ns is.simm.desktop.forms
  "Memory-local types for records and Markdown pages. Both the
   editor and MCP publish through the same Geschichte file writer. Each
   record pins the Memory revision from which it obtained its schema."
  (:require [clojure.string :as str]
            [jsonista.core :as json])
  (:import [com.fasterxml.jackson.core JsonParser$Feature]
           [com.fasterxml.jackson.databind DeserializationFeature]
           [java.nio.charset StandardCharsets]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(def ^:private mapper
  (doto (json/object-mapper)
    (.configure JsonParser$Feature/STRICT_DUPLICATE_DETECTION true)
    (.configure DeserializationFeature/FAIL_ON_TRAILING_TOKENS true)))

(defn parse-json [body]
  (check body :invalid)
  (try (json/read-value body mapper)
       (catch Exception _ (check false :invalid))))

(defn- payload [text]
  (let [[_ body] (re-matches #"(?s)\s*```json\r?\n(.*?)\r?\n```\s*" text)]
    (parse-json body)))

(defn- slug? [s]
  (and (string? s) (re-matches #"[a-z][a-z0-9-]{0,63}" s)))

(defn schema-path? [p]
  (and (string? p) (re-matches #"Types/[a-z][a-z0-9-]{0,63}\.md" p)))

(defn- uuid-text? [s]
  (and (string? s) (some-> (parse-uuid s) str (= s))))

(defn- line? [s n]
  (and (string? s) (<= (count s) n) (not (re-find #"[\p{Cntrl}]" s))
       (.canEncode (.newEncoder StandardCharsets/UTF_8) ^String s)))

(defn- label? [s]
  (and (line? s 100) (not (str/blank? s))))

(defn- field [m]
  (check (and (map? m) (every? #{"id" "label" "type" "required" "choices" "target" "many"} (keys m))) :invalid)
  (let [{:strs [id label type choices target]} m
        required (get m "required" false)
        many (get m "many" false)]
    (check (and (slug? id) (label? label) (boolean? required) (boolean? many)
                (or (= type "ref") (not (contains? m "target")))
                (or (= type "choice") (not (contains? m "choices")))
                (case type
                  ("text" "date" "integer" "boolean") true
                  "ref" (or (not (contains? m "target")) (schema-path? target))
                  "choice" (and (vector? choices) (<= 1 (count choices) 32)
                                (every? label? choices) (apply distinct? choices))
                  false))
           :invalid)
    (cond-> {:id id :label label :type type :required required :many many}
      choices (assoc :choices choices)
      target (assoc :target target))))

(defn schema
  "Validate a decoded, string-keyed JSON definition. Return the UI projection."
  [{:strs [title fields] :as m}]
  (check (and (map? m) (= #{"title" "fields"} (set (keys m))) (label? title)
              (vector? fields) (<= 1 (count fields) 32)) :invalid)
  (let [fields (mapv field fields)]
    (check (apply distinct? (map :id fields)) :invalid)
    {:title title :fields fields}))

(defn- scalar? [{:keys [type choices]} value]
  (case type
    "text" (line? value 2000)
    "choice" (some #{value} choices)
    "boolean" (boolean? value)
    "integer" (and (integer? value) (<= -9007199254740991 value 9007199254740991))
    "date" (and (string? value) (re-matches #"\d{4}-\d{2}-\d{2}" value)
                (try (java.time.LocalDate/parse value) true
                     (catch java.time.DateTimeException _ false)))
    "ref" (and (line? value 512) (not (str/blank? value)))
    false))

(defn items [field value]
  (cond (or (nil? value) (= "" value)) []
        (:many field) value
        :else [value]))

(defn validate! [{:keys [fields]} values]
  (check (and (map? values) (every? (set (map :id fields)) (keys values))) :invalid)
  (doseq [{:keys [id required many] :as field} fields]
    (let [v (get values id)
          xs (items field v)]
      (check (and (or (not (contains? values id))
                      (and (some? v) (or (not many) (vector? v))))
                  (vector? xs) (<= (count xs) 64)
                  (or (empty? xs) (apply distinct? xs))
                  (or (not required) (seq xs))
                  (every? #(and (scalar? field %) (not (and (string? %) (str/blank? %)))) xs))
             :invalid)))
  values)

(defn- page? [text] (and text (re-find #"^```simmis(?:\r?\n|$)" text)))

(defn- decode [path text]
  (if (str/starts-with? path "Records/")
    (do (check (uuid-text? (second (re-matches #"Records/([0-9a-f-]{36})\.md" path))) :invalid)
        [(payload text) nil])
    (when (page? text)
      (let [[_ json body] (re-matches #"(?s)```simmis\r?\n(.*?)\r?\n```(?:\r?\n(.*))?" text)]
        (check json :invalid)
        [(parse-json json) (or body "")]))))

(defn- compatible? [old current]
  ;; Only new optional properties may be picked up without migration.
  (let [before (into {} (map (juxt :id identity)) (:fields old))
        after (into {} (map (juxt :id identity)) (:fields current))]
    (and (= before (select-keys after (keys before)))
         (not-any? :required (vals (apply dissoc after (keys before)))))))

(defn project
  "Use :pinned for a read-only comparison at the exact declared schema.
   Normal document reads can pick up compatible optional fields."
  [path text revision source]
  (if (str/starts-with? path "Types/")
    (do (check (schema-path? path) :invalid)
        (assoc (schema (payload text)) :schema path :schema-revision revision :values {}))
    (when-let [[row body] (decode path text)]
      (let [{definition "schema" pinned "schema-revision" values "values"} row]
        (check (and (map? row) (= #{"schema" "schema-revision" "values"} (set (keys row)))
                    (schema-path? definition) (uuid-text? pinned)) :invalid)
        (let [original (source definition pinned)
              _ (check original :stale)
              shape (schema (payload original))
              current (when-not (= revision :pinned) (source definition revision))
              next-shape (when current (schema (payload current)))
              editable (and current (compatible? shape next-shape))]
          (cond-> (assoc (if editable next-shape shape)
                         :record path :schema definition
                         :schema-revision (if (and editable (not= original current)) revision pinned)
                         :stale? (not editable) :values (validate! shape values))
            body (assoc :body body)
            (nil? body) (assoc :id (subs path 8 44))))))))

(defn admit! [path text basis source]
  (let [{:keys [record schema stale? fields values] :as form} (project path text basis source)
        prior (when-let [previous (source path basis)] (project path previous basis source))]
    (when (:record prior)
      (check (= schema (:schema prior)) :conflict)
      (check (not (:stale? prior)) :stale))
    (when (and form (not record))
      (doseq [{:keys [target]} fields :when (and target (not= path target))]
        (check (source target basis) :invalid)))
    (when record
      (check (not stale?) :stale)
      (doseq [{:keys [id type target] :as field} fields :when (= "ref" type)
              ref (items field (get values id))]
        (let [other (source ref basis)]
          (check (and other (or (nil? target)
                                (let [linked (project ref other basis source)]
                                  (and (:record linked) (= target (:schema linked)))))) :invalid))))
    form))
