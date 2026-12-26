(ns is.simm.desktop.convert
  "Turn the types of a Memory that were files in `Types/` into types of its
   schema, with the pages and records that use them. The result is a proposal
   like any other, so nothing changes until somebody has read it."
  (:require [clojure.string :as str]
            [geschichte.repo :as repo]
            [hasch.core :as hasch]
            [is.simm.desktop.arrange :as arrange]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.forms :as forms]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.properties :as properties]
            [is.simm.schema.managed :as managed]
            [is.simm.schema.value :as value]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason})))
  ok)

(defn types
  "The files of a Memory that define such types."
  [entries]
  (sort (filter forms/schema-path? (keys entries))))

(defn- key-of
  "A free name for a type, after its title."
  [title path taken]
  (let [slug (-> (str/lower-case title) (str/replace #"[^a-z0-9]+" "-") (str/replace #"^[^a-z]+|-+$" ""))
        slug (if (<= 1 (count slug) 60) slug (second (re-find #"/([^/]{1,60})[^/]*\\.md$" path)))]
    (keyword (first (remove (comp taken keyword) (cons slug (map #(str slug "-" %) (iterate inc 2))))))))

(defn- codom [{:keys [type target]} keys-of]
  (case type
    "text" :String "choice" :String "integer" :Long "date" :Date "boolean" :Boolean
    ;; What could be any file still can.
    "ref" (or (keys-of target) :File)))

(defn- fitting
  "The values of one page that its type takes as it is now, and what is left."
  [{:keys [fields]} {:keys [record values] was :fields} known tree moves target-id]
  (let [before (into {} (map (juxt :id identity)) was)
        by-id (into {} (map (juxt :id identity)) fields)
        convert (fn [{:keys [type target choices]} x]
                  (case type
                    "ref" (if (known target) (when (= target (:schema (get tree x))) (target-id x))
                              (when (and (contains? tree x) (not (known x))) (get moves x x)))
                    "integer" (when (integer? x) (long x))
                    (when (value/valid? {:codom (codom {:type type} {}) :choices choices} x) x)))]
    (reduce (fn [result [id v]]
              (let [xs (forms/items (before id) v)
                    field (by-id id)
                    ys (when field (mapv #(convert field %) xs))]
                (cond (empty? xs) result
                      (and field (every? some? ys) (apply distinct? ys) (or (:many field) (= 1 (count ys))))
                      (assoc-in result [:values id] (if (:many field) ys (first ys)))
                      :else (update result :left conj [(:label (before id)) (str/join ", " xs)]))))
            {:record record :values {} :left []} (sort-by key values))))

(defn- body-of [{:keys [body left]}]
  (str body
       (when (seq left)
         (str (when (seq body) (if (str/ends-with? body "\n") "\n" "\n\n"))
              (str/join (for [[label text] left] (str "- " label ": " text "\n")))))))

(defn plan
  "The files that change, by path, or nil where one goes. Values that a type no
   longer takes become text of their page. A property is required only if every
   page has it."
  [conn]
  (let [snapshot (atom @conn)
        basis (files/head snapshot)
        entries (if (= "empty" basis) {} (repo/tree-at snapshot (parse-uuid basis)))
        source #(files/source snapshot %1 %2)
        shapes (into (sorted-map) (map (fn [path] [path (forms/project path (source path basis) basis source)])) (types entries))
        _ (check (seq shapes) :missing)
        prior (or (managed/read-definition snapshot basis)
                  {:schema {:name :Memory :objects [] :requires {} :attrs [] :homs [] :attr-types [] :equations []} :ids {}})
        texts (into {} (for [type (keys shapes) path (sort (properties/members @snapshot entries type))]
                         [path (source path basis)]))
        pages (into {} (map (fn [[path text]] [path (forms/project path text basis source)])) texts)
        moves (into {} (for [path (keys pages) :when (str/starts-with? path "Records/")]
                         [path (managed/record-path (parse-uuid (subs path 8 44)))]))
        ;; A link from one page to another record keeps working.
        linking (into #{} (comp (mapcat #(concat (map :kg/file (kg/inbound @snapshot % nil)) (kg/mentions @snapshot %)))
                                (remove pages)) (keys moves))
        repaired (fn [path text] (arrange/repair @snapshot entries moves path text))
        id-of (memoize (fn [path] (managed/page-id (get moves path path) (texts path) basis)))
        keys-of (:keys (reduce (fn [{:keys [taken] :as all} [path {:keys [title]}]]
                                 (let [k (key-of title path taken)]
                                   (-> all (update :taken conj k) (assoc-in [:keys path] k))))
                               {:taken (managed/names-of (:schema prior)) :keys {}} shapes))
        id (fn [& what] (hasch/uuid [::converted basis what]))
        tree (into {} (map (fn [path] [path (select-keys (pages path) [:schema])])) (keys entries))
        rows (mapv (fn [[path {:keys [schema] :as form}]]
                     (assoc (fitting (shapes schema) form (set (keys shapes)) tree moves id-of) :schema schema :path path :body (:body form)))
                   (sort-by key pages))
        held (fn [type field] (every? #(contains? (:values %) field) (filter #(= type (:schema %)) rows)))
        fields (for [[path {:keys [fields]}] shapes {field :id :keys [label required many choices] :as f} fields]
                 {:id (id path field) :old [path field]
                  :spec (cond-> {:name (keyword (name (keys-of path)) field) :dom (keys-of path) :codom (codom f keys-of) :label label}
                          (and required (held path field)) (assoc :required true)
                          many (assoc :cardinality :many)
                          choices (assoc :choices choices))})
        value? (comp some? value/kinds :codom :spec)
        add (fn [xs more] (into (vec xs) more))
        definition {:ids (-> (:ids prior) (into (map (fn [[path k]] [k (id path)])) keys-of)
                             (into (map (juxt (comp :name :spec) :id)) fields))
                    :schema (-> (:schema prior)
                                (update :objects add (map keys-of (keys shapes)))
                                (update :attrs add (map :spec (filter value? fields)))
                                (update :homs add (map :spec (remove value? fields)))
                                (update :attr-types #(vec (distinct (add % (map (comp :codom :spec) (filter value? fields)))))))}
        by-old (into {} (map (juxt :old :id)) fields)
        written (into {} (for [{:keys [path schema values] :as row} rows
                               :let [at (get moves path path)
                                     row (update row :body #(when % (repaired path %)))]]
                           [at (managed/page-text definition at nil (id-of path)
                                                  {:roles #{(id schema)} :body (body-of row)
                                                   :values (into {} (map (fn [[field v]] [(by-old [schema field]) v])) values)})]))
        docs (merge (zipmap (concat (keys shapes) (keys moves)) (repeat nil))
                    (into {} (map (fn [path] [path (repaired path (source path basis))])) linking)
                    written
                    {managed/path (managed/source-text definition)})]
    (check (and (<= (count (get-in definition [:schema :objects])) managed/max-types)
                (<= (+ (count (get-in definition [:schema :attrs])) (count (get-in definition [:schema :homs]))) managed/max-properties))
           :limit)
    ;; Whoever reads the proposal should find one that can be accepted.
    (managed/changes @snapshot docs)
    {:from {:revision basis}
     :files (update-vals docs #(when % (.getBytes ^String % "UTF-8")))
     :title (str "Convert " (count shapes) (if (= 1 (count shapes)) " earlier type" " earlier types"))
     :message (let [left (sort (for [{:keys [path left]} rows :when (seq left)] (get moves path path)))]
                (str "Turns " (str/join ", " (map :title (vals shapes))) " into types of the schema, with "
                     (count rows) (if (= 1 (count rows)) " page." " pages.")
                     (when (seq left)
                       (str "\n\nSome values do not fit their type any more. They are now text at the end of "
                            (str/join ", " (take 20 left))
                            (when (< 20 (count left)) (str " and " (- (count left) 20) " more")) "."))))}))
