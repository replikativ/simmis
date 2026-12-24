(ns is.simm.desktop.properties
  "Immutable Datahike facts keyed by Geschichte source version. The selected
   tree determines membership, including for old revisions. User names are
   data and never become database attributes."
  (:require [datahike.api :as d]
            [hasch.core :as hasch]
            [is.simm.desktop.forms :as forms]))

(def schema
  (mapv (fn [[attr kind flags]]
          (merge {:db/ident attr :db/valueType kind :db/cardinality :db.cardinality/one} flags))
        [[:property/id :db.type/uuid {:db/unique :db.unique/identity}]
         [:property/path :db.type/string]
         [:property/content :db.type/string]
         [:property/type :db.type/string {:db/index true}]
         [:property/field :db.type/string {:db/index true}]
         [:property/contract :db.type/uuid]
         [:property/position :db.type/long]
         [:property/text :db.type/string]
         [:property/integer :db.type/long]
         [:property/boolean :db.type/boolean]
         [:property/date :db.type/string]
         [:property/ref :db.type/string {:db/index true}]]))

(defn- attr [type]
  (case type "ref" :property/ref "boolean" :property/boolean
        "integer" :property/integer "date" :property/date :property/text))

(defn facts [content {:keys [schema record fields values]}]
  (when record
    (let [row {:property/path record :property/content (str content) :property/type schema}]
      ;; Keep membership even for a record with no populated fields.
      (into [(assoc row :property/id (hasch/uuid [::fact row nil nil]))]
            (for [{:keys [id type] :as field} fields
                  [i value] (map-indexed vector (forms/items field (get values id)))]
              (assoc row :property/id (hasch/uuid [::fact row id i])
                     :property/field id :property/contract (hasch/uuid field)
                     :property/position (long i)
                     (attr type) (if (= type "integer") (long value) value)))))))

(defn incoming [db entries path]
  (->> (d/q '[:find ?path ?content ?field :in $ ?target
              :where [?fact :property/ref ?target] [?fact :property/path ?path]
              [?fact :property/content ?content] [?fact :property/field ?field]]
            db path)
       (keep (fn [[p content field]]
               (when (= content (str (:content (get entries p)))) {:path p :field field})))
       (sort-by (juxt :path :field)) (take 100) vec))

(defn members "The pages of one type." [db entries type]
  (into #{} (comp (map #(d/entity db (:e %)))
                  (filter #(= (:property/content %) (str (:content (get entries (:property/path %))))))
                  (map :property/path))
        (d/datoms db :avet :property/type type)))

(defn- row [by-id [path pairs]]
  (let [facts (sort-by :property/position (map second pairs))
        cells (reduce (fn [m fact]
                        (if-let [id (:property/field fact)]
                          (let [{:keys [type contract]} (by-id id)]
                            (if (= contract (:property/contract fact))
                              (update m id (fnil conj []) (get fact (attr type)))
                              (reduced nil)))
                          m))
                      {} facts)]
    (if cells {:path path :values cells} {:path path :values {} :incompatible? true})))

(defn table [db entries {:keys [schema fields]} {:keys [property equals after-path]}]
  (let [by-id (into {} (map #(vector (:id %) (assoc % :contract (hasch/uuid %)))) fields)
        _ (when (or (not= (some? property) (some? equals)) (and property (not (by-id property))))
            (throw (ex-info "Invalid property filter" {:reason :invalid})))
        rows (d/q '[:find ?path ?content ?e :in $ ?type
                    :where [?e :property/type ?type] [?e :property/path ?path]
                    [?e :property/content ?content]] db schema)
        matches (->> rows
                     (keep (fn [[p content e]]
                             (when (and (= content (str (:content (get entries p))))
                                        (or (nil? after-path) (pos? (compare p after-path))))
                               [p (d/entity db e)])))
                     (group-by first)
                     (sort-by key)
                     (map (partial row by-id))
                     (filter #(or (nil? property) (some (fn [v] (= equals (str v))) (get-in % [:values property]))))
                     (take 101) vec)]
    {:rows (vec (take 100 matches)) :next (when (> (count matches) 100) (:path (nth matches 99)))}))
