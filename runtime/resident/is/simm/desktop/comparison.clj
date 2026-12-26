(ns is.simm.desktop.comparison
  "Passive projections over already-authorized, immutable review bytes.
   Ranges are zero-based, half-open. No workspace or interpreter access."
  (:require [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]
            [geschichte.diff :as diff]
            [is.simm.desktop.collections :as collections]
            [is.simm.schema.managed :as managed]
            [is.simm.schema.value :as value]
            [is.simm.desktop.forms :as forms]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.outline :as outline]))

(defn- ranges [edits]
  ;; Pair adjacent removals and insertions for split presentation.
  (mapv (fn [group]
          (let [{:keys [a-start b-start op]} (first group)
                end (last group)]
            [(if (= :equal op) :same :change)
             a-start (+ (:a-start end) (:a-count end))
             b-start (+ (:b-start end) (:b-count end))]))
        (partition-by #(= :equal (:op %)) edits)))

(defn- sections [s]
  (let [items (outline/sections (outline/parse s))
        counts (frequencies (map #(peek (:groups %)) items))]
    (when (<= (count items) 256)
      (mapv (fn [{:keys [from to groups]}]
              (let [id (peek groups)]
                {:span [from to] :text (subs s from to)
                 :parents (vec (butlast groups))
                 :id (when (and id (= 1 (counts id))) id)}))
            items))))

(defn- blocks [before after]
  (let [a (sections before)
        b (sections after)]
    (when (and a b)
      (let [key-of #(or (:id %) [:anonymous (:text %)])
            edits (:edits (diff/diff-lines (mapv key-of a) (mapv key-of b)))
            old (into {} (keep-indexed #(when-let [id (:id %2)] [id %1]) a))
            new-ids (set (keep :id b))]
        (vec
         (mapcat
          (fn [{:keys [op a-start a-count b-start b-count]}]
            (if (= op :delete)
              (for [i (range a-start (+ a-start a-count))
                    :let [item (a i)] :when (not (new-ids (:id item)))]
                {:kind :removed :before (:span item)})
              (for [j (range b-start (+ b-start b-count))
                    :let [item (b j)
                          i (if (= op :equal) (+ a-start (- j b-start)) (old (:id item)))
                          prior (when i (a i))
                          moved? (and prior (or (= op :insert) (not= (:parents prior) (:parents item))))
                          edited? (not= (:text prior) (:text item))]
                    :when (or moved? edited?)]
                {:kind (cond (nil? prior) :added
                             moved? (if edited? :moved-edited :moved)
                             :else :edited)
                 :before (:span prior) :after (:span item)
                 :from (when i (inc i)) :to (inc j)})))
          edits))))))

(defn project [{:keys [path before after]}]
  (let [a (or before "") b (or after "")
        lines (+ (count (re-seq #"\n" a)) (count (re-seq #"\n" b)))]
    (if (> lines 1600)
      {:format :source}
      (let [delta (diff/diff-text a b {:max-trace-cells 500000})]
        (cond-> {:format :lines :ranges (ranges (:edits delta))}
          (kg/markdown? path)
          (assoc :blocks (try (blocks a b)
                              ;; An invalid outline must never hide the source change.
                              (catch Exception _ nil))))))))

(defn- record [path text source]
  (when text
    (try
      ;; A type is a file like any other, and holds no values.
      (let [form (forms/project path text :pinned source)] (when (:record form) form))
      (catch clojure.lang.ExceptionInfo _ ::unavailable))))

(defn- managed-record [source revision path text]
  (when text
    (let [definition (edn/read-string (source managed/path revision))
          names (set/map-invert (:ids definition))
          plan (managed/compile-definition definition)
          {:keys [roles values body card] :as row} (managed/parse-record definition (managed/record-id path) text)
          types (:types (managed/describe-record definition plan (managed/record-id path) row))
          field-name #(subs (str (names %)) 1)]
      {:schema managed/path :title "Wiki record" :schema-revision revision :body body
       :fields (into [{:id "roles" :label "Roles" :type "role" :many true}
                      {:id "card" :label "Chat preview" :type "field" :many true}]
                     (for [{:keys [role id key kind many]} (collections/fields definition plan)
                           :when (types (keyword role))]
                       {:id id :label key :type kind :many many}))
       :values (into {"roles" (mapv field-name (sort roles)) "card" (mapv field-name card)}
                     (for [[k v] values] [(str k) (if (vector? v) (mapv value/text v) (value/text v))]))})))

(defn- fields [source {:keys [path before after]} {:keys [state text]} basis current]
  (let [read-row (fn [revision s]
                   (if (managed/record-id path)
                     (managed-record source revision path s)
                     (record path s source)))
        a (read-row basis before)
        b (read-row basis after)
        m (case state :base (read-row current before) :submitted (read-row current after) :absent nil
                :changed (read-row current text) ::unavailable)
        versions [a m b]
        shapes (filter map? versions)
        shape (first shapes)]
    (when (or shape (= a ::unavailable) (= b ::unavailable))
      (if (or (some #{::unavailable} versions)
              (some #(not= (:schema shape) (:schema %)) shapes)
              (some #(and (first %) (nil? (second %)))
                    [[before a] [after b] [(when (= state :changed) text) m]]))
        {:unavailable? true}
        (let [contracts (mapv #(into {} (map (juxt :id identity)) (:fields %)) versions)
              ids (distinct (map :id (mapcat :fields shapes)))]
          {:schema (:schema shape) :title (:title shape)
           :pins (mapv :schema-revision versions)
           :body-changed? (not= (or (:body a) "") (or (:body b) ""))
           :rows (mapv
                  (fn [id]
                    (let [definitions (mapv #(get % id) contracts)
                          field (first (keep identity definitions))
                          values (mapv #(get-in % [:values id]) versions)]
                      {:id id :label (:label field) :type (:type field) :many (:many field)
                       :contract-changed? (not (apply = (keep identity definitions)))
                       :defined (mapv some? definitions)
                       :values values :changed? (not (apply = values))}))
                  ids)})))))

(defn- vocabulary
  "What a schema says about each type and property, in words, by its key."
  [text]
  (if text
    (let [{:keys [schema] :as definition} (managed/submitted-definition text)
          words #(str/join ", " (remove nil? %))]
      (into (into (sorted-map) (for [t (:objects schema)]
                                 [(name t) (words ["type" (when-let [parents (seq (get-in schema [:requires t]))]
                                                            (str "builds on " (str/join " and " (sort (map name parents)))))])]))
            (for [{:keys [key kind target choices many required]} (collections/fields definition (managed/compile-definition definition))]
              [key (words [(if target (str "link to " target) kind) (when choices (str/join " / " choices))
                           (when many "several") (when required "required")])])))
    {}))

(defn- types
  "The types and properties that a new version of the schema changes."
  [{:keys [before after]} {:keys [state text]}]
  (let [[a b :as sides] (mapv vocabulary [before after])
        versions [a (case state :base a :submitted b :changed (vocabulary text) {}) b]
        rows (for [k (sort (distinct (mapcat keys sides))) :let [values (mapv #(get % k) versions)]
                   :when (not= (a k) (b k))]
               {:id k :label k :type (if (str/includes? k "/") "property" "type") :values values
                :defined (mapv some? values) :changed? true})]
    {:schema managed/path :title "Types and properties" :pins [nil nil nil] :rows (vec rows)}))

(defn review-file
  "Use the archived pair and the same main snapshot as the source view.
   Never resolve reference targets or run adoption while rendering."
  [source main {:keys [path] :as note}]
  (let [delta (project note)]
    (if-let [table (when (kg/markdown? path)
                     (try (fields source note (get-in main [:files path]) (:basis main) (:revision main))
                          (catch Exception _ {:unavailable? true})))]
      (assoc delta :properties table)
      (cond-> delta
        (= managed/path path)
        (merge (try {:properties (types note (get-in main [:files path]))}
                    ;; Why it cannot be accepted is told elsewhere.
                    (catch clojure.lang.ExceptionInfo _ nil)))))))
