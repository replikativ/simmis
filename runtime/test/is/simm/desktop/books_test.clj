(ns is.simm.desktop.books-test
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as organization]
            [is.simm.model.book-report :as report]
            [kontor.core :as kontor]
            [kontor.book.build :as build]
            [kontor.governance :as governance]))

(defn- post! [call day note lines & [currency]]
  (call :post-entry (cond-> {:command (c/id) :date (format "2026-12-%02d" day) :note note :lines lines}
                      currency (assoc :currency currency))))

(defn- at
  "Book commands of one person about one Memory, by way of a room or as its owner."
  ([host actor] (at host actor {:room c/room :memory c/memory :generation 1}))
  ([host actor path]
   (fn [op args] (ops/invoke! host actor op (merge path args)))))

(defn- title [host actor]
  (some #(when (= c/memory (:id %)) (:book %))
        (mapcat :memories (:directory (ops/invoke! host actor :rooms {})))))

(deftest a-memory-keeps-its-book
  (c/with-rooms {:peers ["Member"]}
   (fn [{:keys [owner peers organization open]}]
    (open
     (fn [host]
      (let [call (at host owner) member (at host (first peers))
            read! #(call :book-report %)
            start {:command (c/id) :title "Northwind · fictional" :currency "CAD"}]
        (testing "only the owner starts one"
          (is (nil? (title host owner)))
          (is (= :missing (:error (read! {}))))
          (is (= :denied (:error (member :create-book start))))
          (is (= :missing (:error (post! call 1 "Too early" "Assets:Bank 1\nEquity:Owner -1"))))
          (is (= :invalid-currency (:error (call :create-book (assoc start :currency "XYZ")))))
          (is (:receipt (call :create-book start)))
          (is (= (:receipt (call :create-book start)) (:receipt (call :create-book start))))
          (is (= :conflict (:error (call :create-book (assoc start :command (c/id))))))
          (is (= ["Northwind · fictional" "Northwind · fictional"] (map #(title host %) (cons owner peers)))))
        (testing "only who can edit the Memory posts, and only what adds up"
          (doseq [[reason lines] {:unbalanced "Assets:Bank 5\nIncome:Sales -4" :invalid-account "Bank 5\nIncome:Sales -5"
                                  :invalid-amount "Assets:Bank 0.001\nIncome:Sales -0.001" :invalid "Assets:Bank 5"}]
            (is (= reason (:error (post! call 1 "Wrong" lines)))))
          (is (= :invalid (:error (call :post-entry {:command (c/id) :date "2026-02-30" :note "x" :lines "Assets:Bank 5\nIncome:Sales -5"}))))
          (is (= :denied (:error (post! member 1 "Not mine" "Assets:Bank 5\nIncome:Sales -5"))))
          (is (zero? (:entries (read! {}))) "refused entries leave nothing behind"))
        (doseq [[day currency note lines]
                [[1 nil "Opening capital" "Assets:Bank 5000\nEquity:Owner -5000"]
                 [4 nil "Consulting invoice" "Assets:Receivable 1412.50\nIncome:Services -1250.00\nLiabilities:Sales tax -162.50"]
                 [7 nil "Software subscription" "Expenses:Software 89.50\nAssets:Bank -89.50"]
                 [9 nil "Client payment" "Assets:Bank 1412.50\nAssets:Receivable -1412.50"]
                 [12 "USD" "Research services" "Assets:Bank 430\nIncome:Services -430"]]]
          (is (:receipt (post! call day note lines currency)) note))
        (testing "entries of one day add up in the order they were posted"
          (doseq [n (range 1 7)] (post! call 27 (str "Coffee " n) (str "Expenses:Coffee " n "\nEquity:Owner -" n)))
          (let [rows (:rows (read! {:view "ledger" :account "Expenses:Coffee" :through "2026-12-31"}))]
            (is (= (map #(str "Coffee " %) (range 6 0 -1)) (map :narration rows)))
            (is (= ["21.00" "15.00" "10.00" "6.00" "3.00" "1.00"] (map :running rows)))
            (doseq [{:keys [transaction]} rows]
              (is (:receipt (call :reverse-entry {:command (c/id) :entry transaction :date "2026-12-28"}))))))
        (testing "statements"
          (is (= :invalid (:error (read! {:from "2026-02-29"}))))
          (is (= :invalid (:error (read! {:from "2026-12-09" :through "2026-12-08"}))))
          (is (= :invalid (:error (read! {:view "ledger" :account "Assets:Unknown"}))))
          (is (= :invalid (:error (read! {:view "ledger"}))))
          (let [report (read! {:through "2026-12-31"})
                trial (read! {:through "2026-12-31" :view "trial"})]
            (is (= ["CAD" "USD"] (mapv :commodity (:balance-sheet report))))
            (is (= ["1160.50" "430.00"] (mapv :net (:income-statement report))))
            (is (= [true true] (mapv :balanced? (:balance-sheet report))))
            (is (= [true true] (mapv :balanced? (:trial-balance trial))))
            (is (= report (member :book-report {:through "2026-12-31"}))))
          (let [period {:from "2026-12-07" :through "2026-12-07"}]
            (is (= [["Software subscription" "Owner"]] (mapv (juxt :narration :by) (:rows (read! (assoc period :view "journal"))))))
            (is (= "-89.50" (get-in (read! period) [:income-statement 0 :net])))
            (is (= "4910.50" (get-in (read! (assoc period :view "ledger" :account "Assets:Bank")) [:rows 0 :running]))))
          (is (empty? (:rows (read! {:view "journal" :as-of-tx 1}))))))))
    (testing "after a restart a mistake is reversed, never edited"
      (open
       (fn [host]
        (let [call (at host owner)
              journal #(:rows (call :book-report {:view "journal" :through "2027-01-31"}))
              wrong (:id (some #(when (= "Software subscription" (:narration %)) %) (journal)))
              undo {:command (c/id) :entry wrong :date "2026-12-20"}]
          (is (= :invalid-date (:error (call :reverse-entry (assoc undo :date "2026-12-01")))))
          (is (= :denied (:error ((at host (first peers)) :reverse-entry undo))))
          (is (:receipt (call :reverse-entry undo)))
          (is (:receipt (call :reverse-entry undo)) "a repeated command counts once")
          (is (:recorded (call :file-receipt {:command (:command undo)})))
          (is (false? (:recorded (call :file-receipt {:command (c/id)}))))
          (is (= :reversed (:error (call :reverse-entry (assoc undo :command (c/id))))))
          (is (= 18 (count (journal))))
          (is (= [true] (map :reversed? (filter #(= wrong (:id %)) (journal)))))
          (is (= :invalid (:error (call :reverse-entry {:command (c/id) :entry (:id (some #(when (:reverses? %) %) (journal))) :date "2026-12-21"}))))
          (is (= "1250.00" (get-in (call :book-report {:through "2026-12-31"}) [:income-statement 0 :net])))
          (is (= "1160.50" (get-in (call :book-report {:through "2026-12-19"}) [:income-statement 0 :net])))))))
    (testing "access to the room ends access to its book"
      (open
       (fn [host]
        (organization/change! organization (parse-uuid owner)
                              {:op :transfer :resource [:room (parse-uuid c/room)] :person (parse-uuid (first peers)) :command (random-uuid)})
        (is (= :denied (:error (post! (at host owner) 21 "Former owner" "Assets:Bank 1\nEquity:Owner -1"))))
        (is (:receipt (post! (at host (first peers)) 21 "New owner" "Assets:Bank 1\nEquity:Owner -1")))
        (organization/change! organization (parse-uuid (first peers))
                              {:op :remove-member :room (parse-uuid c/room) :person (parse-uuid owner) :command (random-uuid)})
        (is (nil? (title host owner)))
        (is (= :denied (:error ((at host owner) :book-report {}))))))))))

(deftest a-book-and-files-share-a-memory
  (c/with-rooms {:peers ["Member"]}
   (fn [{:keys [owner peers open]}]
    (let [memory (c/id)
          mine {:memory memory :generation 1}
          shared (fn [host actor] (some #(when (= memory (:id %)) {:room c/room :memory memory :generation (:generation %)})
                                        (mapcat :memories (:directory (ops/invoke! host actor :rooms {})))))
          attach! (fn [host level] (ops/invoke! host owner :link-memory {:command (c/id) :destination c/room :memory memory
                                                                         :mode "attach" :permission level}))]
      (open
       (fn [host]
        (let [call (at host owner mine)
              save! (fn [path text] (call :save-file {:command (c/id) :path path :text text
                                                      :basis (files/head ((:file-conn host) memory))}))]
          (is (:receipt (ops/invoke! host owner :create-memory {:command memory :title "Company"})))
          (is (:receipt (save! "Policy.md" "# Policy\nKeep receipts.")))
          (is (:receipt (call :create-book {:command (c/id) :title "Northwind" :currency "CAD"})))
          (is (:receipt (post! call 1 "Opening capital" "Assets:Bank 100\nEquity:Owner -100")))
          (is (:receipt (save! "Policy.md" "# Policy\nKeep all receipts.")) "files are saved beside a book as before")
          (is (= "Northwind" (:book (first (:owned (ops/invoke! host owner :rooms {}))))))
          (testing "attaching the Memory shares the book at that level"
            (is (nil? (shared host (first peers))))
            (is (= :denied (:error ((at host (first peers) mine) :book-report {}))))
            (is (:receipt (attach! host "read")))
            (let [member (at host (first peers) (shared host (first peers)))]
              (is (= 1 (:entries (member :book-report {}))))
              (is (= :denied (:error (post! member 2 "Not yet" "Assets:Bank 1\nEquity:Owner -1"))))
              (is (:receipt (attach! host "write")))
              (is (= :stale (:error (member :book-report {}))) "a path from before the change is refused"))
            (let [member (at host (first peers) (shared host (first peers)))]
              (is (= :denied (:error (member :create-book {:command (c/id) :title "Second" :currency "CAD"}))))
              (is (:receipt (post! member 2 "Stamps" "Expenses:Other 5\nAssets:Bank -5")))
              (is (= ["Member" "Owner"] (map :by (:rows (call :book-report {:view "journal" :through "2026-12-31"}))))))))))
      (open
       (fn [host]
        (let [conn ((:file-conn host) memory)]
          (is (= "# Policy\nKeep all receipts." (:text (files/document conn {:path "Policy.md"}))))
          (is (thrown? Exception
                       (d/transact conn [[:db/retractEntity (:id (first (:rows ((at host owner mine) :book-report {:view "journal" :through "2026-12-31"}))))]]))
              "Kontor guards the store after a restart")
          (is (= 2 (:entries ((at host owner mine) :book-report {})))))))))))

(deftest journal-and-ledger-cross-page
  (let [conn (kontor/create-test-db)
        actor "fixture"
        entry (fn [i]
                (build/entry-tx-data
                 {:journal "GEN" :commodity "CAD" :actor actor :external-id (str "test-" i)
                  :effective-date #inst "2025-03-08" :narration (str "Entry " i)
                  :postings [{:account "Assets:Bank" :amount 0.01M}
                             {:account "Income:Services" :amount -0.01M}]}))]
    (try
      (d/transact conn [{:kontor.actor/uid actor}
                        {:kontor.commodity/symbol "CAD" :kontor.commodity/precision 2}
                        {:kontor.journal/code "GEN" :kontor.journal/type :general}
                        {:kontor.account/path "Assets:Bank" :kontor.account/type :asset}
                        {:kontor.account/path "Income:Services" :kontor.account/type :income}])
      (governance/govern! conn)
      (d/transact conn (entry 0))
      (let [cut (java.util.Date.)]
        (Thread/sleep 5)
        (doseq [i (range 1 27)] (d/transact conn (entry i)))
        (doseq [view ["ledger" "journal"]]
          (let [opts {:view view :account "Assets:Bank"}
                a (report/report @conn opts)
                b (report/report @conn (assoc opts :offset (:next a)))]
            (is (= 25 (:next a)))
            (is (= 2 (count (:rows b))))
            (is (nil? (:next b)))
            (is (= 27 (count (set (map :narration (concat (:rows a) (:rows b)))))))
            (is (= 1 (count (:rows (report/report @conn (assoc opts :as-of-tx cut)))))))))
      (finally (governance/ungovern! conn) (d/release conn)))))
