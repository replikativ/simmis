(ns is.simm.desktop.wiki
  "Named record operations over one authorized Memory cut. Preparing an
   edit is pure. The caller owns the fork and proposal lifecycle."
  (:require [clojure.set :as set]
            [is.simm.desktop.collections :as collections]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.forms :as forms]
            [is.simm.schema.managed :as m]
            [is.simm.schema.value :as value]
            [jsonista.core :as json]
            [lesart.markdown.syntax :as md]))

(defn- check [v reason]
  (when-not v (throw (ex-info (name reason) {:reason reason})))
  v)

(defn- field-name [k] (subs (str k) 1))

(defn proposal
  "Build :propose-file arguments from a route, reviewed cut and edit.
   The supplied command is also the stable identity of a new page.
   Keep the returned request for retries."
  [route {:keys [revision path]} command edit]
  (let [id (check (parse-uuid command) :invalid)
        name-of #(if (keyword? %) (field-name %) %)
        wire (cond-> edit
               (:set edit) (update :set update-keys name-of)
               (:clear edit) (update :clear #(mapv name-of %))
               (:roles edit) (update :roles #(mapv name-of (sort %)))
               (:card edit) (update :card #(mapv name-of %)))]
    (merge (select-keys route [:room :memory :generation])
           {:command command :basis revision :kind (if path "patch" "create")
            :path (or path (m/record-path id)) :text (json/write-value-as-string wire)})))

(defn- link [{:keys [memory generation]} rev path]
  (when (and memory generation)
    (str "simmis:memory/" memory "/" generation "/" rev "/"
         (java.net.URLEncoder/encode path "UTF-8"))))

(defn- fields [definition plan]
  (into {} (for [{:keys [name]} (:fields plan)]
             [(field-name name) (get-in definition [:ids name])])))

(defn- named [definition record]
  (let [names (set/map-invert (:ids definition))]
    {:card (mapv (comp field-name names) (:card record))
     :roles (mapv (comp name names) (sort (:roles record)))
     :values (into {} (for [[k v] (:values record)]
                        [(field-name (names k)) (if (vector? v) (mapv value/text v) (value/text v))]))
     :body (:body record)}))

(defn query [conn {:keys [revision path property after-path] :as request}]
  (let [snap (atom @conn)
        rev (if (or revision (:db-commit request) (:as-of request))
              (:revision (files/publication snap request))
              (files/head snap))
        _ (check (or (nil? after-path) revision) :missing-revision)
        definition (check (m/read-definition snap rev) :no-schema)
        plan (m/compile-definition definition)
        pages (m/graph snap rev)
        [id row] (when path (check (m/record-at snap rev definition path) :missing))]
    (if id
      (let [db (collections/graph-db snap rev id)
            incoming (vec (take 101 (collections/incoming db pages definition plan id)))
            outgoing (for [{k :name} (get-in definition [:schema :homs])
                           :let [field (get-in definition [:ids k])
                                 value (get-in row [:values field])]
                           target (if (vector? value) value (when value [value]))]
                       {:property (field-name k) :field-id (str field)
                        :id (str target) :path (m/path-of pages target)})]
        (assoc (named definition row) :id (str id) :revision rev :path path
               :citation (link request rev path)
               :incoming (vec (take 100 incoming)) :more-incoming? (> (count incoming) 100)
               :outgoing (vec outgoing)
               :types (mapv name (sort (:types (m/describe-record definition plan id row))))))
      (let [selector (cond-> (assoc (select-keys request [:as-type :equals :after-path]) :path m/path :revision rev)
                       property (assoc :property (str (check (get (fields definition plan) property) :unknown-field))))
            db (collections/graph-db snap rev id)
            {:keys [fields roles]} (collections/editor-model definition plan db pages {})
            table (collections/table db pages definition plan fields nil selector)
            by-id (into {} (map (juxt :id :key) fields))]
        {:revision rev :roles roles :fields (mapv #(dissoc % :id) fields)
         :next (:next table)
         :rows (mapv (fn [{:keys [title path cells]}]
                       {:path path :title title :citation (link request rev path)
                        :cells (into {} (for [[k v] cells] [(by-id k) v]))}) (:rows table))}))))

(defn- prepare-row [snap basis definition fs {:keys [path kind text]}]
  (let [_ (check (or (m/record-id path) (collections/page-path? path)) :invalid-record)
        text-before (files/source snap path basis)
        [_ old] (when text-before (m/page-record definition path text-before))
        id (m/page-id path text-before basis)
        ;; A plain page can be given types, and keeps its text.
        _ (check (and (not (forms/page? text-before))
                      (case kind "create" (nil? text-before) "patch" (some? text-before) false)) :conflict)
        prior (cond old (named definition old)
                    text-before {:body (subs text-before (or (:to (md/frontmatter text-before)) 0))})
        {:strs [roles set clear append body card] :as edit} (forms/parse-json text)
        _ (check (and (map? edit) (seq edit)
                      (every? #{"roles" "set" "clear" "append" "body" "card"} (keys edit))
                      (vector? (get edit "card" [])) (every? string? card)
                      (vector? (get edit "roles" [])) (every? string? roles)
                      (map? (get edit "set" {})) (vector? (get edit "clear" []))
                      (string? (get edit "append" "")) (string? (get edit "body" ""))
                      (not (and append body))
                      (not-any? #(contains? set %) clear)) :invalid)
        _ (doseq [k (concat clear card (keys set))] (check (fs k) :unknown-field))
        values (merge (apply dissoc (or (:values prior) {}) clear) set)
        payload {"roles" (vec (distinct (concat (:roles prior) roles)))
                 "values" (into {} (for [[k v] values] [(str (fs k)) v]))
                 "body" (or body (str (:body prior) (when append
                                                    (str (when (seq (:body prior)) "\n\n") append))))}
        display (or card (:card prior))
        record (cond-> (collections/decode-record definition payload)
                 (seq display) (assoc :card (mapv fs display)))
        source (m/page-text definition path text-before id record)]
    (check (not= old record) :unchanged)
    (files/write-bytes path source)
    {:path path :basis basis :text source :record record}))

(defn prepare-batch
  "Compile each named edit at one Memory cut. Validate the proposed graph
   only once all new UUIDs are known. Nothing is written here."
  [conn basis edits]
  (check (and (vector? edits) (<= 1 (count edits) 8)
              (apply distinct? (map :path edits))) :invalid-batch)
  (let [snap (atom @conn)
        _ (check (and basis (= basis (files/head snap))) :stale)
        definition (check (m/read-definition snap basis) :no-schema)
        fs (fields definition (m/compile-definition definition))
        rows (mapv (partial prepare-row snap basis definition fs) edits)]
    (m/changes @snap (into {} (map (juxt :path :text)) rows))
    rows))

(defn prepare [conn request]
  (first (prepare-batch conn (:basis request) [request])))

(defn preview [conn {:keys [memory revision kind text path] :as request}]
  (let [batch? (= kind "batch")
        edits (if batch?
                (let [items (forms/parse-json text)]
                  (check (and (nil? path) (vector? items) (<= 1 (count items) 8)) :invalid-batch)
                  (mapv (fn [{:strs [path kind edit] :as item}]
                          (check (and (map? item) (= #{"path" "kind" "edit"} (set (keys item)))
                                      (map? edit)) :invalid-batch)
                          {:path path :kind kind :text (json/write-value-as-string edit)}) items))
                [request])
        prepared (prepare-batch conn revision edits)
        files (mapv (fn [{:keys [path text]}]
                      {:destination (str "/memories/" memory "/" path) :text text}) prepared)]
    (assoc (if batch? {:files files} (first files)) :basis revision)))
