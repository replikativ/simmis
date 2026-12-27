(ns is.simm.schema.crm
  "Executable design example. The fixture's qualified keys are immutable IDs,
   independent of display names. No database or UI dependencies."
  (:require [clojure.set :as set]
            [hasch.core :as hasch]
            [is.simm.schema.value :as value]
            [katzen.acset :as ac]))

(def schema
  {:name :CRM
   :objects [:party :person :company :customer :partner :agreement]
   :requires {:person #{:party} :company #{:party}
              :customer #{:person} :partner #{:person}}
   :attr-types [:String :Long]
   :attrs [{:name :party/name :dom :party :codom :String :required true}
           {:name :person/email :dom :person :codom :String}
           {:name :customer/status :dom :customer :codom :String :label "Status"}
           {:name :partner/status :dom :partner :codom :String :label "Status"}
           {:name :partner/regions :dom :partner :codom :String :cardinality :many}
           {:name :agreement/year :dom :agreement :codom :Long :required true}]
   :homs [{:name :agreement/client :dom :agreement :codom :party :required true}
          {:name :agreement/supplier :dom :agreement :codom :company :required true}]
   :equations []})

(defn- check [ok reason data]
  (when-not ok (throw (ex-info (name reason) {:reason reason :at data}))))

(defn- memberships [types requires]
  ;; Compute each type once even for a densely connected role hierarchy.
  (check (every? types (mapcat identity (vals requires))) :unknown-type requires)
  (loop [pending types resolved {}]
    (if (empty? pending)
      resolved
      (let [t (first (filter #(every? resolved (requires %)) pending))]
        (check t :cycle pending)
        (recur (disj pending t)
               (assoc resolved t (reduce set/union #{t} (map resolved (requires t)))))))))

(defn ident [k]
  ;; Deterministic only for this fixed vocabulary. Real installations need a
  ;; persistent ID allocator, so changing a user-facing alias is a rename.
  (keyword "crm" (str "p-" (hasch/uuid [::field k]))))

(defn- columns
  "The schema with the types that its values have in the database."
  [s]
  (-> s
      (update :attr-types #(vec (distinct (map (comp :column value/kinds) %))))
      (update :attrs (partial mapv #(update % :codom (comp :column value/kinds))))))

(defn plan
  ([s] (plan s ident))
  ([{:keys [objects requires attrs homs attr-types] :as s} binding-for]
   (let [types (set objects)
         fields (into (vec attrs) homs)
         ids (mapv :name fields)]
     (check (= (count objects) (count types)) :duplicate-type objects)
     (check (every? types (keys requires)) :unknown-type requires)
     (check (and (every? qualified-keyword? ids) (= (count ids) (count (set ids))))
            :ambiguous-property ids)
     (doseq [{:keys [dom name cardinality]} fields]
       (check (and (types dom) (#{:one :many} (or cardinality :one))) :invalid-field name))
     (check (every? value/kinds attr-types) :unsupported-scalar attr-types)
     (doseq [{:keys [codom name choices]} attrs]
       (check ((set attr-types) codom) :unsupported-scalar name)
       (check (or (nil? choices) (and (= :String codom) (value/choices? choices))) :invalid-field name))
     (doseq [{:keys [codom name choices]} homs]
       (check (types codom) :unknown-type name)
       (check (nil? choices) :invalid-field name))
     (let [bindings (zipmap ids (map binding-for ids))]
       {:memberships (memberships types requires)
        :fields fields :bindings bindings :native (ac/rename-schema (columns s) bindings)}))))

(defn describe [{:keys [memberships fields]} asserted]
  (check (and (set? asserted) (seq asserted) (every? memberships asserted)) :unknown-type asserted)
  (let [types (reduce set/union (map memberships asserted))]
    {:asserted asserted :types types
     :fields (filterv #(types (:dom %)) fields)}))

(defn validate-row! [id {:keys [fields values]} target-types]
  (check (every? (set (map :name fields)) (keys values)) :orphaned-value id)
  (doseq [{:keys [name codom required cardinality] :as field} fields]
    (let [v (values name)
          many? (= cardinality :many)
          xs (if (contains? values name) (if many? v [v]) [])]
      (when (and many? (contains? values name)) (check (set? v) :expected-set name))
      (check (or (not required) (seq xs)) :required name)
      (doseq [x xs]
        (check (if (value/kinds codom)
                 (value/valid? field x)
                 (contains? (target-types x) codom))
               :invalid-value [id name])))))

(defn project
  "Validate a complete candidate graph. Resolve references against the same
   proposed world, including when a role was removed from the target."
  [plan rows]
  (let [world (into {} (map (fn [[id {:keys [roles values]}]]
                              [id (assoc (describe plan roles) :values values)]) rows))]
    (doseq [[id row] world]
      (validate-row! id row #(get-in world [% :types])))
    world))

(def contacts
  {"a" {:roles #{:customer :partner}
        :values {:party/name "Alice" :person/email "alice@example.test"
                 :customer/status "Active" :partner/status "Trial"
                 :partner/regions #{"BC" "ON"}}}
   "b" {:roles #{:company} :values {:party/name "B"}}
   "c" {:roles #{:company} :values {:party/name "C"}}
   "ab" {:roles #{:agreement}
         :values {:agreement/client "a" :agreement/supplier "b" :agreement/year 2024}}
   "ac" {:roles #{:agreement}
         :values {:agreement/client "a" :agreement/supplier "c" :agreement/year 2026}}})

(defn conflicts
  "Detect incompatible uses of a shared field identity before branch adoption.
   Deliberately conservative. This only compares fields present on both sides."
  [left right]
  (let [contracts (fn [p]
                    (into {} (for [{:keys [name dom codom cardinality required choices]} (:fields p)]
                               [name [dom codom (or cardinality :one) (boolean required) (set choices)]])))
        a (contracts left)
        b (contracts right)]
    (into #{} (filter #(and (contains? b %) (not= (a %) (b %)))) (keys a))))
