(ns is.simm.desktop.collections-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.collections :as coll]
            [is.simm.desktop.files :as files]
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
                  role {:as-type "customer" :property "subscriber" :kind "role"}]
              (is (:receipt (install! role)))
              (is (thrown? Exception (install! role)))
              (is (:receipt (install! {:as-type "person" :property "mentor" :kind "ref" :target "person"})))
              (let [cols (get-in (read! {:path schema :as-type "subscriber"}) [:table :columns])]
                (is (= #{"Name" "Email" "Status" "Mentor"} (set (map :label cols))))))
            (is (empty? (get-in (read! {:path schema :revision (get-in ack [:receipt :revision])}) [:table :rows]))))))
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
