(ns is.simm.desktop.forms
  "A small, data-only convention for project types and records. Both the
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

(defn- payload [text]
  ;; No EDN reader, template evaluation, HTML or schema-supplied callbacks.
  (let [[_ body] (re-matches #"(?s)\s*```json\r?\n(.*?)\r?\n```\s*" text)]
    (check body :invalid)
    (try (json/read-value body mapper)
         (catch Exception _ (check false :invalid)))))

(defn- slug? [s]
  (and (string? s) (re-matches #"[a-z][a-z0-9-]{0,63}" s)))

(defn- schema-path? [p]
  (and (string? p) (re-matches #"Types/[a-z][a-z0-9-]{0,63}\.md" p)))

(defn- uuid-text? [s]
  (and (string? s) (some-> (parse-uuid s) str (= s))))

(defn- line? [s n]
  (and (string? s) (<= (count s) n) (not (re-find #"[\p{Cntrl}]" s))
       (.canEncode (.newEncoder StandardCharsets/UTF_8) ^String s)))

(defn- label? [s]
  (and (line? s 100) (not (str/blank? s))))

(defn- field [m]
  (check (and (map? m) (every? #{"id" "label" "type" "required" "choices"} (keys m))) :invalid)
  (let [{:strs [id label type choices]} m
        required (get m "required" false)]
    (check (and (slug? id) (label? label) (boolean? required)
                (case type
                  "text" (not (contains? m "choices"))
                  "choice" (and (vector? choices) (<= 1 (count choices) 32)
                                (every? label? choices) (apply distinct? choices))
                  false))
           :invalid)
    {:id id :label label :type type :required required :choices choices}))

(defn schema
  "Validate a decoded, string-keyed JSON definition. Return the UI projection."
  [{:strs [title fields] :as m}]
  (check (and (map? m) (= #{"title" "fields"} (set (keys m))) (label? title)
              (vector? fields) (<= 1 (count fields) 32)) :invalid)
  (let [fields (mapv field fields)]
    (check (apply distinct? (map :id fields)) :invalid)
    {:title title :fields fields}))

(defn validate!
  "Validate all fields together. Reject rather than discard unknown keys."
  [{:keys [fields]} values]
  (check (and (map? values) (every? (set (map :id fields)) (keys values))) :invalid)
  (doseq [{:keys [id required choices]} fields]
    (let [v (get values id "")]
      (check (and (line? v 2000) (or (not required) (not (str/blank? v)))
                  (or (nil? choices) (= "" v) (some #{v} choices))) :invalid)))
  values)

(defn project
  "Read old records against the exact schema that authored them. Expose
   changed schemas as read-only until an explicit migration is available."
  [path text revision source]
  (cond
    (str/starts-with? path "Types/")
    (do (check (schema-path? path) :invalid)
        (assoc (schema (payload text)) :schema path :schema-revision revision :values {}))

    (str/starts-with? path "Records/")
    (let [[_ id] (re-matches #"Records/([0-9a-f-]{36})\.md" path)
          {definition "schema" pinned "schema-revision" values "values" :as row} (payload text)]
      (check (and (uuid-text? id) (map? row)
                  (= #{"schema" "schema-revision" "values"} (set (keys row)))
                  (schema-path? definition) (uuid-text? pinned)) :invalid)
      (let [original (source definition pinned)
            _ (check original :stale)
            shape (schema (payload original))]
        (assoc shape :record path :id id :schema definition :schema-revision pinned
               :stale? (not= original (source definition revision))
               :values (validate! shape values))))))

(defn admit! [path text basis source]
  (when-let [{:keys [record schema stale?]} (project path text basis source)]
    (when record
      (check (not stale?) :stale)
      (when-let [previous (source path basis)]
        (let [prior (payload previous)]
          (check (= schema (get prior "schema")) :conflict)
          ;; A generic Markdown edit cannot silently migrate a record.
          (check (= (source schema (get prior "schema-revision")) (source schema basis)) :stale))))))
