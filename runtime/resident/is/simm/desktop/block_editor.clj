(ns is.simm.desktop.block-editor
  "Structural commands and typed annotations on ordinary Markdown. Sharing
   the managed schema does not turn annotations into trusted business rows."
  (:require [clojure.set :as set]
            [datahike.api :as d]
            [is.simm.desktop.collections :as coll]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.outline :as outline]
            [is.simm.schema.crm :as crm]
            [is.simm.schema.managed :as m]))

(defn- check [v]
  (when-not v (throw (ex-info "Unsupported block operation" {:reason :invalid})))
  v)

(defn- ordinary [snapshot basis path]
  (check (and (kg/markdown? path) (not (re-find #"^(Entities|Collections|Schema|Types|Records)/" path))))
  (let [{:keys [form text]} (files/document snapshot {:path path :revision basis})]
    (check (nil? form))
    (outline/parse text)))

(defn- annotation [definition snapshot id text]
  (let [record (coll/parse-record definition text)
        _ (check (empty? (:body record)))
        plan (m/compile-definition definition)
        row (m/describe-record definition plan id record)
        ids (:ids definition)
        aliases (set/map-invert ids)
        targets #(set (map aliases (:simmis.row/type (d/entity @snapshot [:simmis.row/id %]))))
        values (:values record)]
    (crm/validate-row! id row targets)
    {"types" (sort (map str (:roles record)))
     "properties" (into {} (for [{:keys [name dom]} (:fields row)
                                  :when (contains? values (ids name))]
                              [(str (ids name)) {"id" (str (ids name)) "type" (str (ids dom))}]))
     "values" (into {} (for [[k v] values]
                          [(str k) (cond (vector? v) (mapv #(if (uuid? %) (str %) %) v)
                                         (uuid? v) (str v) :else v)]))}))

(defn- editable [definition id scope]
  ;; Imported declarations may use different aliases or carry extra data.
  ;; Do not let a form silently drop or reinterpret those values.
  (let [aliases (set/map-invert (:ids definition))
        allowed (set (map name (get-in definition [:schema :objects])))
        roles (mapv #(some-> % parse-uuid aliases name) (get scope "types"))
        values (get scope "values" {})
        bindings (get scope "properties" {})
        fields (into {} (for [{:keys [name] :as field} (:fields (m/compile-definition definition))]
                          [(str ((:ids definition) name)) field]))
        valid? (fn [[k v]]
                 (let [{:keys [dom codom cardinality]} (fields k)
                       scalar? (case codom :Long int? :String string?
                                     #(and (string? %) (= % (str (parse-uuid %)))))]
                   (and dom (= {"id" k "type" (str ((:ids definition) dom))} (bindings k))
                        (if (= :many cardinality)
                          (and (sequential? v) (every? scalar? v))
                          (scalar? v)))))]
    (when (and (every? allowed roles) (= (set (keys bindings)) (set (keys values)))
               (every? valid? values))
      {:id id :roles roles :values (into {} (for [[k v] values]
                                              [k (if (sequential? v) (mapv str v) (str v))])) :body ""})))

(defn browse [conn {:keys [block-id] :as cmd}]
  (let [snapshot (atom @conn)
        result (files/browse snapshot cmd)
        {:keys [sections revision path]} (:document result)]
    (if (and block-id (not (:revision cmd)) (some #(some #{block-id} (:groups %)) sections))
      (if-let [definition (m/read-definition snapshot revision)]
        (let [scope (get (:scopes (ordinary snapshot revision path)) block-id)
              record (editable definition block-id scope)
              model (coll/editor-model definition (m/compile-definition definition) @snapshot cmd)]
          (assoc result :block-model (assoc model :record record)))
        result)
      result)))

(defn write! [conn actor {:keys [path basis kind position identity destination before text] :as cmd}]
  (files/publish-files!
   conn actor cmd
   (fn [snapshot]
     (let [src (ordinary snapshot basis path)
           id (some-> identity parse-uuid)
           changes
           (case kind
             "promote" {path (outline/promote src position (random-uuid))}
             "move" (outline/transfer (cond-> {path src}
                                        (not= path destination)
                                        (assoc destination (ordinary snapshot basis (check destination))))
                                      path id destination (some-> before parse-uuid))
             "properties"
             (let [definition (check (m/read-definition snapshot basis))]
               (check (editable definition identity (get (:scopes src) identity)))
               {path (outline/properties src id (annotation definition snapshot id text))}))]
       (doseq [[_ source] changes]
         (check (not (re-find #"^```simmis(?:\r?\n|$)" source))))
       [changes (constantly [])]))))
