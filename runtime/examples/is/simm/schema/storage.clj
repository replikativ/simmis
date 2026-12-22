(ns is.simm.schema.storage
  "Disposable Datahike probe. Never opens the desktop or its Memory."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [datahike.api :as d]
            [datahike.query :as query]
            [datahike.versioning :as v]
            [is.simm.desktop.properties :as properties]
            [is.simm.schema.crm :as crm]
            [katzen.acset.datahike :as kd])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def common
  [{:db/ident :row/definition :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :row/id :db/valueType :db.type/string :db/cardinality :db.cardinality/one
    :db/unique :db.unique/identity}
   {:db/ident :row/path :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :row/version :db/valueType :db.type/string :db/cardinality :db.cardinality/one
    :db/index true}
   {:db/ident :row/type :db/valueType :db.type/keyword :db/cardinality :db.cardinality/many
    :db/index true}])

(defn- fixed-field [{:keys [name codom cardinality]}]
  {:id (str name) :type (case codom :String "text" :Long "integer" "ref")
   :many (= :many cardinality)})

(defn- encode [mode bindings id {:keys [types fields values]} version]
  (let [base {:row/id id :row/type types :row/version version :row/path (str id ".md")}]
    (if (not= mode :native)
      (into [base]
            (properties/facts version
              {:schema "crm" :record id :fields (mapv fixed-field fields)
               :values (into {} (map (fn [[k v]] [(str k) (if (set? v) (vec (sort v)) v)]) values))}))
      [(reduce (fn [m {:keys [name codom]}]
                 (if-let [v (values name)]
                   (assoc m (bindings name)
                          (case codom (:String :Long) v [:row/id v]))
                   m)) base fields)])))

(defn- fixture [n]
  (into crm/contacts
        (mapcat (fn [i]
                  (let [id (str "p" i)]
                    [[id {:roles #{:customer}
                          :values {:party/name id :person/email (str id "@example.test")
                                   :customer/status (if (zero? (mod i 100)) "Active" "Trial")}}]
                     [(str "deal" i) {:roles #{:agreement}
                                      :values {:agreement/client id :agreement/supplier "b"
                                               :agreement/year 2026}}]])))
        (range n)))

(defn- queries [mode {:keys [bindings]}]
  (let [email (bindings :person/email)
        client (bindings :agreement/client)
        status (bindings :customer/status)
        incoming #(d/q '[:find ?id :where [?f :property/ref "a"]
                         [?f :property/field ":agreement/client"] [?f :property/path ?id]
                         [?f :property/content ?c] [?e :row/id ?id] [?e :row/version ?c]] %)]
    (if (not= mode :native)
      {:point #(d/q '[:find ?v :where [?p :row/id "a"] [?p :row/version ?c]
                      [?f :property/content ?c] [?f :property/path "a"]
                      [?f :property/field ":person/email"] [?f :property/text ?v]] %)
       :reverse incoming
       :targeted incoming
       :join #(d/q '[:find ?id ?deal :where [?f :property/text "Active"]
                     [?f :property/field ":customer/status"] [?f :property/path ?id]
                     [?f :property/content ?c] [?p :row/id ?id] [?p :row/version ?c]
                     [?p :row/type :person] [?link :property/ref ?id]
                     [?link :property/field ":agreement/client"] [?link :property/path ?deal]
                     [?link :property/content ?v] [?r :row/id ?deal] [?r :row/version ?v]] %)}
      {:point #(d/q '[:find ?v :in $ ?email :where [?p :row/id "a"] [?p ?email ?v]] % email)
       :reverse #(d/q '[:find ?id :in $ ?client :where [?p :row/id "a"] [?e ?client ?p]
                        [?e :row/id ?id]] % client)
       :targeted #(d/q [:find '?id :in '$ '?p :where ['?e client '?p] ['?e :row/id '?id]]
                       % (:db/id (d/entity % [:row/id "a"])))
       :join #(d/q '[:find ?id ?deal :in $ ?status ?client
                     :where [?p ?status "Active"] [?p :row/type :person] [?p :row/id ?id]
                     [?r ?client ?p] [?r :row/id ?deal]] % status client)})))

(defn- timed [f]
  (let [t (System/nanoTime) result (f)]
    [result (/ (- (System/nanoTime) t) 1e6)]))

(defn- ensure! [ok at]
  (when-not ok (throw (ex-info "Storage mismatch" {:at at}))))

(defn- registered-plan [db]
  (crm/plan (edn/read-string (:row/definition (d/entity db [:row/id "definition"])))))

(defn- add-rating! [conn mode kind]
  (let [next-schema (update crm/schema :attrs conj
                            {:name :customer/rating :dom :customer :codom kind})
        plan (crm/plan next-schema)]
    (when (= mode :native) (kd/datahike-acset (:native plan) conn))
    (d/transact conn [{:row/id "definition" :row/definition (pr-str next-schema)}])))

(defn- verify-fork! [conn cfg mode plan point]
  (let [original @conn
        read-email #(ffirst (point %))
        expected "alice@example.test"
        new-email "branch@example.test"
        changed (assoc-in crm/contacts ["a" :values :person/email] new-email)
        alice (get (crm/project plan changed) "a")]
    (v/branch! conn :db :trial)
    (add-rating! conn mode :Long)
    (let [branch (d/connect (assoc cfg :branch :trial))]
      (try
        (add-rating! branch mode :String)
        (d/transact branch (assoc-in (encode mode (:bindings plan) "a" alice "a-v2")
                                     [0 :row/path] "renamed.md"))
        (ensure! (= new-email (read-email @branch)) :trial)
        (ensure! (= "renamed.md" (:row/path (d/entity @branch [:row/id "a"]))) :rename)
        (finally (d/release branch))))
    (ensure! (= expected (read-email original) (read-email @conn)) :isolation)
    (let [trial (v/branch-as-db conn :trial)]
      (ensure! (= new-email (read-email trial)) :reload)
      (ensure! (= #{:customer/rating}
                  (crm/conflicts (registered-plan @conn) (registered-plan trial))) :schema-conflict)
      (ensure! (= plan (registered-plan original)) :original-plan)
      (when (= mode :native)
        (let [attr (crm/ident :customer/rating)
              kind #(get-in (d/schema %) [attr :db/valueType])]
          (ensure! (= [nil :db.type/long :db.type/string]
                      (mapv kind [original @conn trial])) :physical-conflict))))))

(defn- first-reads [cfg plan mode results]
  ;; One fresh connection per operation. OS and JVM caches may still be warm.
  (into {} (for [[k f] (queries mode plan)]
             (let [conn (d/connect cfg)]
               (try
                 (let [[answer ms] (timed #(f @conn))]
                   (ensure! (= answer (results k)) :reopen)
                   [k ms])
                 (finally (d/release conn)))))))

(defn- measure! [mode cfg root plan world iterations]
  (d/create-database cfg)
  (let [conn (d/connect cfg)
        qs (queries mode plan)]
    (try
      (d/transact conn common)
      (d/transact conn [{:row/id "definition" :row/definition (pr-str crm/schema)}])
      (if (not= mode :native)
        (d/transact conn
                    (if (= mode :indexed)
                      (mapv (fn [a]
                              (cond-> a
                                (#{:property/text :property/path :property/content} (:db/ident a))
                                (assoc :db/index true)))
                            properties/schema)
                      properties/schema))
        (kd/datahike-acset (:native plan) conn))
      ;; Seed both sides identically so native lookup refs are resolved.
      (d/transact conn (mapv #(hash-map :row/id %) (keys world)))
      (let [[_ ms] (timed #(d/transact conn
                            (into [] (mapcat (fn [[id row]]
                                               (encode mode (:bindings plan) id row (str id "-v1"))))
                                  world)))
            db @conn
            bytes (reduce + (map #(.length %) (filter #(.isFile %) (file-seq root))))
            datoms (count (d/datoms db :eavt))
            results (into {} (for [[k f] qs] [k (f db)]))
            median (into {} (for [[k f] qs]
                              (do (dotimes [_ 4] (f db))
                                  [k (nth (sort (repeatedly iterations #(second (timed (fn [] (f db))))))
                                          (quot iterations 2))])))]
        (ensure! (= #{:person :party :customer :partner}
                    (set (:row/type (d/entity db [:row/id "a"])))) :types)
        (ensure! (= #{"BC" "ON"}
                    (if (= mode :native)
                      (set (get (d/entity db [:row/id "a"]) (crm/ident :partner/regions)))
                      (set (d/q '[:find [?v ...] :where [?f :property/path "a"]
                                  [?f :property/field ":partner/regions"] [?f :property/text ?v]] db))))
                 :many)
        (ensure! (= #{["alice@example.test"]} (:point results)) :email)
        (ensure! (= #{["ab"] ["ac"]} (:reverse results) (:targeted results)) :reverse)
        (ensure! (= (set (for [[id row] world
                               :let [p (get-in row [:values :agreement/client])]
                               :when (= "Active" (get-in world [p :values :customer/status]))]
                           [p id])) (:join results)) :selective)
        (verify-fork! conn cfg mode plan (:point qs))
        {:results results :rows (count world) :encode-write-ms ms
         :datoms datoms :bytes bytes :warm-ms median})
      (finally (d/release conn)))))

(defn compare-bindings [n iterations modes]
  (let [plan (crm/plan crm/schema)
        world (crm/project plan (fixture n))
        result (mapv (fn [mode]
                       (let [root (.toFile (Files/createTempDirectory "crm" (make-array FileAttribute 0)))
                             cfg {:store {:backend :file :id (random-uuid) :path (.getPath (io/file root "db"))}
                                  :keep-history? true :schema-flexibility :write}]
                         (try
                           (let [r (measure! mode cfg root plan world iterations)]
                             (prn mode (assoc (dissoc r :results) :reopen-ms
                                              (first-reads cfg plan mode (:results r))))
                             (:results r))
                           (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))
                     modes)]
    (ensure! (apply = result) :parity)))

(defn -main [& [n]]
  (try
    (binding [query/*query-result-cache?* false]
      (compare-bindings 5 3 [:fixed :native])
      (compare-bindings (parse-long (or n "500")) 11 [:native :fixed :indexed :indexed :fixed :native]))
    (println "Parity and branch checks passed")
    (System/exit 0)
    (catch Throwable t (.printStackTrace t) (System/exit 1))))
