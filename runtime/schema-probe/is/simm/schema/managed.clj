(ns is.simm.schema.managed
  "Experimental host adapter for a single vocabulary per disposable Memory.
   The host supplies the connection, actor and policy fence. Room code sees
   only the scoped operations. Requires the :local-katzen alias."
  (:require [clojure.edn :as edn]
            [clojure.walk :as walk]
            [geschichte.repo :as repo]
            [is.simm.desktop.files :as files]
            [is.simm.schema.crm :as crm]
            [katzen.acset.datahike :as kd])
  (:import [java.nio.charset StandardCharsets]))

(def path "Schema/managed.edn")

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- read-definition [snapshot basis]
  (when-not (= "empty" basis)
    (let [revision (parse-uuid basis)]
      (check (and revision (repo/commit-by-id snapshot revision)) :missing)
      (when (contains? (repo/tree-at snapshot revision) path)
        (edn/read-string (String. ^bytes (repo/read-at snapshot revision path)
                                  StandardCharsets/UTF_8))))))

(defn- key? [k]
  (and (keyword? k) (re-matches #"[a-z][a-z0-9-]{0,63}" (name k))))

(defn- validate! [{:keys [objects attrs homs requires attr-types equations] :as s}]
  ;; Restrict this pilot to the vocabulary understood by both bindings.
  (check (and (= #{:name :objects :requires :attrs :homs :attr-types :equations} (set (keys s)))
              (simple-keyword? (:name s)) (vector? objects) (<= 1 (count objects) 32)
              (every? #(and (simple-keyword? %) (key? %)) objects)
              (map? requires) (every? set? (vals requires))
              (vector? attrs) (vector? homs) (<= (+ (count attrs) (count homs)) 128)
              (= [] equations) (vector? attr-types) (every? #{:String :Long} attr-types))
         :invalid)
  (doseq [{:keys [name required label] :as field} (concat attrs homs)]
    (check (and (every? #{:name :dom :codom :required :label :cardinality} (keys field))
                (qualified-keyword? name) (key? name)
                (re-matches #"[a-z][a-z0-9-]{0,63}" (namespace name))
                (or (nil? required) (boolean? required))
                (or (nil? label) (and (string? label) (<= 1 (count label) 100))))
           :invalid)))

(defn- names-of [{:keys [objects attrs homs]}]
  (into (set objects) (map :name) (concat attrs homs)))

(defn- compile-definition [{:keys [schema ids]}]
  (validate! schema)
  (check (and (= (names-of schema) (set (keys ids)))
              (every? uuid? (vals ids)) (apply distinct? (vals ids))) :invalid-identity)
  (crm/plan schema #(keyword "simmis.property" (str "p-" (ids %)))))

(defn- contracts [{:keys [ids]} {:keys [fields memberships]}]
  (into (into {} (for [[t types] memberships] [(ids t) [:type (set (map ids types))]]))
        (for [{:keys [name dom codom cardinality required]} fields]
          [(ids name) [:field (ids dom) (get ids codom codom)
                       (or cardinality :one) (boolean required)]])))

(defn- compatible! [old before next-plan definition]
  (let [past (contracts old before)
        future (contracts definition next-plan)]
    (check (every? (fn [[k id]] (= id (get (:ids definition) k id))) (:ids old))
           :alias-rebound)
    (check (= past (select-keys future (keys past))) :migration-required)
    (doseq [{:keys [name required dom]} (:fields next-plan)]
      (when (and required (past ((:ids definition) dom)))
        (check (past ((:ids definition) name)) :migration-required)))))

(defn- installation-tx [db native owned]
  ;; Repeat physical checks inside publication. An existing compatible
  ;; attribute is not evidence that this vocabulary owns it.
  (let [columns (kd/schema-tx db native)
        missing (set (map :db/ident columns))]
    (doseq [{:keys [name]} (concat (:attrs native) (:homs native))]
      (if (owned name)
        (check (not (missing name)) :binding-missing)
        (check (missing name) :binding-occupied)))
    columns))

(defn- prepare [snapshot basis definition]
  (let [old (read-definition snapshot basis)
        before (when old (compile-definition old))
        next-plan (compile-definition definition)
        owned (set (vals (:bindings before)))]
    (when old (compatible! old before next-plan definition))
    {:columns (installation-tx @snapshot (:native next-plan) owned)
     :tx [:db.fn/call installation-tx (:native next-plan) owned]}))

(defn- source-text [definition]
  ;; Receipts bind the bytes. Retrying a decoded plan must not depend on
  ;; how the transport iterated its keyword maps or requirement sets.
  (let [ordered (walk/postwalk (fn [x]
                                 (cond (map? x) (into (sorted-map) x)
                                       (set? x) (into (sorted-set) x)
                                       :else x))
                               definition)
        text (binding [*print-length* nil *print-level* nil *print-meta* false]
               (pr-str ordered))]
    (check (= definition (edn/read-string text)) :invalid)
    text))

(defn operations
  "Bind one Memory. with-access runs the thunk under the host's current
   access fence, including on receipt retries. Never give SCI the connection."
  [conn actor with-access]
  {:discover
   (fn [revision]
     (with-access :read
       (fn []
         (let [snapshot (atom @conn)
               basis (or revision (files/head snapshot))
               definition (read-definition snapshot basis)]
           (cond-> {:basis basis :definition definition}
             definition (assoc :memberships (:memberships (compile-definition definition))))))))
   :preview
   (fn [schema renames]
     (with-access :read
       (fn []
         (let [snapshot (atom @conn)
               basis (files/head snapshot)
               previous (:ids (read-definition snapshot basis))
               _ (validate! schema)
               names (names-of schema)
               _ (check (and (map? renames) (every? names (keys renames))
                             (every? #(contains? previous %) (vals renames))) :invalid-rename)
               ids (into {} (for [k names]
                              [k (or (get previous (get renames k k)) (random-uuid))]))
               definition {:schema schema :ids ids}]
           {:basis basis :definition definition
            :columns (mapv :db/ident (:columns (prepare snapshot basis definition)))}))))
   :install!
   (fn [command {:keys [basis definition]}]
     (with-access :install
       (fn []
         (check (= #{:schema :ids} (set (keys definition))) :invalid)
         (files/commit-source!
          conn actor {:command command :path path :basis basis :text (source-text definition)}
          (fn [snapshot]
            (let [{:keys [tx]} (prepare snapshot basis definition)]
              (fn [_] [tx])))))))})
