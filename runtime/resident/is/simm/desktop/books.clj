(ns is.simm.desktop.books
  "Read a host-bound business book. A room grant and a book grant are both required."
  (:require [datahike.api :as d]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.period :as period]
            [is.simm.model.book-report :as report]
            [kontor.book.build :as build]
            [kontor.core :as kontor]
            [kontor.governance :as governance])
  (:import [java.util Date]))

(defn visible [desk actor]
  (let [{:keys [readers title]} (:business-book desk)]
    (when (and (contains? readers actor) (access/can? desk actor :read)) title)))

(defn read-report [desk actor {:keys [from through as-of-tx] :as request}]
  (when-not (visible desk actor)
    (throw (ex-info "Book access required" {:reason :denied})))
  (let [date #(Date. (long (:from (period/coordinates {:date %}))))
        snapshot @(:snapshot (:business-book desk))]
    (report/report snapshot (cond-> request
                              from (assoc :from (date from))
                              through (assoc :through (date through))
                              as-of-tx (assoc :as-of-tx (Date. (long as-of-tx)))))))

(defn demo [owner]
  ;; Isolated, regenerated fixture. No business or wallet writes in a room.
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
