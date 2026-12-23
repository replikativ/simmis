(ns is.simm.model.book-report
  "Statements, journals and ledgers over a governed Kontor connection."
  (:require [clojure.walk :as walk]
            [datahike.api :as d]
            [kontor.reporting.ledger :as ledger]
            [kontor.reporting.trial :as trial])
  (:import [java.util Date]))

(def ^:private day-ms (* 24 60 60 1000))

(defn- end-of-day
  "The last millisecond of `d`'s UTC day — `:through` is inclusive, and an
   entry effective ON the reporting date belongs in it."
  ^java.util.Date [^java.util.Date d]
  (java.util.Date. (dec (+ (* day-ms (Math/floorDiv (.getTime d) (long day-ms))) day-ms))))

(defn- just-before
  "The instant before `d`'s UTC day starts: the opening balance of a period
   that begins on `d`."
  ^java.util.Date [^java.util.Date d]
  (java.util.Date. (dec (* day-ms (Math/floorDiv (.getTime d) (long day-ms))))))

(defn- ms [^java.util.Date d] (some-> d .getTime))

;; =============================================================================
;; Balances — kontor's trial balance, resolved to rows
;; =============================================================================

(defn balance-rows
  "kontor's trial balance at `as-of-valid` / `as-of-tx` as
   `[{:path :name :type :commodity :amount BigDecimal}]`, non-zero rows only.
   `trial-balance` returns eids; account and commodity identity is resolved
   here against the same cut."
  [conn {:keys [as-of-valid as-of-tx accounts]}]
  (let [snapshot (d/db conn)
        as-of-tx (or as-of-tx (Date.))
        balances (trial/trial-balance (atom snapshot)
                   (cond-> {:as-of-tx as-of-tx}
                     as-of-valid (assoc :as-of-valid as-of-valid)
                     accounts (assoc :accounts accounts)))
        db (d/as-of snapshot as-of-tx)]
    (->> balances
         (mapcat (fn [[account-eid by-commodity]]
                   (let [{:kontor.account/keys [path name type]}
                         (d/pull db [:kontor.account/path :kontor.account/name
                                     :kontor.account/type] account-eid)]
                     (for [[commodity-eid money] by-commodity]
                       {:path (str path)
                        :name name
                        :type type
                        :commodity (or (:kontor.commodity/symbol
                                        (d/pull db [:kontor.commodity/symbol] commodity-eid))
                                       "")
                        :amount (:amount money)}))))
         (remove #(zero? (.signum ^BigDecimal (:amount %))))
         (sort-by (juxt :commodity :path))
         vec)))

;; =============================================================================
;; Statements — pure arrangements of balance rows
;; =============================================================================

(def ^:private credit-normal #{:liability :equity :income})

(defn- natural
  "A balance in its type's natural sign: credit-normal types negated."
  [{:keys [type amount]}]
  (if (credit-normal type) (.negate ^BigDecimal amount) amount))

(defn- total [rows] (reduce (fn [^BigDecimal a ^BigDecimal b] (.add a b)) 0M rows))

(defn- section [rows type]
  (let [lines (->> rows
                   (filter #(= type (:type %)))
                   (mapv #(assoc % :amount (natural %))))]
    {:type type :lines lines :total (total (map :amount lines))}))

(defn balance-sheet
  "Assets against liabilities and equity, per commodity, from balance rows at
   the reporting date. Income and expense accounts are not closed into equity
   in these books, so their net — the result not yet closed — is shown as its
   own equity line; without it a sheet of correct balances would not balance.
   `:balanced?` is checked, not assumed."
  [rows]
  (->> (group-by :commodity rows)
       (sort-by key)
       (mapv (fn [[commodity rows]]
               (let [assets (section rows :asset)
                     liabilities (section rows :liability)
                     equity (section rows :equity)
                     result (.negate ^BigDecimal
                                     (total (map :amount (filter #(#{:income :expense} (:type %))
                                                                 rows))))
                     equity (cond-> equity
                              (not (zero? (.signum ^BigDecimal result)))
                              (-> (update :lines conj {:path "Result not yet closed"
                                                       :type :result
                                                       :amount result})
                                  (update :total #(.add ^BigDecimal % result))))
                     claims (.add ^BigDecimal (:total liabilities) ^BigDecimal (:total equity))]
                 {:commodity commodity
                  :assets assets
                  :liabilities liabilities
                  :equity equity
                  :liabilities-and-equity claims
                  :balanced? (zero? (.compareTo ^BigDecimal (:total assets) claims))})))))

(defn- movement
  "Per [path commodity], closing minus opening — what happened IN the period."
  [opening closing]
  (let [k (juxt :path :commodity)
        open (into {} (map (juxt k :amount)) opening)]
    (->> closing
         (concat (map #(assoc % :amount 0M) (remove (comp (set (map k closing)) k) opening)))
         (map (fn [r] (assoc r :amount (.subtract ^BigDecimal (:amount r)
                                                  ^BigDecimal (get open (k r) 0M)))))
         (remove #(zero? (.signum ^BigDecimal (:amount %)))))))

(defn income-statement
  "Income less expenses over the period, per commodity: the movement of every
   income and expense account between the opening and closing balance rows."
  [opening closing]
  (let [pl? #(#{:income :expense} (:type %))]
    (->> (movement (filter pl? opening) (filter pl? closing))
         (group-by :commodity)
         (sort-by key)
         (mapv (fn [[commodity rows]]
                 (let [income (section rows :income)
                       expenses (section rows :expense)]
                   {:commodity commodity
                    :income income
                    :expenses expenses
                    :net (.subtract ^BigDecimal (:total income) ^BigDecimal (:total expenses))}))))))

(defn trial-balance
  "Every account with a balance, split into debit and credit columns, with the
   per-commodity totals and whether they agree."
  [rows]
  (->> (group-by :commodity rows)
       (sort-by key)
       (mapv (fn [[commodity rows]]
               (let [lines (mapv (fn [{:keys [^BigDecimal amount] :as r}]
                                   (assoc r
                                          :debit (when (pos? (.signum amount)) amount)
                                          :credit (when (neg? (.signum amount)) (.negate amount))))
                                 rows)
                     debits (total (keep :debit lines))
                     credits (total (keep :credit lines))]
                 {:commodity commodity :lines lines
                  :debits debits :credits credits
                  :balanced? (zero? (.compareTo ^BigDecimal debits credits))})))))

;; =============================================================================
(defn- wire
  "BigDecimals as their digit strings,
   so the scale the book stored survives the trip."
  [x]
  (walk/postwalk #(if (decimal? %) (.toPlainString ^BigDecimal %) %) x))

(defn- journal-row [db id]
  (let [tx (d/entity db id)]
    {:id id :date (ms (:kontor.transaction/effective-date tx))
     :posted-at (ms (:kontor.transaction/posted-at tx))
     :narration (:kontor.transaction/narration tx)
     :state (:kontor.transaction/state tx)
     :by (:kontor.actor/uid (:kontor.transaction/posted-by tx))
     :reverses? (some? (:kontor.transaction/reverses tx))
     :reversed? (some? (seq (:kontor.transaction/_reverses tx)))
     :journal (:kontor.journal/code (:kontor.transaction/journal tx))
     :postings (->> (:kontor.posting/_transaction tx)
                    (map (fn [p]
                           {:path (:kontor.account/path (:kontor.posting/account p))
                            :commodity (:kontor.commodity/symbol (:kontor.posting/commodity p))
                            :amount (:kontor.posting/amount p)}))
                    (sort-by (juxt #(- (.signum ^BigDecimal (:amount %))) :path)) vec)}))

(defn- page [rows offset]
  (let [items (vec (take 26 (drop offset rows)))]
    (cond-> {:rows (vec (take 25 items)) :offset offset}
      (> (count items) 25) (assoc :next (+ offset 25)))))

(defn- running-balances
  "An account's entries with the balance after each, per commodity. Entries of
   one day follow the order they were posted in, which Kontor leaves open."
  [conn account dimensions]
  (->> (ledger/postings-against conn account dimensions)
       (sort-by (juxt (comp ms :valid-from) :transaction :posting))
       (reductions (fn [[totals _] {:keys [commodity amount] :as entry}]
                     (let [total (+ (get totals commodity 0M) (:amount amount))]
                       [(assoc totals commodity total) (assoc entry :running total)]))
                   [{} nil])
       (keep second) vec))

(defn report
  "One immutable, dedicated business book. Effective dates select a period.
   Transaction time determines which corrections were known."
  [snapshot {:keys [from through as-of-tx account view offset] :or {offset 0 view "statements"}}]
  (let [conn (atom snapshot)
        cut (or as-of-tx (Date.))
        db (d/as-of snapshot cut)
        end (end-of-day (or through (Date.)))
        start (when from (just-before from))
        in-period? #(and (or (nil? start) (< (ms start) %)) (<= % (ms end)))
        dimensions {:as-of-tx cut :as-of-valid end}]
    (when (or (and start (not (.before start end)))
              (and (= view "ledger") (not account)))
      (throw (ex-info "Invalid reporting period or account" {:reason :invalid})))
    (wire
     (case view
       "journal"
       (->> (d/q '[:find ?tx ?day :where [?tx :kontor.transaction/effective-date ?day]] db)
            (filter #(in-period? (ms (second %))))
            (sort-by (fn [[tx day]] [(- (ms day)) (- tx)]))
            (map #(journal-row db (first %)))
            (#(page % offset)))
       "ledger"
       (let [eid (:db/id (d/entity db [:kontor.account/path account]))]
         (when-not eid (throw (ex-info "No such account" {:reason :invalid})))
         ;; Compute running balances before filtering so the opening amount
         ;; includes earlier transactions. Only resolve and send the page.
         (let [entries (running-balances conn eid dimensions)
               selected (page (filter #(in-period? (ms (:valid-from %))) (rseq entries)) offset)]
           (assoc selected :path account
                  :rows (mapv (fn [{:keys [transaction valid-from amount running narration commodity]}]
                                {:transaction transaction :date (ms valid-from) :narration narration
                                 :commodity (:kontor.commodity/symbol (d/entity db commodity))
                                 :amount (:amount amount) :running running})
                              (:rows selected)))))
       "accounts"
       {:accounts (vec (sort (d/q '[:find [?path ...] :where [_ :kontor.account/path ?path]] db)))}
       (let [closing (balance-rows conn dimensions)
             opening (when start (balance-rows conn (assoc dimensions :as-of-valid start)))]
         (case view
           "trial" {:trial-balance (trial-balance closing)}
           "statements" {:balance-sheet (balance-sheet closing)
                         :income-statement (income-statement opening closing)}))))))
