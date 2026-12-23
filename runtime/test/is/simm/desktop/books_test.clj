(ns is.simm.desktop.books-test
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [is.simm.desktop.books :as books]
            [is.simm.desktop.period :as period]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.organization :as organization]
            [is.simm.model.book-report :as report]
            [kontor.core :as kontor]
            [kontor.book.build :as build]
            [kontor.governance :as governance])
  (:import [java.util Date]))

(defn- demo [owner]
  {:title "Northwind · fictional" :readers #{owner}
   :snapshot
   (delay
     (let [conn (kontor/create-test-db)
           actor "fictional-bookkeeper"]
       (try
         (d/transact conn
                     (into [{:kontor.actor/uid actor}
                            {:kontor.commodity/symbol "CAD" :kontor.commodity/name "Canadian dollar" :kontor.commodity/precision 2}
                            {:kontor.commodity/symbol "USD" :kontor.commodity/name "US dollar" :kontor.commodity/precision 2}
                            {:kontor.journal/code "GEN" :kontor.journal/type :general}]
                           (for [[path type] [["Assets:Bank" :asset] ["Assets:Receivable" :asset] ["Equity:Opening" :equity]
                                              ["Income:Services" :income] ["Expenses:Software" :expense]]]
                             {:kontor.account/path path :kontor.account/name path :kontor.account/type type})))
         (governance/govern! conn)
         (doseq [[day currency note debit credit amount]
                 [[1 "CAD" "Opening capital" "Assets:Bank" "Equity:Opening" 5000.00M]
                  [4 "CAD" "Consulting invoice" "Assets:Receivable" "Income:Services" 1250.00M]
                  [7 "CAD" "Software subscription" "Expenses:Software" "Assets:Bank" 89.50M]
                  [9 "CAD" "Client payment" "Assets:Bank" "Assets:Receivable" 1250.00M]
                  [12 "USD" "Research services" "Assets:Bank" "Income:Services" 430.00M]]]
           (d/transact conn
                       (build/entry-tx-data
                        {:journal "GEN" :commodity currency :actor actor :external-id (str "example-" day)
                         :effective-date (Date. (long (:from (period/coordinates {:date (format "2026-12-%02d" day)}))))
                         :narration note :postings [{:account debit :amount amount} {:account credit :amount (- amount)}]})))
         @conn
         (finally (governance/ungovern! conn) (d/release conn)))))})

(deftest grant-and-dates
  (c/with-rooms {:peers ["Member"]}
   (fn [{:keys [owner peers organization open]}]
    (open (fn [desk]
  (let [host (assoc desk :business-book (demo owner))
        host (assoc host :lookup {c/room host})
        call #((c/as host %1) :book-report %2)
        read! #(call owner %)]
    (is (= :denied (:error (call (first peers) {}))))
    (is (not (realized? (get-in host [:business-book :snapshot]))))
    (is (= :denied (:error (read! {:room "missing"}))))
    (is (= :invalid (:error (read! {:from "2026-02-29"}))))
    (is (= :invalid (:error (read! {:from "2026-12-09" :through "2026-12-08"}))))
    (is (= :invalid (:error (read! {:view "ledger" :account "Assets:Unknown"}))))
    (is (= :invalid (:error (read! {:view "ledger"}))))
    (let [report (read! {:through "2026-12-31"})
          trial (read! {:through "2026-12-31" :view "trial"})]
      (is (= ["CAD" "USD"] (mapv :commodity (:balance-sheet report))))
      (is (= ["1160.50" "430.00"] (mapv :net (:income-statement report))))
      (is (= [true true] (mapv :balanced? (:balance-sheet report))))
      (is (= [true true] (mapv :balanced? (:trial-balance trial)))))
    (let [period {:from "2026-12-07" :through "2026-12-07"}]
      (is (= ["Software subscription"] (mapv :narration (:rows (read! (assoc period :view "journal"))))))
      (is (= "-89.50" (get-in (read! period) [:income-statement 0 :net])))
      (is (= "4910.50" (get-in (read! (assoc period :view "ledger" :account "Assets:Bank")) [:rows 0 :running]))))
    (is (empty? (:rows (read! {:view "journal" :as-of-tx 1}))))
    (testing "access to the room ends access to its book"
      (organization/change! organization (parse-uuid owner)
                            {:op :transfer :resource [:room (parse-uuid c/room)] :person (parse-uuid (first peers)) :command (random-uuid)})
      (organization/change! organization (parse-uuid (first peers))
                            {:op :remove-member :room (parse-uuid c/room) :person (parse-uuid owner) :command (random-uuid)})
      (is (nil? (books/visible host owner)))
      (is (= :denied (:error (read! {})))))))))))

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
