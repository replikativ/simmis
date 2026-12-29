(ns is.simm.desktop.draft-pages-test
  "The pages, forms, workbooks and files of a Memory, in a draft."
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.branches :as branches]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-server :as git]
            [is.simm.desktop.operations :as ops]
            [jsonista.core :as json]))

(defn- with-draft
  "Call `f` with what a person needs to work in drafts of the Memory `conn`."
  [f]
  (c/with-rooms {:owner-name "Ada" :peers ["Ben"]}
    (fn [{:keys [open owner] [ben] :peers}]
      (open
       (fn [host]
         (let [scope {:room c/room :memory c/memory :generation 1}
               conn ((:file-conn host) c/memory)
               read-once (fn [actor proposal more]
                           (ops/invoke! host actor :files (merge scope (when proposal {:proposal proposal}) more)))
               look (fn [actor proposal & [more]]
                      ;; A slow merge can take longer than an interactive read.
                      (loop [left 2]
                        (let [reply (read-once actor proposal more)]
                          (if (and (pos? left) (= :preparing (:error reply)))
                            (recur (dec left))
                            reply))))]
           (f {:host host :owner owner :ben ben :conn conn :look look :read-once read-once
               :head #(files/head conn)
               :main #(files/source conn % (files/head conn))
               :paths (fn [actor proposal] (into #{} (map :path) (:files (look actor proposal))))
               :text (fn [actor proposal path] (get-in (look actor proposal {:path path}) [:document :text]))
               ;; As the desktop does: on the revision that one sees.
               :write! (fn [actor proposal op args]
                         (ops/invoke! host actor op
                                      (merge scope {:command (c/id) :basis (:revision (look actor (when-not (= "new" proposal) proposal)))}
                                             (when proposal {:proposal proposal}) args)))
               :row (fn [actor id] (some #(when (= id (:id %)) %) (:proposals (ops/invoke! host actor :rooms {}))))
               :decide! (fn [actor {:keys [id tip]} decision]
                          (ops/invoke! host actor :decide-proposal {:command (c/id) :memory c/memory :proposal id :tip tip :decision decision}))})))))))

(def ^:private types "Schema/managed.edn")

(deftest a-draft-has-the-pages-and-forms-of-the-memory
  (with-draft
    (fn [{:keys [owner ben look main paths text write! row decide!]}]
      (let [field (fn [draft label] (some #(when (= label (:label %)) (:id %)) (get-in (look owner draft {:path types}) [:document :domain :fields])))]
        (is (:receipt (write! owner nil :extend-crm {:path types :property "customer" :kind "type"})))
        (is (:receipt (write! owner nil :extend-crm {:path types :as-type "customer" :property "name" :kind "text"})))
        (is (:receipt (write! owner nil :save-file {:path "Hours.md" :text "# Hours\n\nMonday 9 to 5\n\nSee [[Prices]]"})))
        (is (:receipt (write! owner nil :save-file {:path "Prices.md" :text "# Prices\n\nTea 3"})))
        (let [before (paths owner nil)
              made (:receipt (write! owner "new" :save-file {:path "Staff.md" :text "# Our staff"}))
              draft (:proposal made)]
          (testing "a new file begins a draft that has it, and the Memory stays as it is"
            (is (= ["Our staff" :draft 1] ((juxt :title :status :version) (row owner draft))))
            (is (= (conj before "Staff.md") (paths owner draft)))
            (is (= before (paths owner nil)))
            (is (= (:revision made) (:revision (look owner draft)))))
          (testing "a page gets a type and values with its form"
            (is (:receipt (write! owner draft :extend-crm {:path types :as-type "customer" :property "city" :kind "text"})))
            (is (:receipt (write! owner draft :save-entity
                                  {:path "Ada.md" :text (json/write-value-as-string
                                                         {:roles ["customer"] :values {(field draft "Name") "Ada" (field draft "City") "Vancouver"} :body "Likes tea"})})))
            (is (= ["Ada"] (map :title (get-in (look owner draft {:path types :as-type "customer"}) [:document :domain :table :rows]))))
            (is (nil? (field nil "City")))
            (is (empty? (get-in (look owner nil {:path types :as-type "customer"}) [:document :domain :table :rows]))))
          (testing "links follow a page that is renamed"
            (is (:receipt (write! owner draft :arrange-files {:kind "move" :files [{:path "Prices.md" :destination "Tea/Prices.md"}]})))
            (is (= "# Prices\n\nTea 3" (text owner draft "Tea/Prices.md")))
            (is (= ["Hours.md"] (:backlinks (look owner draft {:path "Tea/Prices.md"})))))
          (testing "a deletion is taken back"
            (let [{:keys [revision]} (:receipt (write! owner draft :arrange-files {:kind "delete" :files [{:path "Hours.md"}]}))]
              (is (not (contains? (paths owner draft) "Hours.md")))
              (is (:receipt (write! owner draft :arrange-files {:kind "undo" :revision revision})))
              (is (contains? (paths owner draft) "Hours.md"))))
          (is (= ["Ada.md" "Hours.md" "Prices.md" "Schema/managed.edn" "Staff.md" "Tea/Prices.md"] (:paths (row owner draft)))
              "a list names what all versions changed")
          (testing "a workbook"
            (is (:receipt (write! owner draft :save-file {:path "Costs.xlsx" :create-only true :edits [{:sheet "Sheet1" :cell "A1" :number 3}]})))
            (is (some? (get-in (look owner draft {:path "Costs.xlsx" :grid true}) [:document :grid]))))
          (testing "others can neither see nor change it"
            (is (= :denied (:error (look ben draft)) (:error (write! ben draft :save-file {:basis (c/id) :path "Hours.md" :text "Mine"})))))
          (is (= before (paths owner nil)))
          (is (:receipt (decide! owner (row owner draft) "proposed")))
          (testing "it is accepted as it was shown"
            (let [shown (paths owner draft)]
              (is (:receipt (decide! owner (row owner draft) "accepted")))
              (is (= shown (paths owner nil)))
              (is (= ["Ada"] (map :title (get-in (look owner nil {:path types :as-type "customer"}) [:document :domain :table :rows]))))
              (is (= "# Our staff" (main "Staff.md"))))))))))

(deftest a-draft-shows-the-memory-as-it-is-now
  (with-draft
    (fn [{:keys [host owner look read-once text write! row decide!]}]
      (is (:receipt (write! owner nil :save-file {:path "Hours.md" :text "# Hours\n\nMonday 9 to 5\n\nTuesday 9 to 5"})))
      (let [command (c/id)
            save #(write! owner "new" :save-file {:command command :basis % :path "Hours.md" :text "# Hours\n\nMonday 8 to 5\n\nTuesday 9 to 5"})
            basis (:revision (look owner nil))
            made (save basis)
            draft (get-in made [:receipt :proposal])]
        (testing "repeating a command after a lost answer finds what it did"
          (is (= (dissoc (:receipt made) :path) (:receipt (save basis))))
          (is (= {:recorded true} (ops/invoke! host owner :file-receipt {:room c/room :memory c/memory :generation 1 :command command}))))
        (testing "what others change in the Memory is there"
          (let [{:keys [revision]} (look owner draft)]
            (is (:receipt (write! owner nil :save-file {:path "Staff.md" :text "# Staff"})))
            (is (= "# Staff" (text owner draft "Staff.md")))
            (is (= 1 (:version (row owner draft))) "reading makes no version")
            (is (= :stale (:error (write! owner draft :save-file {:basis revision :path "Hours.md" :text "Late"}))))))
        (testing "a slow refresh cannot show the previous view before or after hiding a page"
          ;; Hold the repository so the worker cannot finish before this read.
          (let [pending #(branches/call (:branches host) c/memory {:space :review}
                           (fn [_]
                             (with-redefs [git/longest-look-ms 0]
                               (read-once owner draft {:path "Secret.md"}))))]
            (is (:receipt (write! owner nil :save-file {:path "Secret.md" :text "# Secret"})))
            (is (= {:error :preparing} (pending)))
            (is (= "# Secret" (text owner draft "Secret.md")))
            (is (:receipt (write! owner nil :arrange-files {:kind "hide" :files [{:path "Secret.md"}]})))
            (is (= {:error :preparing} (pending)))
            (is (= :missing (:error (look owner draft {:path "Secret.md"}))))))
        (testing "where both changed the same lines, it has those of the draft and says so"
          (is (:receipt (write! owner nil :save-file {:path "Hours.md" :text "# Hours\n\nMonday 10 to 5\n\nTuesday 9 to 5"})))
          (is (= ["Hours.md"] (:conflicts (look owner draft {:path "Hours.md"}))))
          (is (= "# Hours\n\nMonday 8 to 5\n\nTuesday 9 to 5" (text owner draft "Hours.md")))
          (testing "also after a change of something else, so that nobody accepts it by mistake"
            (is (:receipt (write! owner draft :save-file {:path "Staff.md" :text "# Staff\n\nAda"})))
            (is (= ["Hours.md" "Staff.md"] (:conflicts (look owner draft))))
            (is (:receipt (decide! owner (row owner draft) "proposed")))
            (is (= :conflict (:error (decide! owner (row owner draft) "accepted"))))))
        (testing "until somebody who saw both keeps those of the draft"
          (is (:receipt (write! owner nil :save-file {:path "Prices.md" :text "# Prices"})))
          (is (:receipt (write! owner draft :arrange-files {:kind "keep"})))
          (is (nil? (:conflicts (look owner draft))))
          (is (= :invalid (:error (write! owner draft :arrange-files {:kind "keep"}))) "nothing is left to settle")
          (is (:receipt (decide! owner (row owner draft) "accepted")))
          (is (= ["# Hours\n\nMonday 8 to 5\n\nTuesday 9 to 5" "# Staff\n\nAda" "# Prices"]
                 (map #(text owner nil %) ["Hours.md" "Staff.md" "Prices.md"]))))))))

(deftest what-others-did-to-the-same-files
  (with-draft
    (fn [{:keys [owner look main paths write! row decide!]}]
      (let [type! (fn [draft property] (:receipt (write! owner draft :extend-crm {:path types :property property :kind "type"})))]
        (is (type! nil "customer"))
        (is (:receipt (write! owner nil :save-file {:path "Hours.md" :text "# Hours"})))
        (let [draft (get-in (write! owner "new" :arrange-files {:kind "delete" :files [{:path "Hours.md"}]}) [:receipt :proposal])
              objects (fn [text] (get-in (read-string text) [:schema :objects]))]
          (is (type! draft "supplier"))
          (is (type! nil "staff"))
          (testing "types that both added are both there"
            (is (nil? (:conflicts (look owner draft))))
            (is (type! draft "boat")))
          (is (:receipt (write! owner nil :save-file {:path "Hours.md" :text "# Hours\n\nMonday"})))
          (is (type! nil "crew"))
          (testing "a file that one deletes and the other changes is for a person to decide"
            (is (= ["Hours.md"] (:conflicts (look owner draft))))
            (is (not (contains? (paths owner draft) "Hours.md")))
            (is (:receipt (write! owner draft :arrange-files {:kind "keep"}))))
          (is (:receipt (decide! owner (row owner draft) "proposed")))
          (is (:receipt (decide! owner (row owner draft) "accepted")))
          (is (not (contains? (paths owner nil) "Hours.md")))
          (is (= #{:customer :supplier :staff :boat :crew} (set (objects (main types))))))))))

(deftest a-large-file-in-a-draft
  (with-draft
    (fn [{:keys [host owner ben look main paths row decide!]}]
      (let [raw (byte-array 3000 (byte 7))
            upload! (fn [actor path & [proposal]]
                      (ops/upload! host actor (cond-> {:room c/room :memory c/memory :generation 1 :command (c/id) :path path :create-only true
                                                       :basis (:revision (look actor (when-not (= "new" proposal) proposal)))}
                                                proposal (assoc :proposal proposal))
                                   (java.io.ByteArrayInputStream. raw) (count raw) (constantly true)))
            draft (get-in (upload! owner "Calls/One.webm" "new") [:receipt :proposal])
            large #(get-in (look owner draft {:path %}) [:document :large])]
        (is (= [3000 nil] ((juxt :size :state) (large "Calls/One.webm"))))
        (is (= :missing (:error (look owner nil {:path "Calls/One.webm"}))))
        (is (= 2 (get-in (upload! owner "Calls/Two.webm" draft) [:receipt :version])))
        (is (= :denied (:error (upload! ben "Calls/Mine.webm" draft))))
        (testing "a browser gets it as from the Memory"
          (is (some? (:store (ops/fetch host owner {:room c/room :memory c/memory :generation 1 :proposal draft :path "Calls/One.webm"}))))
          (is (nil? (ops/fetch host ben {:room c/room :memory c/memory :generation 1 :proposal draft :path "Calls/One.webm"}))))
        (testing "another one in the Memory is no conflict, as Git clients are told about both"
          (is (:receipt (upload! owner "Calls/Three.webm")))
          (is (nil? (:conflicts (look owner draft))))
          (is (every? (paths owner draft) ["Calls/One.webm" "Calls/Two.webm" "Calls/Three.webm"]))
          (is (:receipt (decide! owner (row owner draft) "proposed")))
          (is (:receipt (decide! owner (row owner draft) "accepted")))
          (is (= 3 (count (re-seq #"filter=lfs" (main ".gitattributes"))))))))))

(deftest who-may-not-change-a-proposal-builds-on-it
  (with-draft
    (fn [{:keys [host owner ben look text write! row]}]
      (is (:receipt (write! owner nil :save-file {:path "Hours.md" :text "# Hours\n\nMonday 9 to 5"})))
      (testing "who may only propose begins a draft with everything they save"
        (is (= :denied (:error (write! ben nil :save-file {:path "Hours.md" :text "Mine"}))))
        (let [{draft :proposal} (:receipt (write! ben "new" :save-file {:path "Staff.md" :text "# Staff"}))]
          (is (= [:draft true] ((juxt :status :mine?) (row ben draft))))
          (is (= "# Staff" (text owner draft "Staff.md")) "those who decide can read it")
          (testing "and those who decide can continue it"
            (is (= draft (get-in (write! owner draft :save-file {:path "Staff.md" :text "# Staff\n\nBen"}) [:receipt :proposal])))
            (is (= 2 (:version (row ben draft)))))
          (testing "but only files change in a draft"
            (doseq [[op args] [[:run-action {:action "Lend.action.clj" :text "{}"}]
                               [:arrange-files {:kind "hide" :files [{:path "Hours.md"}]}]]]
              (is (some? (:error (write! ben draft op args))))))))
      (is (= :denied (:error (ops/invoke! host ben :files {:room c/room :memory c/memory :generation 1 :proposal (c/id)})))
          "one that does not exist")
      (is (seq (:files (look ben nil)))))))
