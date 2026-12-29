(ns is.simm.schema.managed-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [datahike.versioning :as v]
            [is.simm.desktop.files :as files]
            [is.simm.schema.crm :as crm]
            [is.simm.schema.crm-test]
            [is.simm.schema.managed :as managed]
            [is.simm.schema.writer :as writer]
            [katzen.acset.datahike :as kd])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(defn- discover [conn revision]
  (let [basis (or revision (files/head conn))]
    {:basis basis :definition (managed/read-definition (atom @conn) basis)}))

(defn- preview
  "What `schema` would install. `renames` maps a new name to the old one."
  [conn schema renames]
  (let [{:keys [basis definition]} (discover conn nil)
        definition {:schema schema
                    :ids (into {} (for [k (managed/names-of schema)]
                                    [k (get-in definition [:ids (get renames k k)] (random-uuid))]))}]
    {:basis basis :definition definition
     :columns (mapv :db/ident (:columns (managed/prepare (atom @conn) basis definition)))}))

(defn- install! [conn command {:keys [basis definition]}]
  (writer/install! conn "reviewer" {:command command :basis basis} definition))

(defn- save-record! [conn command basis id record]
  (writer/save-page! conn "reviewer" {:command command :basis basis :path (managed/record-path id)} record))

(defn- record [conn revision id]
  (let [{:keys [basis definition]} (discover conn revision)]
    (managed/read-record (atom @conn) basis id definition)))

(defn- exercise [main cfg]
  (let [trial (assoc cfg :branch :trial)
        original (files/head main)]
    (v/branch! main :db :trial)
    (let [c (d/connect trial)
          preview (partial preview c)
          install! (partial install! c)
          discover (partial discover c)
          id (str (random-uuid))]
      (try
        (let [plan (preview crm/schema {})
              email-id (get-in plan [:definition :ids :person/email])
              email (keyword "simmis.property" (str "p-" email-id))
              _ (is (= original (files/head c)))
              _ (is (nil? (get (d/schema @c) email)))
              result (install! id plan)
              first-rev (get-in result [:receipt :revision])
              after (discover nil)
              updated (-> crm/schema
                          (assoc-in [:attrs 1 :name] :person/contact)
                          (update :attrs conj {:name :person/region :dom :person :codom :String}))
              change (preview updated {:person/contact :person/email})
              second-id (str (random-uuid))]
          (is (= first-rev (:basis after)))
          (is (= (:definition plan) (:definition after)))
          (is (= :db.type/string (get-in (d/schema @c) [email :db/valueType])))
          (is (= #{:person :party :customer}
                 (get-in (managed/compile-definition (:definition after)) [:memberships :customer])))
          (is (= 1 (count (:columns change))))
          (is (= email-id (get-in change [:definition :ids :person/contact])))
          (is (= :migration-required (refusal #(preview (assoc-in crm/schema [:attrs 1 :codom] :Long) {}))))
          (is (= :migration-required (refusal #(preview (assoc-in crm/schema [:attrs 1 :required] true) {}))))
          (is (= :migration-required (refusal #(preview (assoc-in crm/schema [:requires :customer] #{:party}) {}))))
          (is (= :migration-required (refusal #(preview (update crm/schema :attrs pop) {}))))
          (is (= :invalid (refusal #(files/save! c "reviewer" {:path managed/path}))))
          (is (= :stale (refusal #(install! second-id plan))))
          (is (= :conflict (refusal #(install! id change))))
          (d/transact c [{:db/id -1 email "a@example.test"}])
          ;; The first check precedes staging, the second occurs in the
          ;; publication transaction after the ref and receipt were proposed.
          (let [calls (atom 0)
                planner kd/schema-tx]
            (with-redefs [kd/schema-tx (fn [db schema]
                                         (when (= 2 (swap! calls inc))
                                           (throw (ex-info "Injected interruption" {})))
                                         (planner db schema))]
              (is (thrown? Exception (install! second-id change))))
            (is (= 2 @calls))
            (is (= after (discover nil)))
            (is (not (files/receipt c "reviewer" second-id)))
            (is (nil? (get (d/schema @c) (first (:columns change))))))
          (install! second-id change)
          (is (= #{"a@example.test"} (set (d/q '[:find [?v ...] :in $ ?a :where [?e ?a ?v]] @c email))))
          (is (= result (install! id (assoc plan :definition (:definition (discover first-rev))))))
          (let [proposed (preview (update updated :attrs conj
                                          {:name :person/nickname :dom :person :codom :String}) {})
                foreign (first (:columns proposed))]
            (d/transact c [{:db/ident foreign :db/valueType :db.type/string
                            :db/cardinality :db.cardinality/one :db/index true}])
            (is (= :binding-occupied (refusal #(install! (str (random-uuid)) proposed)))))
          (is (= after (discover first-rev)))
          (is (= (:definition change) (:definition (discover nil))))
          (is (= original (files/head main)))
          (is (nil? (get (d/schema @main) email)))
          (is (nil? (managed/read-definition (atom @main) original))))
        (finally (d/release c))))
    (let [c (d/connect trial)]
      (try
        (is (uuid? (get-in (discover c nil) [:definition :ids :person/region])))
        (finally (d/release c))))))

(defn- projection [db]
  ;; Compare logical values across DBs with unrelated physical entity IDs.
  (set (for [[id a v] (d/q '[:find ?id ?a ?v
                              :where [?e :simmis.row/id ?id] [?e ?a ?v]] db)]
         [id a (if (= :db.type/ref (get-in (d/schema db) [a :db/valueType]))
                 (:simmis.row/id (d/entity db v)) v)])))

(defn- replay-history [main cfg]
  (let [plan (preview main crm/schema {})
        ids (get-in plan [:definition :ids])
        command #(str (random-uuid))
        a (random-uuid) b (random-uuid) deal (random-uuid)
        alice {:roles #{(ids :customer) (ids :partner)}
               :values {(ids :party/name) "Alice" (ids :person/email) "a@example.test"
                        (ids :partner/regions) ["ON" "BC"] (ids :partner/status) "Active"}
               :body "# Alice\n\nExact body.\r\n"}
        company {:roles #{(ids :company)} :values {(ids :party/name) "B"} :body ""}
        agreement {:roles #{(ids :agreement)}
                   :values {(ids :agreement/client) a (ids :agreement/supplier) b
                            (ids :agreement/year) 2026} :body "Contract"}
        save #(save-record! main (command) (files/head main) %1 %2)]
    (install! main (command) plan)
    (save a alice)
    (save b company)
    (save deal agreement)
    (let [basis (files/head main)
          old (projection @main)
          rebuilt #(managed/reconstruct (atom @main) %)
          change (-> crm/schema (assoc-in [:attrs 1 :name] :person/contact))
          edit (-> alice (update :roles disj (ids :partner))
                   (update :values dissoc (ids :partner/regions) (ids :partner/status))
                   (assoc-in [:values (ids :person/email)] "new@example.test"))]
      (is (seq old))
      (let [attr (get-in (rebuilt basis) [:plan :bindings :agreement/client])]
        (is (= a (get-in (d/entity @main [:simmis.row/id deal]) [attr :simmis.row/id]))))
      (is (= old (projection (:db (rebuilt basis)))))
      (is (= alice (record main basis a)))
      (is (= :invalid-value (refusal #(save b (assoc company :roles #{(ids :person)})))))
      (is (= :invalid-list (refusal #(save a (assoc-in alice [:values (ids :partner/regions)] ["BC" "BC"])))))
      (is (= basis (files/head main)))
      (v/branch! main :db :other)
      (install! main (command) (preview main change {:person/contact :person/email}))
      (is (= "a@example.test" (get-in (rebuilt (files/head main)) [:world a :values :person/contact])))
      (is (= :stale (refusal #(save-record! main (command) basis a edit))))
      (save a edit)
      (is (not= old (projection @main)))
      (is (= (projection @main) (projection (:db (rebuilt (files/head main))))))
      (is (= old (projection (:db (rebuilt basis)))))
      (is (= "a@example.test" (get-in (rebuilt basis) [:world a :values :person/email])))
      (let [fork (d/connect (assoc cfg :branch :other))]
        (try
          (is (= old (projection @fork)))
          (let [row (assoc-in alice [:values (ids :partner/regions)] ["BC"])]
            (save-record! fork (command) basis a row)
            (is (= row (record fork nil a)))
            (is (= (projection @fork)
                   (projection (:db (managed/reconstruct (atom @fork) (files/head fork)))))))
          (finally (d/release fork))))
      (is (= edit (record main nil a)))
      (let [current (projection @main)
            roles (get-in (rebuilt basis) [:plan :bindings :partner/regions])]
        (is (nil? (get (d/entity @main [:simmis.row/id a]) roles)))
        (is (not (contains? (:simmis.row/type (d/entity @main [:simmis.row/id a])) (ids :partner))))
        {:past old :basis basis :current current :alice a :before alice :after edit}))))

(deftest isolated-schema-publication
  (let [root (.toFile (Files/createTempDirectory "managed" (make-array FileAttribute 0)))
        cfg {:store {:backend :file :id (random-uuid) :path (str (io/file root "db"))}
             :schema-flexibility :write :keep-history? true}]
    (try
      (d/create-database cfg)
      (let [main (d/connect cfg)
            {:keys [past basis current alice before after]}
            (try
              (files/install! main)
              (files/save! main "reviewer" {:basis "empty" :command (str (random-uuid))
                                            :path "Alice.md" :text "Contact notes"})
              (exercise main cfg)
              (replay-history main cfg)
              (finally (d/release main)))
            reopened (d/connect cfg)]
        (try
          (let [view #(managed/reconstruct (atom @reopened) %)
                latest (view (files/head reopened))
                original (view basis)]
            (is (= past (projection (:db original))))
            (is (= current (projection @reopened) (projection (:db latest))))
            (is (= before (get-in original [:rows alice])))
            (is (= after (get-in latest [:rows alice]))))
          (finally (d/release reopened))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(deftest what-two-sides-did-to-a-schema
  (let [base {:schema {:name :Memory :objects [:task] :requires {} :attr-types [:String] :homs [] :equations []
                       :attrs [{:name :task/state :dom :task :codom :String :choices ["open" "done"]}]}
              :ids {:task 1 :task/state 2}}
        add (fn [definition k id] (-> definition (update-in [:schema :objects] conj k) (assoc-in [:ids k] id)))
        choice (fn [definition c] (update-in definition [:schema :attrs 0 :choices] conj c))
        label (fn [definition l] (assoc-in definition [:schema :attrs 0 :label] l))]
    (is (= (-> base (add :boat 3) (add :crew 4)) (managed/merged base (add base :boat 3) (add base :crew 4))))
    (is (= (-> base (choice "late") (choice "lost")) (managed/merged base (choice base "late") (choice base "lost"))))
    (is (= (-> base (label "State") (add :crew 4)) (managed/merged base (add base :crew 4) (label base "State"))))
    (is (= base (managed/merged nil base base)))
    (is (nil? (managed/merged base (label base "State") (label base "Status"))))
    (is (nil? (managed/merged base (add base :boat 3) (add base :boat 4))) "a type of the same name is another one")))
