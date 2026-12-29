(ns is.simm.desktop.draft-pages-test
  "The pages, forms, workbooks and files of a Memory, in a draft."
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.actions-test :as actions-test]
            [is.simm.desktop.branches :as branches]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-server :as git]
            [is.simm.desktop.operations :as ops]
            [jsonista.core :as json])
  (:import [java.time LocalDate ZoneOffset]))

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

(deftest a-draft-is-the-same-after-a-restart
  ;; While one edits, what one sees is what one saved. After a restart it is
  ;; put together from the commits of the draft again.
  (c/with-rooms {}
    (fn [{:keys [open owner]}]
      (let [scope {:room c/room :memory c/memory :generation 1}
            draft (atom nil) seen (atom nil)
            look (fn [host & [more]] (ops/invoke! host owner :files (merge scope {:proposal @draft} more)))
            write! (fn [host op args]
                     (:receipt (c/do! host owner op (merge scope {:basis (:revision (if @draft (look host) (ops/invoke! host owner :files scope)))
                                                                  :proposal (or @draft "new")} args))))
            everything (fn [host]
                         {:pages (into {} (for [path ["Hours.md" "Staff.md" "People/Ada.md"]]
                                            [path (update (dissoc (look host {:path path}) :files) :history
                                                                   ;; Git counts in seconds.
                                                                   (partial mapv #(update % :time quot 1000)))]))
                          :paths (map :path (:files (look host)))
                          :customers (get-in (look host {:path types :as-type "customer"}) [:document :domain :table])
                          :proposal (select-keys (c/proposal host owner @draft) [:version :title :paths :commits :changes :merge])})]
        (open
         (fn [host]
           (reset! draft (:proposal (write! host :save-file {:path "Hours.md" :text "# Hours\n\nSee [[Staff]] and [[Ada]]."})))
           (write! host :save-file {:path "Staff.md" :text "# Staff"})
           (write! host :extend-crm {:path types :property "customer" :kind "type"})
           (write! host :extend-crm {:path types :as-type "customer" :property "name" :kind "text"})
           (let [field (:id (first (get-in (look host {:path types :as-type "customer"}) [:document :domain :fields])))]
             (write! host :save-entity {:path "Ada.md" :text (json/write-value-as-string {:roles ["customer"] :values {field "Ada"} :body "See [[Hours]]"})}))
           (write! host :arrange-files {:kind "move" :files [{:path "Ada.md" :destination "People/Ada.md"}]})
           (let [{:keys [revision]} (write! host :arrange-files {:kind "delete" :files [{:path "Hours.md"}]})]
             (write! host :arrange-files {:kind "undo" :revision revision}))
           (write! host :save-file {:path "Staff.md" :text "# Staff\n\nAda"})
           (reset! seen (everything host))
           (is (= 9 (get-in @seen [:proposal :version])))
           (is (= ["Ada"] (map :title (:rows (:customers @seen)))))
           (is (= #{"People/Ada.md"} (set (get-in @seen [:pages "Hours.md" :backlinks]))))))
        (open
         (fn [host]
           (let [again (everything host)]
             (doseq [part (keys again)] (is (= (part @seen) (part again)) part)))
           (testing "and goes on from there, with what was done before"
             (is (= 10 (:version (write! host :arrange-files {:kind "undo" :revision (get-in @seen [:pages "Staff.md" :revision])}))))
             (is (= "# Staff" (get-in (look host {:path "Staff.md"}) [:document :text]))))
           (doseq [decision ["proposed" "accepted"]]
             (is (:receipt (c/decide! host owner (c/proposal host owner @draft) decision))))
           (is (= (:customers @seen) (get-in (ops/invoke! host owner :files (merge scope {:path types :as-type "customer"})) [:document :domain :table])))))))))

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
          (testing "but nothing is hidden in one"
            (is (= :managed (:error (write! ben draft :arrange-files {:kind "hide" :files [{:path "Hours.md"}]})))))))
      (is (= :denied (:error (ops/invoke! host ben :files {:room c/room :memory c/memory :generation 1 :proposal (c/id)})))
          "one that does not exist")
      (is (seq (:files (look ben nil)))))))

(defn- with-tools
  "`with-draft` for a Memory that lends tools."
  [f]
  (with-draft
    (fn [{:keys [conn look owner write! row] :as desk}]
      (let [{:keys [drill ladder ana rows run! save!]} (actions-test/shed! conn c/memory)
            today (LocalDate/now ZoneOffset/UTC)
            loan (fn [tool] {:tool tool :to ana :until (str (.plusDays today 5))})]
        (f (assoc desk :drill drill :ladder ladder :loan loan :save! save!
                  :loans #(sort (map (fn [row] (first (row "loan/tool"))) (rows "loan")))
                  :in-memory! (fn [action inputs] (:said (run! action inputs)))
                  :act! (fn [actor proposal action inputs]
                          (write! actor proposal :run-action {:action (str "Actions/" action ".action.clj") :today (str today)
                                                              :text (json/write-value-as-string inputs)}))
                  :steps (fn [proposal] (mapv :problem (:steps (look owner proposal))))
                  :missing (fn [proposal]
                             (get-in (ops/invoke! (:host desk) owner :read-proposal {:memory c/memory :proposal proposal}) [:proposal :missing]))
                  :accept! (fn [proposal]
                             ((:decide! desk) owner (row owner proposal) "proposed")
                             ((:decide! desk) owner (row owner proposal) "accepted"))))))))

(deftest an-action-in-a-draft
  (with-tools
    (fn [{:keys [owner ben look write! row drill ladder loan loans act! steps accept!]}]
      (let [{:keys [said receipt]} (act! owner "new" "lend" (loan drill))
            draft (:proposal receipt)]
        (is (re-find #"^Lent Drill to Ana until " said))
        (is (= said (:title (row owner draft))) "the draft is called after what was done")
        (is (= [] (loans)) "the Memory stays as it is")
        (testing "the page offers what can be done next, by the rules"
          (is (= ["Lend" "Take back"] (map :button (get-in (look owner draft {:path "Tools/Drill.md"}) [:document :actions]))))
          (is (= "It is already on loan." (:problem (act! owner draft "lend" (loan drill)))))
          (is (:receipt (act! owner draft "lend" (loan ladder))))
          (is (:receipt (act! owner draft "return" {:tool ladder}))))
        (testing "it is undone at once, and can be done again"
          (let [undo! (fn [{:keys [revision]}] (write! owner draft :arrange-files {:kind "undo" :revision revision}))]
            (is (:receipt (undo! (:receipt (act! owner draft "lend" (loan ladder))))))
            (is (nil? (:error (look owner draft))))
            (is (:receipt (act! owner draft "lend" (loan ladder))))
            (is (:receipt (act! owner draft "return" {:tool ladder})))))
        (testing "who may not change the Memory begins a draft with it"
          (is (= :denied (:error (act! ben nil "lend" (loan drill)))))
          (is (= :draft (:status (row ben (get-in (act! ben "new" "lend" (loan drill)) [:receipt :proposal]))))))
        (testing "one between others was taken out"
          (let [{:keys [receipt]} (act! owner draft "lend" (loan ladder))]
            (is (:receipt (act! owner draft "return" {:tool drill})))
            (is (:receipt (write! owner draft :arrange-files {:kind "undo" :revision (:revision receipt)})))
            (is (:receipt (act! owner draft "lend" (loan drill))))))
        (is (:receipt (write! owner nil :save-file {:path "Hours.md" :text "# Hours"})))
        (is (= [] (steps draft)) "other changes do not matter")
        (is (:receipt (accept! draft)))
        (is (= ["Drill" "Drill" "Ladder" "Ladder"] (loans)))))))

(deftest an-action-that-was-overtaken
  (with-tools
    (fn [{:keys [owner look write! drill ladder loan loans in-memory! act! steps missing accept!]}]
      (let [draft (get-in (act! owner "new" "lend" (loan drill)) [:receipt :proposal])]
        (is (:receipt (act! owner draft "lend" (loan ladder))))
        (is (some? (in-memory! "lend" (loan drill))))
        (testing "the draft says which one and why, and no file conflicts"
          (is (= ["It is already on loan."] (steps draft)))
          (is (nil? (:conflicts (look owner draft))))
          (is (= [["Lend Drill to Ana" "It is already on loan."]]
                 (for [{:keys [need steps]} (missing draft) :when (= :steps need) {:keys [says problem]} steps]
                   [(first (re-find #"^(Lend \w+ to \w+)" says)) problem]))))
        (testing "it cannot be accepted like this"
          (is (= :steps (:error (accept! draft))))
          (is (= ["Drill"] (loans))))
        (testing "once it is taken out, the rest is accepted"
          (let [{:keys [revision steps]} (look owner draft)]
            (is (:receipt (write! owner draft :arrange-files {:kind "undo" :revision (:revision (first steps)) :basis revision}))))
          (is (= [] (steps draft)))
          (is (:receipt (accept! draft)))
          (is (= ["Drill" "Ladder"] (loans))))))))

(deftest an-action-that-would-do-something-else
  (with-tools
    (fn [{:keys [owner write! save! drill act! steps accept! in-memory! loan]}]
      (save! "Actions/number.action.clj"
             "(ns shed.number)
              (def action {:title \"Number\" :on :tool :inputs [[:tool :tool]] :says \"Number {tool}\"})
              (defn changes [{:keys [rows]} {:keys [tool]}] [[:set tool {:price (count (rows :loan))}]])")
      (let [draft (get-in (act! owner "new" "number" {:tool drill}) [:receipt :proposal])]
        (is (= [] (steps draft)))
        (is (some? (in-memory! "lend" (loan drill))))
        (is (= ["It would do something else now."] (steps draft)))
        (is (= :steps (:error (accept! draft))))
        (testing "nor without its rules"
          (is (:receipt (write! owner nil :arrange-files {:kind "delete" :files [{:path "Actions/number.action.clj"}]})))
          (is (= ["This action is not there any more."] (steps draft))))))))

(deftest a-saved-table-in-a-draft
  (with-tools
    (fn [{:keys [owner paths look write! accept! loan drill in-memory!]}]
      (let [view "Collections/Loans.edn"
            table (fn [proposal] (mapv :title (get-in (look owner proposal {:path view}) [:document :domain :table :rows])))
            draft (get-in (write! owner "new" :save-collection {:path view :as-type "loan"}) [:receipt :proposal])]
        (is (contains? (paths owner draft) view))
        (is (not (contains? (paths owner nil) view)))
        (is (= 0 (count (table draft))))
        (in-memory! "lend" (loan drill))
        (is (= 1 (count (table draft))))
        (is (:receipt (accept! draft)))
        (is (= 1 (count (table nil))))))))
