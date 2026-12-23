(ns is.simm.desktop.wiki-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.collections :as coll]
            [is.simm.desktop.draft :as draft]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.wiki :as wiki]
            [is.simm.memory-query :as graph]
            [is.simm.schema.crm :as crm]
            [is.simm.schema.managed :as managed]
            [yggdrasil.adapters.geschichte :as gy]
            [yggdrasil.protocols :as p]
            [jsonista.core :as json])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(deftest named-edits-travel-through-archived-proposals
  (let [root (.toFile (Files/createTempDirectory "wiki" (make-array FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [command #(hash-map :memory c/memory :generation 1 :room c/room
                                   :basis (files/head conn) :command (str (random-uuid)))
                path (str "Entities/" (random-uuid) ".md")
                submit #(draft/suggest! conn "agent" {:generation 1}
                                        (assoc (command) :path path :kind %1 :text (json/write-value-as-string %2)))
                adopt #(draft/publish-workspace! conn "owner" % nil)
                _ (coll/write! conn "owner" (assoc (command) :op :install-crm :path "Schema/managed.edn"))
                empty-cut (files/head conn)
                create (submit "create" {:roles ["partner" "customer"]
                                         :set {"party/name" "Elena" "partner/regions" ["North" "East"]}
                                         :body "Keep [[Notes]]."})]
            (let [route {:room c/room :memory c/memory :generation 1}
                  basis (wiki/query conn route)
                  command (str (random-uuid))
                  request (wiki/proposal route basis command
                                         {:roles #{:person} :set {:party/name "Dana"}
                                          :card [:person/email]})]
              (is (= (str "Entities/" command ".md") (:path request)))
              (is (= "create" (:kind request)))
              (is (string? (:text (wiki/prepare conn request)))))
            ;; An agent can submit a matter and its new client together.
            ;; The preview transaction must not depend on their ordering.
            (let [definition (managed/read-definition conn empty-cut)
                  ids (:ids definition)
                  client (random-uuid)
                  matter (random-uuid)
                  person {:roles #{(ids :person)} :body "" :values {(ids :party/name) "Maya"}}
                  case-row {:roles #{(ids :matter)} :body ""
                            :values {(ids :matter/title) "Initial" (ids :matter/client) client}}
                  attr (get-in (managed/compile-definition definition) [:bindings :matter/client])]
              (is (thrown? clojure.lang.ExceptionInfo
                           (managed/record-changes conn empty-cut {matter case-row})))
              (doseq [rows [(array-map matter case-row client person) (array-map client person matter case-row)]]
                (let [db (d/db-with @conn (managed/record-changes conn empty-cut rows))]
                  (is (= client (get-in (d/entity db [:simmis.row/id matter]) [attr :simmis.row/id]))))))
            (is (= empty-cut (files/head conn)))
            (is (empty? (:rows (wiki/query conn {}))))
            (adopt create)
            (let [basis (files/head conn)
                  patch (submit "patch" {:set {"customer/status" "Active"} :append "Call Friday."})
                  active #(wiki/query conn {:as-type "customer" :property "customer/status" :equals "Active"})]
              (is (empty? (:rows (active))))
              (adopt patch)
              (adopt patch)
              (is (= ["Elena"] (mapv :title (:rows (active)))))
              (is (= ["North" "East"] (get-in (wiki/query conn {:path path}) [:values "partner/regions"])))
              (is (= "Keep [[Notes]].\n\nCall Friday." (:body (wiki/query conn {:path path}))))
              (is (= "Keep [[Notes]]." (:body (wiki/query conn {:path path :revision basis}))))
              (is (thrown? Exception (submit "patch" {:card ["matter/client"]})))
              (is (thrown? Exception (submit "patch" {:card ["party/name" "party/name"]})))
              (is (thrown? Exception (submit "patch" {:clear ["party/name"] :set {"party/name" "Other"}})))
              (with-redefs [managed/reconstruct (fn [& _] (throw (Exception. "Full historical reconstruction")))]
                (let [preview (get-in (coll/browse conn {:compact true :revision basis :path path})
                                      [:document :domain :record])]
                  (is (= "Elena" (:title preview)))
                  (is (not (contains? preview :body)))))
              (is (thrown? Exception (submit "create" {:roles ["person"]})))
              (is (thrown? Exception (submit "patch" {:clear ["party/name"]})))
              (is (thrown? Exception (submit "patch" {:set {"bad/key" "A"}})))
              (is (thrown? Exception (submit "patch" {:set {"matter/client" (str (random-uuid))}})))
              (let [other (submit "patch" {:append "Do not publish."})]
                (adopt (submit "patch" {:clear ["customer/status"]}))
                (is (empty? (:rows (active))))
                (is (thrown? Exception (adopt other)))
                (is (= "Keep [[Notes]].\n\nCall Friday." (:body (wiki/query conn {:path path})))))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(deftest saved-pages-share-identity-and-preserve-history
  (let [root (.toFile (Files/createTempDirectory "page" (make-array FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [cmd #(str (random-uuid))
                {:keys [install! preview save-record!]} (managed/operations conn "owner" (fn [_ f] (f)))
                plan (preview crm/schema {})
                {:keys [ids] :as definition} (:definition plan)
                id (random-uuid)
                path (managed/record-path id)
                body "# Notes\r\n\r\nSee [[Other|notes]].\n---\n"
                original {:roles #{(ids :customer) (ids :partner)}
                          :values {(ids :party/name) "Elena" (ids :partner/status) "yes"}
                          :card [(ids :partner/status)] :body body}
                old (str "```simmis-record\n" (managed/source-text (dissoc original :body)) "\n```\n" body)
                newer (assoc-in original [:values (ids :customer/status)] "Active")
                save #(save-record! (cmd) (files/head conn) id %)]
            (install! (cmd) plan)
            (with-redefs [managed/record-text (fn [_ _ _] old)] (save original))
            (let [prior (files/head conn)]
              (is (= original (managed/read-record conn prior id)))
              (save newer)
              (let [head (files/head conn)
                    source (files/source conn path head)
                    page (d/entity @conn [:kg/id id])]
                (is (= newer (managed/submitted-record definition id source)))
                (is (thrown? Exception (managed/submitted-record definition id old)))
                (is (thrown? Exception (managed/submitted-record definition id
                                          (.replace source "party.name" "unrelated"))))
                (is (= old (files/source conn path prior)))
                (is (= original (managed/read-record conn prior id)))
                (is (= newer (managed/read-record conn head id)))
                (is (= source (get-in (coll/browse conn {:path path}) [:document :record-source])))
                (is (.startsWith source (str "---\nsimmis-id: " id "\n")))
                (is (.contains source "partner.status: \"yes\""))
                (is (.contains source "customer.status: \"Active\""))
                (is (.endsWith source body))
                (is (= path (:kg/page page)))
                (is (= (:roles newer) (set (:kg/types page))))
                (is (= (set (keys (:values newer))) (set (:kg/properties page))))
                (is (= id (:simmis.row/id (d/entity @conn [:simmis.row/id id]))))
                (is (= ["Other"] (files/links conn head path)))
                (doseq [bad [(.replace source (str id) (str (random-uuid)))
                             (.replace source "partner.status" "customer.status")
                             (.replace source "  card:" "  card: []\n  extra:")
                             (.replace source "party.name:" "unbound: 1\nparty.name:")
                             (.replace source "partner.status: \"yes\"" "partner.status: yes")
                             (.replace source (str (ids :party)) (str (ids :customer)))]]
                  (is (thrown? Exception (managed/parse-record definition id bad)))))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(defn- submitted-batch [conn rows]
  (let [basis (files/head conn)
        overlay (p/overlay (gy/create conn {:system-name "memory"}) {})
        sources (into {} (map (juxt :path :text)) rows)]
    (try
      (let [child (gy/connection overlay)
            cmd {:basis basis :command (str (random-uuid)) :path (ffirst sources)}]
        (files/publish-files! child "agent" cmd (fn [_] [sources (constantly [])]))
        (draft/archive (:command cmd) (gy/workspace-id overlay)
                       {:memories [{:id c/memory :rights #{:read :propose}}]}
                       [{:memory c/memory :parent conn :before conn :after child :basis basis
                         :revision (files/head child) :unadopted (vec (keys sources))}]))
      (finally (p/discard! overlay)))))

(defn- linked-claims [db fields reference]
  (d/q '[:find ?party-id ?claim-id ?label
         :in $ $ref % ?fields
         :where
         (property ?claim ?fields :claim/party ?party)
         [?party :simmis.row/id ?party-id]
         [?claim :simmis.row/id ?claim-id]
         (claim-evidence ?claim ?fields ?source ?iri ?version)
         [$ref ?entry :ref/iri ?iri]
         [$ref ?entry :ref/version ?version]
         [$ref ?entry :ref/label ?label]]
       db reference graph/rules fields))

(deftest evidence-and-references-travel-as-one-cut
  (let [root (.toFile (Files/createTempDirectory "evidence" (make-array FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [cmd #(hash-map :command (str (random-uuid)) :basis (files/head conn)
                               :path managed/path :memory c/memory :generation 1 :op %)
                _ (coll/write! conn "owner" (cmd :install-crm))
                _ (coll/write! conn "owner" (cmd :install-evidence))
                basis (files/head conn)
                [company other claim source] (repeatedly 4 random-uuid)
                row (fn [id role values] {:path (managed/record-path id) :kind "create"
                                          :edit {:roles [role] :set values}})
                iri "https://dbpedia.org/resource/Example"
                items [(row claim "alignment" {"claim/statement" "Possible match"
                                               "claim/status" "unverified" "claim/party" [(str company)]
                                               "claim/sources" [(str source)] "alignment/iri" iri})
                       (row company "company" {"party/name" "Example"})
                       (row other "company" {"party/name" "Example"})
                       (row source "evidence" {"evidence/locator" iri "evidence/revision" "fixture-v1"})]
                edits (mapv #(assoc % :text (json/write-value-as-string (:edit %))) items)
                preview (wiki/preview conn {:kind "batch" :memory c/memory :revision basis
                                            :text (json/write-value-as-string items)})
                prepare #(wiki/prepare-batch conn basis %)
                rows (prepare edits)
                proposal (submitted-batch conn rows)
                read! #(wiki/query conn (assoc %2 :path (managed/record-path %1)))]
            (is (= (map :text rows) (map :text (:files preview))))
            (is (= rows (reverse (prepare (vec (reverse edits))))))
            (is (thrown? Exception (prepare (pop edits))))
            (is (thrown? Exception (prepare (conj edits (first edits)))))
            (is (thrown? Exception (prepare (assoc-in edits [0 :text]
                                            (json/write-value-as-string (assoc-in (:edit (first items))
                                              [:set "claim/sources"] [(str company)]))))))
            (is (= basis (files/head conn)))
            (is (thrown? Exception (read! company {})))
            (draft/publish-workspace! conn "owner" proposal nil)
            (let [rev (files/head conn)
                  tx-time (:published-at (files/publication conn {:revision rev}))
                  commit (str (d/commit-id @conn))
                  definition (managed/read-definition conn rev)
                  change (wiki/proposal {:memory c/memory :generation 1}
                                        {:revision rev :path (managed/record-path claim)}
                                        (str (random-uuid)) {:set {:claim/party [(str other)]}})
                  incoming (:incoming (read! company {}))]
              (let [binding (:bindings (managed/compile-definition definition))]
                (is (= #{[claim iri "fixture-v1"]}
                       (d/q '[:find ?id ?iri ?revision
                              :in $ ?party ?subject ?external ?sources ?version
                              :where
                              [?p :simmis.row/id ?party]
                              [?c ?subject ?p]
                              [?c :simmis.row/id ?id]
                              [?c ?external ?iri]
                              [?c ?sources ?s]
                              [?s ?version ?revision]]
                            @conn company (binding :claim/party) (binding :alignment/iri)
                            (binding :claim/sources) (binding :evidence/revision)))))
              (is (= [(str claim)] (mapv :id incoming)))
              (is (= ["claim/party"] (mapv :property incoming)))
              (is (= (str (get-in definition [:ids :claim/party])) (:field-id (first incoming))))
              (is (= #{(str company) (str source)} (set (map :id (:outgoing (read! claim {}))))))
              (is (empty? (:incoming (read! other {}))))
              (is (= iri (get-in (read! claim {}) [:values "alignment/iri"])))
              (is (= incoming (vec (coll/incoming (:db (managed/reconstruct conn rev)) definition
                                                   (managed/compile-definition definition) company))))
              (draft/publish-workspace! conn "owner" (draft/suggest! conn "owner" {:generation 1} change) nil)
              ;; An IRI alone does not select an edition. Reassigning the
              ;; claim must not change the subject at the previous commit.
              (files/with-store root c/other-memory
                (fn [reference]
                  (d/transact reference
                    (mapv #(hash-map :db/ident % :db/valueType :db.type/string
                                     :db/cardinality :db.cardinality/one)
                          [:ref/iri :ref/version :ref/label]))
                  (d/transact reference [{:ref/iri iri :ref/version "fixture-v1" :ref/label "Original"}
                                         {:ref/iri iri :ref/version "fixture-v2" :ref/label "Later"}
                                         {:ref/iri "another" :ref/version "fixture-v1" :ref/label "Other"}])
                  (let [fields (:bindings (managed/compile-definition definition))
                        prior (d/commit-as-db @conn (parse-uuid commit))]
                    (is (= #{[company claim "Original"]} (linked-claims prior fields @reference)))
                    (is (= #{[other claim "Original"]} (linked-claims @conn fields @reference)))
                    (is (empty? (linked-claims @conn (dissoc fields :claim/sources) @reference))))))
              (is (empty? (:incoming (read! company {}))))
              (is (= incoming (:incoming (read! other {}))))
              (with-redefs [managed/reconstruct (fn [& _] (throw (Exception. "Full scan")))]
                (doseq [selector [{:revision rev} {:as-of tx-time} {:db-commit commit}]]
                  (is (= incoming (:incoming (read! company selector)))))
                (is (thrown? Exception (read! company {:revision rev :as-of tx-time})))
                (is (empty? (:incoming (read! other {:revision rev})))))
              (is (thrown? Exception (prepare edits)))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))
