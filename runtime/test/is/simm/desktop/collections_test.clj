(ns is.simm.desktop.collections-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.company :as c]
            [clojure.string :as str]
            [is.simm.desktop.arrange :as arrange]
            [is.simm.desktop.block-editor :as block]
            [is.simm.desktop.collections :as coll]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.memory-query :as mq]
            [is.simm.desktop.wiki :as wiki]
            [jsonista.core :as json])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(deftest crm-in-a-regular-memory
  (let [root (.toFile (Files/createTempDirectory "collections" (make-array FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [schema "Schema/managed.edn"
                command #(hash-map :command (str (random-uuid)) :memory c/memory :generation 1 :basis (files/head conn))
                write! #(coll/write! conn "editor" %)
                _ (files/save! conn "editor" (assoc (command) :path "Note.md" :text "Source"))
                install (assoc (command) :op :install-crm :path schema)
                ack (write! install)
                read! #(get-in (coll/browse conn %) [:document :domain])
                domain (read! {:path schema})
                field #(some (fn [f] (when (= [%1 %2] [(:role f) (:label f)]) (:id f))) (:fields domain))
                name-id (field "party" "Name")
                status (field "customer" "Status")
                path (str "Entities/" (random-uuid) ".md")
                create (assoc (command) :op :save-entity :path path
                              :text (json/write-value-as-string {:roles ["customer" "partner"]
                                                                :values {name-id "Alice" status "Active"}
                                                                :body "See [[Note#Section|details]]"}))
                saved (write! create)
                view "Collections/Active customers.edn"
                filter-cmd (assoc (command) :path view :op :save-collection
                                  :as-type "customer" :property status :equals "Active")]
            (is (= {} (:options (read! {:path schema}))))
            (is (= ["Alice"] (mapv :title (get-in (read! {:path schema :editing-roles "matter"
                                                          :reference-search "lic"}) [:options "party"]))))
            (is (empty? (get-in (read! {:path schema :editing-roles "matter"
                                        :reference-search "Bob"}) [:options "party"])))
            (is (= "Alice" (get-in (read! {:path schema}) [:table :rows 0 :title])))
            (is (= [path] (:backlinks (files/browse conn {:path "Note.md"}))))
            (is (= [{:path "Note.md"}] (:files (coll/browse conn {:path path}))))
            (doseq [bad [(str (:text create) " {}")
                         (str "{\"body\":\"unexpected\"," (subs (:text create) 1))]]
              (let [cmd (merge create (command) {:text bad})]
                (is (thrown? Exception (write! cmd)))
                (is (not (files/receipt conn "editor" (:command cmd))))))
            (is (= saved (write! create)))
            (is (= ack (write! install)))
            (is (thrown? Exception (write! (assoc create :generation 2))))
            (is (thrown? Exception (files/save! conn "editor" (assoc (command) :path path :text "raw"))))
            (is (:receipt (write! filter-cmd)))
            (is (= ["Alice"] (mapv :title (get-in (read! {:path view}) [:table :rows]))))
            (is (= "Alice" (get-in (read! {:path path}) [:record :title])))
            (let [install! #(write! (merge (command) {:op :extend-crm :path schema} %))
                  role {:as-type "customer" :property "subscriber" :kind "type"}]
              (is (:receipt (install! role)))
              (is (thrown? Exception (install! role)))
              (is (:receipt (install! {:as-type "person" :property "mentor" :kind "ref" :target "person"})))
              (let [cols (get-in (read! {:path schema :as-type "subscriber"}) [:table :columns])]
                (is (= #{"Name" "Email" "Status" "Mentor"} (set (map :label cols))))))
            (is (empty? (get-in (read! {:path schema :revision (get-in ack [:receipt :revision])}) [:table :rows])))
            (testing "A historical listing keeps the name at that revision"
              (let [revision (files/head conn)
                    listed (fn [r] (get-in (coll/name-records conn (files/browse conn {:folder "Entities" :revision r}))
                                            [:files 0 :title]))]
                (write! (merge create (command) {:text (str/replace (:text create) "Alice" "Alicia")}))
                (is (= "Alicia" (listed nil)))
                (is (= "Alice" (listed revision))))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(deftest every-kind-of-property
  (let [root (.toFile (Files/createTempDirectory "kinds" (make-array FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [schema "Schema/managed.edn"
                command #(hash-map :command (str (random-uuid)) :memory c/memory :generation 1 :basis (files/head conn))
                write! #(coll/write! conn "editor" (merge (command) {:path schema} %))
                reason #(try (write! %) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))
                domain #(get-in (coll/browse conn (merge {:path schema} %)) [:document :domain])
                add {:op :extend-crm :as-type "agreement"}
                _ (write! {:op :install-crm})
                _ (doseq [[property kind] [["fee" "decimal"] ["ends" "date"] ["signed" "boolean"]]]
                    (is (:receipt (write! (assoc add :property property :kind kind)))))
                stage (assoc add :property "stage" :kind "choice" :choices ["Draft" "Final"])
                _ (write! stage)
                _ (is (= (:fields (domain {})) (:properties (mq/published conn :query-description {}))))
                ids (into {} (map (juxt :key :id)) (:fields (domain {})))
                id (random-uuid)
                path (str "Entities/" id ".md")
                company (str "Entities/" (random-uuid) ".md")
                save (fn [values]
                       {:op :save-entity :path path
                        :text (json/write-value-as-string
                               {:roles ["agreement"] :body "Signed on paper."
                                :values (into {(ids "agreement/client") (subs company 9 45)
                                               (ids "agreement/supplier") (subs company 9 45)
                                               (ids "agreement/year") "2026"}
                                              (for [[k v] values] [(ids (str "agreement/" k)) v]))})})
                values {"fee" "12.50" "ends" "2027-01-31" "signed" "false" "stage" "Draft"}
                shown #(let [saved (get-in (domain {:path path}) [:record :values])]
                         (into {} (for [k (keys values)] [k (saved (ids (str "agreement/" k)))])))
                found (fn [k v] (count (get-in (domain {:as-type "agreement" :property (ids (str "agreement/" k)) :equals v})
                                               [:table :rows])))]
            (write! {:op :save-entity :path company
                     :text (json/write-value-as-string {:roles ["company"] :values {(ids "party/name") "B"} :body ""})})
            (is (:receipt (write! (save values))))
            (is (= values (shown)))
            (is (re-find #"(?m)^agreement.fee: \"12.50\"$" (files/source conn path (files/head conn))))
            (is (= [1 1 0] (map #(found "fee" %) ["12.50" "12.5" "13"])))
            (is (= [1 1 0] (map #(found "signed" %) ["false" "No" "Yes"])))
            (is (= [1 1] [(found "ends" "2027-01-31") (found "stage" "Draft")]))
            (doseq [[k v] [["fee" "12,50"] ["fee" "1e3"] ["ends" "2027-02-29"] ["signed" "maybe"] ["stage" "Sent"]]]
              (is (some? (reason (save (assoc values k v)))) [k v]))
            (is (= values (shown)))
            ;; Choices can be added, also to a property in use. Nothing else changes.
            (is (:receipt (write! (assoc stage :choices ["Final" "Sent"]))))
            (is (= ["Draft" "Final" "Sent"] (:choices (some #(when (= "agreement/stage" (:key %)) %) (:fields (domain {}))))))
            (is (:receipt (write! (save (assoc values "stage" "Sent" "fee" "0.10")))))
            (is (= (assoc values "stage" "Sent" "fee" "0.10") (shown)))
            (is (= :conflict (reason (assoc add :property "fee" :kind "text"))))
            (is (= :invalid (reason (assoc add :property "other" :kind "choice"))))
            ;; The same rows come from the files alone.
            (is (= 1 (count (get-in (domain {:as-type "agreement" :revision (files/head conn)}) [:table :rows])))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(deftest types-from-nothing
  (let [root (.toFile (Files/createTempDirectory "types" (make-array FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [write! #(coll/write! conn "editor" (merge {:command (str (random-uuid)) :memory c/memory :generation 1
                                                           :basis (files/head conn) :path "Schema/managed.edn"} %))
                domain #(get-in (coll/browse conn (merge {:path "Schema/managed.edn"} %)) [:document :domain])
                add (fn [& [property kind as-type more]]
                      (write! (merge {:op :extend-crm :property property :kind kind} (when as-type {:as-type as-type}) more)))]
            (files/save! conn "editor" {:command (str (random-uuid)) :basis "empty" :path "Shed/Drill.md" :text "Green."})
            (is (:receipt (add "tool" "type")))
            (is (:receipt (add "loan" "type")))
            (is (:receipt (add "power-tool" "type" "tool")))
            (is (:receipt (add "price" "decimal" "tool")))
            (is (:receipt (add "tool" "ref" "loan" {:target "tool"})))
            (is (thrown? Exception (add "price" "decimal")))
            (is (= [{:id "tool" :label "Tool" :includes ["tool"]} {:id "loan" :label "Loan" :includes ["loan"]}
                    {:id "power-tool" :label "Power tool" :includes ["power-tool" "tool"]}] (:roles (domain {}))))
            (let [price (some #(when (= "tool/price" (:key %)) (:id %)) (:fields (domain {})))]
              (is (:receipt (write! {:op :save-entity :path "Shed/Drill.md"
                                     :text (json/write-value-as-string {:roles ["power-tool"] :values {price "89.90"}})})))
              (is (= [["Drill" "Shed/Drill.md" ["89.90"]]]
                     (mapv (juxt :title :path #(get-in % [:cells price])) (get-in (domain {:as-type "tool"}) [:table :rows]))))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(deftest any-page-can-have-types
  (let [root (.toFile (Files/createTempDirectory "typed" (make-array FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [schema "Schema/managed.edn"
                command #(hash-map :command (str (random-uuid)) :memory c/memory :generation 1 :basis (files/head conn))
                write! #(coll/write! conn "editor" (merge (command) {:path schema} %))
                save! #(files/save! conn "editor" (merge (command) {:path %1 :text %2}))
                arrange! #(arrange/write! conn "editor" (merge (command) {:op :arrange-files} %))
                reason #(try (%) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))
                text #(files/source conn % (files/head conn))
                domain #(get-in (coll/browse conn (merge {:path schema} %)) [:document :domain])
                typed #(get-in (block/browse conn {:path %}) [:document :typed])
                rows #(mapv (juxt :title :path) (get-in (domain {:as-type %}) [:table :rows]))
                port "Places/Hafen AG.md"
                deal "Deals/Mooring.md"
                plain "---\ntags: [port] # keep\nowner: Kim\n---\n# Hafen\n\nSee [[Mooring]].\n"
                _ (save! port plain)
                _ (save! deal "Paid by the metre.\n")
                _ (write! {:op :install-crm})
                _ (write! {:op :extend-crm :as-type "agreement" :property "fee" :kind "decimal"})
                ids (into {} (map (juxt :key :id)) (:fields (domain {})))
                assign (fn [path roles values & [more]]
                         {:op :save-entity :path path
                          :text (json/write-value-as-string
                                 (merge {:roles roles :values (update-keys values ids)} more))})
                other (str "Entities/" (random-uuid) ".md")]
            (is (and (seq (:roles (typed port))) (nil? (:record (typed port)))) "a plain page can be given types")
            (is (:receipt (write! (assign port ["company"] {"party/name" "Hafen AG"}))))
            (is (str/starts-with? (text port) "---\ntags: [port] # keep\nowner: Kim\nsimmis-id: "))
            (is (str/ends-with? (text port) "\n---\n# Hafen\n\nSee [[Mooring]].\n"))
            (is (= [["Hafen AG" port]] (rows "company")))
            (let [id (get-in (typed port) [:record :id])
                  contract {"agreement/client" id "agreement/supplier" id "agreement/year" "2027" "agreement/fee" "12.50"}
                  before (files/head conn)]
              (is (:receipt (write! (assign deal ["agreement"] contract))))
              (is (= [["Mooring" deal]] (rows "agreement")) "it is called like its page")
              (is (= [{:field "Client" :path deal} {:field "Supplier" :path deal}]
                     (sort-by :field (get-in (block/browse conn {:path port}) [:document :incoming]))))
              ;; The text and its header are edited like any other.
              (is (:receipt (save! deal (str/replace (text deal) "Paid by the metre." "Paid monthly."))))
              (is (:receipt (save! deal (str/replace (text deal) "\"12.50\"" "\"15.00\""))))
              (is (= "15.00" (get-in (typed deal) [:record :values (ids "agreement/fee")])))
              (is (= "Paid monthly.\n" (:body (wiki/query conn {:path deal}))))
              (is (= :invalid-record (reason #(save! deal (str/replace (text deal) "\"15.00\"" "\"a lot\"")))))
              (is (= :required (reason #(save! deal (str/replace (text deal) #"(?m)^(agreement.year: .*|    agreement.year: .*)\n" "")))))
              ;; What others refer to stays, wherever it is moved.
              (is (= :referenced (reason #(arrange! {:kind "delete" :files [{:path port}]}))))
              (is (= :invalid-value (reason #(write! (assign port ["person"] {"party/name" "Hafen AG"})))))
              (is (= :referenced (reason #(write! (assign port [] {})))))
              (is (:receipt (arrange! {:kind "move" :files [{:path port :destination "Harbours/Hafen AG.md"}]})))
              (let [port "Harbours/Hafen AG.md" moved (files/head conn)]
                (is (= [["Hafen AG" port]] (rows "company")))
                (is (= id (get-in (typed port) [:record :id])))
                (is (= [{:title "Hafen AG" :path port}]
                       (distinct (map #(select-keys % [:title :path]) (vals (get-in (typed deal) [:record :references]))))))
                (is (= [["Hafen AG" "Places/Hafen AG.md"]]
                       (mapv (juxt :title :path) (get-in (domain {:as-type "company" :revision before}) [:table :rows]))))
                ;; Its last reference goes, then its types, then all of it comes back.
                (is (:receipt (arrange! {:kind "delete" :files [{:path deal}]})))
                (is (empty? (rows "agreement")))
                (is (:receipt (write! (assign port [] {}))))
                (is (empty? (rows "company")))
                (is (str/starts-with? (text port) "---\ntags: [port] # keep\nowner: Kim\nsimmis-id: "))
                (is (not (str/includes? (text port) "simmis:")))
                (is (= :invalid-value (reason #(arrange! {:kind "restore" :path deal :revision moved}))))
                (is (:receipt (arrange! {:kind "restore" :path port :revision moved})))
                (is (:receipt (arrange! {:kind "restore" :path deal :revision moved})))
                (is (= [["Mooring" deal]] (rows "agreement")))))
            ;; Agents name properties, and can propose types for a plain page or a new one.
            (save! "People/Kim.md" "Likes boats.\n")
            (let [prepare #(wiki/prepare conn {:basis (files/head conn) :path %1 :kind %2 :text (json/write-value-as-string %3)})
                  kim (prepare "People/Kim.md" "patch" {:roles ["person"] :set {"party/name" "Kim"}})]
              (is (str/ends-with? (:text kim) "\n---\nLikes boats.\n"))
              (is (= (:text kim) (:text (prepare "People/Kim.md" "patch" {:roles ["person"] :set {"party/name" "Kim"}}))))
              (is (:receipt (save! "People/Kim.md" (:text kim))))
              (is (= [["Kim" "People/Kim.md"]] (rows "person")))
              (is (:text (prepare "People/Ada.md" "create" {:roles ["person"] :set {"party/name" "Ada"} :body "New."})))
              (is (= :conflict (reason #(prepare "People/Kim.md" "create" {:roles ["person"] :set {"party/name" "Kim"}})))))
            ;; The same id twice, a type from elsewhere, and a new file for a record.
            (is (= :conflict (reason #(save! "Copy.md" (text "People/Kim.md")))))
            (is (:receipt (save! "Import.md" (str "---\nsimmis-id: " (random-uuid) "\nsimmis:\n  version: 1\n  types: [\"" (random-uuid) "\"]\n---\nText"))))
            (is (nil? (:record (typed "Import.md"))))
            (is (:receipt (write! (assign other ["company"] {"party/name" "B"} {:body ""}))))
            (is (= :invalid (reason #(write! (assign other ["company"] {"party/name" "B"})))) "a record needs its text")
            (is (= #{["B" other] ["Hafen AG" "Harbours/Hafen AG.md"]} (set (rows "company")))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(deftest a-property-can-be-any-file
  (let [root (.toFile (Files/createTempDirectory "receipts" (make-array FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [schema "Schema/managed.edn"
                command #(hash-map :command (str (random-uuid)) :memory c/memory :generation 1 :basis (files/head conn))
                write! #(coll/write! conn "editor" (merge (command) {:path schema} %))
                arrange! #(arrange/write! conn "editor" (merge (command) {:op :arrange-files :files [%2]} {:kind %1}))
                reason #(try (%) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))
                record (str "Entities/" (random-uuid) ".md")
                scan "Receipts/Scan.pdf"
                named #(re-find #"(?m)^expense.receipt: .*$" (files/source conn % (files/head conn)))]
            (files/save! conn "editor" (assoc (command) :path scan :base64 "JVBERi0=" :create-only true))
            (write! {:op :extend-crm :property "expense" :kind "type"})
            (write! {:op :extend-crm :as-type "expense" :property "receipt" :kind "file"})
            (let [{:keys [fields files]} (get-in (coll/browse conn {:path schema :editing-roles "expense"}) [:document :domain])
                  id (:id (first fields))
                  save #(hash-map :op :save-entity :path %1
                                  :text (json/write-value-as-string {:roles ["expense"] :values {id %2} :body "See [[Receipts/Scan.pdf]]."}))]
              (is (= [["file"] [scan]] [(mapv :kind fields) files]))
              (is (= :invalid-value (reason #(write! (save record "Receipts/None.pdf")))))
              (is (:receipt (write! (save record scan))))
              (is (:receipt (write! (save "Trips/Ferry.md" scan))))
              (is (= #{record "Trips/Ferry.md"} (set (map :path (get-in (block/browse conn {:path scan}) [:document :incoming])))))
              (is (= :referenced (reason #(arrange! "delete" {:path scan}))))
              (let [moved (:revision (:receipt (arrange! "move" {:path scan :destination "2026/Scan.pdf"})))]
                (doseq [path [record "Trips/Ferry.md"]]
                  (is (= "expense.receipt: \"2026/Scan.pdf\"" (named path)))
                  (is (str/ends-with? (files/source conn path moved) "\nSee [[2026/Scan.pdf]].")))
                (is (:receipt (arrange! "move" {:path "2026" :destination "Old"})))
                (is (:receipt (arrange! "move" {:path "Trips/Ferry.md" :destination "Trips/Boat.md"})))
                (is (= "expense.receipt: \"Old/Scan.pdf\"" (named record) (named "Trips/Boat.md"))))
              (is (= #{["Boat" ["Old/Scan.pdf"]] ["Old/Scan.pdf"]}
                     (set (for [{:keys [title path cells]} (get-in (coll/browse conn {:path schema}) [:document :domain :table :rows])]
                            (if (= path record) (cells id) [title (cells id)])))))
              (let [undone (:receipt (arrange/write! conn "editor" (merge (command) {:op :arrange-files :kind "undo" :revision (files/head conn)})))]
                (is undone)
                (is (= "expense.receipt: \"Old/Scan.pdf\"" (named "Trips/Ferry.md"))))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(deftest stable-pages-across-historical-reconstruction
  (let [root (.toFile (Files/createTempDirectory "crm-pages" (make-array FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [path "Schema/managed.edn"
                command #(hash-map :command (str (random-uuid)) :memory c/memory :generation 1 :basis (files/head conn))
                write! #(coll/write! conn "editor" (merge (command) %))
                _ (write! {:op :install-crm :path path})
                page #(get-in (coll/browse conn (assoc % :path path)) [:document :domain :table])
                field (:id (first (filter #(= "Name" (:label %)) (:columns (page {})))))
                ids (mapv #(str (java.util.UUID. 0 %)) (range 1 52))]
            (doseq [id (reverse ids)]
              (write! {:op :save-entity :path (str "Entities/" id ".md")
                       :text (json/write-value-as-string {:roles ["person"] :values {field id} :body ""})}))
            (let [rev (files/head conn)
                  start (page {})
                  next-page {:after-path (:next start)}]
              (is (= (take 50 ids) (map :id (:rows start))))
              (is (= [(last ids)] (mapv :id (:rows (page next-page)))))
              (files/save! conn "editor" (assoc (command) :path "Later.md" :text "Head advanced"))
              (is (= [(last ids)] (mapv :id (:rows (page (assoc next-page :revision rev))))))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))
