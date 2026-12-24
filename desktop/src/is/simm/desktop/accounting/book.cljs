(ns is.simm.desktop.accounting.book
  "The business books of Memories. All amounts arrive as decimal strings from
   Kontor. Only people who can edit the Memory see the forms that write."
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.command-status :as command-status]
            [is.simm.desktop.ui.date-picker :as dates]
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

(defn- transactions [{:keys [rows path offset next]} account change! reverse!]
  (el/div {}
    (when path (el/h3 {} path))
    (cond
      (empty? rows) (el/p {} "No entries in this period.")
      path (table ["Date" "Entry" "Currency" "Amount" "Running balance"]
                  (mapv (fn [{:keys [date narration commodity amount running]}]
                          [(dates/day date) narration commodity amount running]) rows))
      :else (mapv (fn [{:keys [id date journal narration postings by reversed? reverses?]}]
                    (el/section {:key id}
                      (el/h3 {} (str (dates/day date) " · " narration))
                      (table [journal "Currency" "Signed amount"]
                             (mapv (fn [{:keys [path commodity amount]}]
                                     [(account path) commodity amount]) postings))
                      (el/div {:class "activity-links"}
                        (el/span {:class "team-note"} (str (when by (str "Posted by " by)) (when reversed? " · Reversed")))
                        (when (and reverse! (not reversed?) (not reverses?))
                          (el/button {:class "thread-action" :aria-label (str "Reverse · " narration)
                                      :on-click #(when (js/confirm (str "Reverse “" narration "”?\n\nThis posts an opposite entry dated today. Both stay in the journal."))
                                                   (reverse! id))} "Reverse"))))) rows))
    (el/div {:class "activity-links"}
      (when (pos? offset)
        (el/button {:class "thread-action" :on-click #(change! {:offset (max 0 (- offset 25))})} "Newer"))
      (when next
        (el/button {:class "thread-action" :on-click #(change! {:offset next})} "Older")))))

(defn- form-values [^js event]
  (.preventDefault event)
  (let [data (js/FormData. (.-currentTarget event))]
    #(str/trim (or (.get data %) ""))))

(defn- path
  "How a command reaches a Memory."
  [{:keys [id room generation]}]
  (cond-> {:memory id :generation generation} room (assoc :room room)))

(defn- start [{:keys [without waiting]} dispatch!]
  (el/details {:class "book-form" :key (str "start-" (count without))}
    (el/summary {} "Start a book")
    (el/form {:class "file-toolbar"
              :on-submit #(let [value (form-values %)]
                            (dispatch! [:act (merge {:op :create-book :title (value "title") :currency (str/upper-case (value "currency"))}
                                                    (some (fn [m] (when (= (value "memory") (:id m)) (path m))) without))]))}
      (el/element :select {:name "memory" :aria-label "Memory for the book"}
        (mapv (fn [{:keys [id title]}] (el/element :option {:key id :value id} title)) without))
      (el/input {:name "title" :placeholder "Company name" :aria-label "Title of the book" :required true :maxlength 80})
      (el/input {:name "currency" :placeholder "USD" :aria-label "Currency" :required true :minlength 3 :maxlength 3 :size 5})
      (el/button {:type "submit" :disabled (boolean waiting)} "Start book"))
    (el/p {:class "team-note"} "A book belongs to a Memory. Whoever can read the Memory, agents included, can read its book, and people who can edit it can post.")))

(defn- post [{:keys [waiting result request]} dispatch!]
  (let [{:keys [entries paths currency]} result]
    ;; A posted entry changes the count and so clears the form.
    (el/details {:class "book-form" :key (str "post-" (:memory request) "-" entries) :open (boolean (and entries (zero? entries)))}
      (el/summary {} "Post an entry")
      (el/form {:class "file-toolbar"
                :on-submit #(let [value (form-values %) amount (value "amount")]
                              (dispatch! [:act (merge (select-keys request [:room :memory :generation])
                                                      {:op :post-entry :date (value "date") :note (value "note")
                                                       :lines (str (value "debit") " " amount "\n" (value "credit") " -" amount)})]))}
        (el/input {:name "date" :type "date" :aria-label "Entry date" :required true
                   :ref (fn [^js node] (when node (set! (.-defaultValue node) (dates/day (js/Date.now)))))})
        (el/input {:name "note" :placeholder "What happened" :aria-label "Entry note" :required true :maxlength 200})
        (el/input {:name "debit" :list "book-accounts" :placeholder "To account" :aria-label "Debit account" :required true :maxlength 120})
        (el/input {:name "credit" :list "book-accounts" :placeholder "From account" :aria-label "Credit account" :required true :maxlength 120})
        (el/input {:name "amount" :inputmode "decimal" :pattern "[0-9]+([.][0-9]+)?" :placeholder (str "Amount in " currency)
                   :aria-label "Entry amount" :required true :maxlength 16})
        (el/button {:type "submit" :disabled (boolean waiting)} "Post"))
      (el/element :datalist {:id "book-accounts"}
        (mapv (fn [path] (el/element :option {:key path :value path} path)) paths))
      (el/p {:class "team-note"} "The first account is debited, the second credited. A bill you paid goes from Assets:Bank to an expense account. New account names are created when first used. Entries with more lines can be posted by an assistant over MCP."))))

(defn view [{:keys [books without result request picker waiting] :as state} dispatch!]
  (let [{:keys [memory view from through as-of-tx]} request
        writable? (:writable? (some #(when (= memory (:id %)) %) books))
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
            (el/element :select {:aria-label "Book" :on-change #(select! {:memory (.. % -target -value)})}
              (when-not memory (el/element :option {:value "" :disabled true :selected true} "Select a book"))
              (mapv (fn [{:keys [id title book]}]
                      (el/element :option {:key id :value id :selected (= memory id)} (str book " · " title))) books))))
        (command-status/view state dispatch!)
        (when (seq without) (start state dispatch!))
        (when (and writable? result (not (:error result))) (post state dispatch!))
        (if-not request
          (el/p {} "No book here yet. The owner of a Memory can start one.")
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
              (el/button {:class "thread-action" :on-click #(select! (select-keys request [:memory :view :account]))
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
                      (transactions result account change!
                                    (when (and writable? (not waiting))
                                      #(dispatch! [:act (merge (select-keys request [:room :memory :generation]) {:op :reverse-entry :entry %})])))))))))))
