(ns is.simm.desktop.hidden-test
  "A hidden file is out of reach on every way that leads to an earlier version."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [is.simm.desktop.arrange :as arrange]
            [is.simm.desktop.block-editor :as block]
            [is.simm.desktop.branches :as branches]
            [is.simm.desktop.collections :as coll]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.meaning :as meaning]
            [is.simm.desktop.wiki :as wiki]
            [jsonista.core :as json]
            [geschichte.repo :as repo])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def memory "7c1b7c06-6b8f-4f3e-9d55-0d4b1b1f0a01")
(defn- id [] (str (random-uuid)))
(defn- why [f] (try (f) (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))
(defn- secret? [x] (boolean (re-find #"zebra" (pr-str x))))

(defn- with-memory [f]
  (let [root (.toFile (Files/createTempDirectory "simmis-hidden-" (make-array FileAttribute 0)))]
    (try
      (f (fn [g]
           (files/with-stores root {}
             (fn [lookup]
               (branches/with-service lookup []
                 (fn [service]
                   (let [conn (lookup memory)]
                     (g {:conn conn :service service
                         :write! (fn [path text]
                                   (files/save! conn "owner" {:command (id) :basis (files/head conn) :path path :text text})
                                   (files/head conn))
                         :do! (fn [kind & paths]
                                (why #(:receipt (arrange/write! conn "owner" {:op :arrange-files :kind kind :command (id) :basis (files/head conn)
                                                                              :files (mapv (partial hash-map :path) paths)}))))}))))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file))))))

(defn- texts-in-index [conn]
  (d/q '[:find [?t ...] :where [_ :code.form/text ?t]] @conn))

(deftest hidden-everywhere-until-shown
  (with-memory
    (fn [open]
      (let [seen (atom nil)]
        (open
         (fn [{:keys [conn service write! do!]}]
           (let [_ (write! "Plan.md" "# Plan\n")
                 first-one (write! "Ada.md" "# Ada\n\nzebra one, see [[Plan]]\n")
                 _ (write! "Plan.md" "# Plan\n\nSee [[Ada]].\n")
                 _ (arrange/write! conn "owner" {:op :arrange-files :kind "move" :command (id) :basis (files/head conn)
                                                 :files [{:path "Ada.md" :destination "People/Ada.md"}]})
                 last-one (write! "People/Ada.md" "# Ada\n\nzebra two, see [[Plan]]\n")
                 offer (fn [path text] (branches/propose! service memory "owner" {:id (random-uuid) :branch "x" :title (str "Change " path) :message (str "Change " path) :author "o"
                                                                                  :files {path (.getBytes ^String text)} :from {:revision (files/head conn)}}))
                 proposal (offer "People/Ada.md" "# Ada\n\nzebra three\n")
                 reads (fn []
                         (let [snapshot (atom @conn)]
                           {:documents (for [r [first-one last-one] p ["Ada.md" "People/Ada.md"]] (why #(files/document conn {:path p :revision r})))
                            :downloads (for [r [first-one last-one] p ["Ada.md" "People/Ada.md"]] (why #(files/download snapshot {:path p :revision r})))
                            :listings (map #(files/tree conn %) [first-one last-one])
                            :history (:history (files/history conn))
                            :links (files/backlinks conn last-one "Plan.md")
                            :graph (why #(files/knowledge conn {:path "People/Ada.md" :revision last-one}))
                            :index (texts-in-index conn)
                            :meaning (:rows (meaning/answer conn {:name "People/Ada.md#Ada" :question "history"}))
                            :proposals (branches/listing service memory)
                            :proposal (branches/detail service memory (:id proposal) {})
                            :side (why #(branches/file service memory (:id proposal) {:path "People/Ada.md" :side "after"}))
                            :restore (why #(arrange/write! conn "owner" {:op :arrange-files :kind "restore" :command (id) :basis (files/head conn)
                                                                         :path "People/Ada.md" :revision last-one}))}))]
             (is (secret? (dissoc (reads) :restore)))
             (testing "deleting alone leaves the versions"
               (is (:revision (do! "delete" "People/Ada.md")))
               (is (secret? (files/document conn {:path "People/Ada.md" :revision last-one}))))
             (testing "hiding takes them all, also under the earlier name and in a proposal"
               (is (:revision (do! "hide" "People/Ada.md")))
               (let [found (reads)]
                 (doseq [[k v] found] (is (not (secret? v)) (str k)))
                 (is (every? #{:missing} (:documents found)))
                 (is (every? #{:missing} (:downloads found)))
                 (is (= :missing (:restore found)))
                 (is (not (re-find #"People/Ada|Ada\.md" (pr-str (map found [:listings :history :links :proposals])))))
                 (is (= ["# Plan\n"] [(:text (files/document conn {:path "Plan.md" :revision first-one}))]) "other files stay"))
               (is (= #{"Ada.md" "People/Ada.md"} (set (map :path (hidden/listing conn))))))
             (testing "a new file may have the name"
               (let [r (write! "People/Ada.md" "# Ada\n\nsomebody else\n")]
                 (is (= "# Ada\n\nsomebody else\n" (:text (files/document conn {:path "People/Ada.md" :revision r}))))
                 (write! "Plan.md" "# Plan\n\nlater\n")
                 (is (:text (files/document conn {:path "People/Ada.md" :revision r})))
                 (is (:revision (do! "delete" "People/Ada.md")))))
             (reset! seen {:last-one last-one}))))
        (open
         (fn [{:keys [conn do!]}]
           (let [{:keys [last-one]} @seen]
             (testing "it stays hidden after a restart"
               (is (= :missing (why #(files/document conn {:path "People/Ada.md" :revision last-one}))))
               (is (not (secret? (texts-in-index conn)))))
             (testing "and can be shown again"
               (is (:revision (do! "show" "People/Ada.md" "Ada.md")))
               (is (= [] (hidden/listing conn)))
               (is (secret? (files/document conn {:path "People/Ada.md" :revision last-one})))
               (is (secret? (texts-in-index conn)))
               (is (= :missing (do! "show" "People/Ada.md")))))))))))

(deftest copies-stay-and-are-named
  (with-memory
    (fn [open]
      (open
       (fn [{:keys [conn write! do!]}]
         (write! "A.md" "same words\n") (write! "B.md" "same words\n") (write! "Empty.md" "") (write! "Other.md" "")
         (is (= ["B.md"] (:copies (do! "hide" "A.md"))))
         (is (= "same words\n" (:text (files/document conn {:path "B.md"}))))
         (is (nil? (:copies (do! "hide" "Empty.md"))))
         (is (= :missing (do! "hide" "Never.md"))))))))

(deftest a-folder-with-what-it-once-had
  (with-memory
    (fn [open]
      (open
       (fn [{:keys [conn write! do!]}]
         (let [old (write! "Private/Old.md" "zebra\n")]
           (write! "Private/New.md" "zebra too\n") (write! "Privately.md" "for all\n")
           (is (:revision (do! "delete" "Private/Old.md")))
           (is (:revision (do! "hide" "Private")))
           (is (= :missing (why #(files/document conn {:path "Private/Old.md" :revision old}))))
           (is (= ["Private/New.md" "Private/Old.md"] (sort (map :path (hidden/listing conn)))))
           (is (= "for all\n" (:text (files/document conn {:path "Privately.md"}))))
           (testing "also when nothing is left in it"
             (let [r (write! "Gone/A.md" "zebra again\n")]
               (is (:revision (do! "delete" "Gone/A.md")))
               (is (:revision (do! "hide" "Gone")))
               (is (= :missing (why #(files/document conn {:path "Gone/A.md" :revision r}))))))))))))

(deftest no-more-than-a-request-can-name
  (with-memory
    (fn [open]
      (open
       (fn [{:keys [conn write! do!]}]
         (write! "Private/A.md" "a\n") (write! "Private/B.md" "b\n")
         (is (:revision (do! "delete" "Private")))
         (with-redefs [arrange/max-files 1]
           (is (= :limit (do! "hide" "Private")))
           (is (= :limit (do! "hide" "Private/A.md" "Private/B.md"))))
         (is (= [] (hidden/listing conn)))
         (is (:revision (do! "hide" "Private"))))))))

(deftest what-a-page-with-types-said
  (with-memory
    (fn [open]
      (open
       (fn [{:keys [conn write! do!]}]
         (let [schema "Schema/managed.edn"
               type! #(coll/write! conn "owner" (merge {:command (id) :memory memory :generation 1 :basis (files/head conn) :path schema} %))
               domain (fn [revision type] (get-in (coll/browse conn {:path schema :revision revision :as-type type}) [:document :domain]))
               field (fn [key] (some #(when (= key (:key %)) (:id %)) (:fields (domain nil "person"))))]
           (write! "People/Ada.md" "Hers.\n") (write! "People/Bob.md" "His.\n") (write! "Boats/Tern.md" "Blue.\n")
           (type! {:op :extend-crm :property "person" :kind "type"})
           (type! {:op :extend-crm :property "boat" :kind "type"})
           (type! {:op :extend-crm :property "salary" :kind "text" :as-type "person"})
           (type! {:op :extend-crm :property "owner" :kind "ref" :as-type "boat" :target "person"})
           (let [salary (field "person/salary") owner (field "boat/owner")
                 page! (fn [path type values]
                         (type! {:op :save-entity :path path :text (json/write-value-as-string {:roles [type] :values values})}))
                 _ (page! "People/Ada.md" "person" {salary "zebra"})
                 _ (page! "People/Bob.md" "person" {salary "12"})
                 people #(into {} (map (juxt :path :id)) (get-in (domain nil "person") [:table :rows]))
                 _ (page! "Boats/Tern.md" "boat" {owner ((people) "People/Ada.md")})
                 old (files/head conn)
                 reads (fn []
                         {:form (why #(block/browse conn {:path "People/Ada.md" :revision old}))
                          :page (why #(wiki/query conn {:path "People/Ada.md" :revision old}))
                          :rows (why #(wiki/query conn {:as-type "person" :revision old}))
                          :table (domain old "person")
                          :boats (domain old "boat")
                          :boat (get-in (block/browse conn {:path "Boats/Tern.md" :revision old}) [:document :typed])})]
             (is (every? #(secret? (% (reads))) [:form :page :rows :table]))
             (is (str/includes? (pr-str (:boats (reads))) "People/Ada.md"))
             (page! "Boats/Tern.md" "boat" {})
             (is (:revision (do! "hide" "People/Ada.md")))
             (let [found (reads)]
               (is (= [:missing :missing] [(:form found) (:page found)]))
               (is (not (re-find #"zebra|People/Ada" (pr-str found))))
               (is (= ["People/Bob.md"] (map :path (get-in found [:table :table :rows]))))
               (is (= ["Boats/Tern.md"] (map :path (get-in found [:boats :table :rows]))) "what referred to it stays")
               (is (= {owner []} (get-in found [:boats :table :rows 0 :cells])))
               (is (some? (:record (:boat found))))))))))))
