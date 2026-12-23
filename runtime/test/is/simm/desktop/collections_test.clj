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
