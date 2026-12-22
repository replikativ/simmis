(ns is.simm.desktop.accounting.book
  "Read-only room book. All amounts arrive as decimal strings from Kontor."
  (:require [is.simm.desktop.ui.date-picker :as dates]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- table [headers rows]
  (el/div {:class "property-table"}
    (el/element :table {}
      (el/element :thead {}
        (el/element :tr {} (mapv #(el/element :th {:key %} %) headers)))
      (el/element :tbody {}
        (mapv (fn [i cells]
                (el/element :tr {:key i}
                  (mapv (fn [label cell] (el/element :td {:key label} cell)) headers cells)))
              (range) rows)))))

(defn- statements [result account]
  (let [section (fn [group label]
                  (into [[(el/strong {} label) (el/strong {} (:total group))]]
                        (map (fn [{:keys [path amount type]}]
                               [(if (= type :result) path (account path)) amount]))
                        (:lines group)))]
    (el/div {}
      (when (and (empty? (:balance-sheet result)) (empty? (:income-statement result)))
        (el/p {} "No balances at these dates."))
      (mapv (fn [{:keys [commodity income expenses net]}]
              (el/div {:key (str "income" commodity)}
                (el/h3 {} (str "Income statement · " commodity))
                (table ["Account" "Amount"]
                       (concat (section income "Revenue") (section expenses "Expenses")
                               [[(el/strong {} "Net income") (el/strong {} net)]]))))
            (:income-statement result))
      (mapv (fn [{:keys [commodity assets liabilities equity liabilities-and-equity balanced?]}]
              (el/div {:key (str "balance" commodity)}
                (el/h3 {} (str "Balance sheet · " commodity))
                (when-not balanced? (el/p {} "Assets and claims differ."))
                (table ["Account" "Amount"]
                       (concat (section assets "Assets") (section liabilities "Liabilities")
                               (section equity "Equity") [["Liabilities and equity" liabilities-and-equity]]))))
            (:balance-sheet result)))))

(defn- trial [result account]
  (if (seq (:trial-balance result))
    (el/div {}
      (mapv (fn [{:keys [commodity lines debits credits balanced?]}]
              (el/div {:key commodity}
                (el/h3 {} (str commodity (when-not balanced? " · Out of balance")))
                (table ["Account" "Debit" "Credit"]
                       (conj (mapv (fn [{:keys [path debit credit]}] [(account path) debit credit]) lines)
                             ["Total" debits credits]))))
            (:trial-balance result)))
    (el/p {} "No balances at these dates.")))

(defn- transactions [{:keys [rows path offset next]} account change!]
  (el/div {}
    (when path (el/h3 {} path))
    (cond
      (empty? rows) (el/p {} "No entries in this period.")
      path (table ["Date" "Entry" "Currency" "Amount" "Running balance"]
                  (mapv (fn [{:keys [date narration commodity amount running]}]
                          [(dates/day date) narration commodity amount running]) rows))
      :else (mapv (fn [{:keys [id date journal narration postings]}]
                    (el/section {:key id}
                      (el/h3 {} (str (dates/day date) " · " narration))
                      (table [journal "Currency" "Signed amount"]
                             (mapv (fn [{:keys [path commodity amount]}]
                                     [(account path) commodity amount]) postings)))) rows))
    (el/div {:class "activity-links"}
      (when (pos? offset)
        (el/button {:class "thread-action" :on-click #(change! {:offset (max 0 (- offset 25))})} "Newer"))
      (when next
        (el/button {:class "thread-action" :on-click #(change! {:offset next})} "Older")))))

(defn view [{:keys [books result request picker]} dispatch!]
  (let [{:keys [room view from through as-of-tx]} request
        select! #(dispatch! [:editor :accounting %])
        change! #(select! (merge (dissoc request :offset) %))
        switch! #(select! (assoc (dissoc request :account :offset) :view %))
        account (fn [path]
                  (el/button {:class "thread-action" :on-click #(change! {:view "ledger" :account path})} path))
        field (fn [k label value]
                (el/div {:class "date-caption"}
                  (el/span {} label)
                  (dates/field label value picker #(select! (assoc request :picker %))
                               (fn [day]
                                 (if day
                                   (change! {k (if (= k :as-of-tx)
                                                 (js/Date.parse (str day "T23:59:59.999Z")) day)})
                                   (select! (dissoc request k :offset)))))))]
    (el/div {:class "tasks-view team-view"}
      (el/div {:class "activity-view accounting-view"}
        (el/div {:class "settings-heading"}
          (el/h2 {} "Accounting")
          (when (seq books)
            (el/element :select {:aria-label "Room book" :on-change #(select! {:room (.. % -target -value)})}
              (when-not room (el/element :option {:value "" :disabled true :selected true} "Select a book"))
              (mapv (fn [{:keys [id title book]}]
                      (el/element :option {:key id :value id :selected (= room id)} (str title " · " book))) books))))
        (if-not request
          (el/p {} "No accessible book selected.")
          (el/div {}
            (el/div {:class "activity-tabs"}
              (mapv (fn [[id title]]
                      (let [on? (or (= id view) (and (= id "accounts") (= view "ledger")))]
                        (el/button {:key id :class (when on? "selected") :aria-pressed on?
                                    :on-click #(switch! id)} title)))
                    [["statements" "Statements"] ["trial" "Trial balance"] ["journal" "Journal"] ["accounts" "Accounts"]]))
            (el/div {:class "activity-links"}
              (field :from "From" from)
              (field :through "Through" through)
              (field :as-of-tx "Recorded by" (when as-of-tx (dates/day as-of-tx)))
              (el/button {:class "thread-action" :on-click #(select! (select-keys request [:room :view :account]))
                          :disabled (not (or from through as-of-tx))} "Reset dates"))
            (el/p {:class "team-note"}
              (case view
                "accounts" "The account list follows Recorded by only."
                "trial" "Trial balances include all entries through the closing date."
                "statements" "From limits income and expenses. The balance sheet shows closing balances."
                "Dates are inclusive in UTC.") " Recorded by shows what was known at the end of that UTC day.")
            (cond
              (and from through (pos? (compare from through))) (el/p {} "From must be on or before Through.")
              (nil? result) (el/p {} "Loading book…")
              (:error result) (el/p {} "Check the reporting dates and book access.")
              :else (case view
                      "statements" (statements result account)
                      "trial" (trial result account)
                      "accounts" (el/div {} (mapv #(el/div {:key %} (account %)) (:accounts result)))
                      (transactions result account change!)))))))))
