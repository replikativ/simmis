(ns is.simm.desktop.books
  "The business book of a Memory, in the database that holds its files. So
   whoever may read, propose or decide there may do the same with its book,
   and an entry and a file can be published together. Posted entries never
   change: a mistake is reversed by a second entry. The caller authorizes."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [is.simm.model.book-report :as report]
            [kontor.book :as book]
            [kontor.book.build :as build]
            [kontor.core :as kontor]
            [kontor.gate :as gate]
            [kontor.governance :as governance])
  (:import [java.time LocalDate ZoneOffset]
           [java.time.format DateTimeParseException]
           [java.util Currency Date]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(def ^:private schema
  [{:db/ident :simmis.book/key :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :simmis.book/title :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :simmis.book/currency :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   ;; One row per accepted command, so that a retry does not post twice.
   {:db/ident :simmis.book-command/id :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :simmis.book-command/actor :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :simmis.book-command/request :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])

(def ^:private types
  {"Assets" :asset "Liabilities" :liability "Equity" :equity "Income" :income "Expenses" :expense})

(def ^:private starting-accounts
  ["Assets:Bank" "Assets:Receivable" "Liabilities:Payable" "Liabilities:Sales tax" "Equity:Owner"
   "Income:Sales" "Expenses:Software" "Expenses:Services" "Expenses:Other"])

(defn- account [path]
  (check (and (<= (count path) 120) (re-matches #"[A-Z][a-z]+(:[\p{L}\p{N}][\p{L}\p{N} .&'()/-]*)+" path)) :invalid-account)
  {:kontor.account/path path :kontor.account/name (last (str/split path #":"))
   :kontor.account/type (or (types (first (str/split path #":"))) (check nil :invalid-account))})

(defn- currency [code]
  (let [c (try (Currency/getInstance ^String code) (catch IllegalArgumentException _ nil))]
    (check (and c (nat-int? (.getDefaultFractionDigits ^Currency c))) :invalid-currency)
    {:kontor.commodity/symbol code :kontor.commodity/name (.getDisplayName ^Currency c java.util.Locale/ENGLISH)
     :kontor.commodity/precision (long (.getDefaultFractionDigits ^Currency c))}))

(defn- about [conn]
  ;; A Memory without a book does not know these attributes.
  (let [db @conn]
    (when (d/entity db [:db/ident :simmis.book/title])
      (d/entity db [:simmis.book/key :self]))))

(defn title
  "The title of the book this Memory keeps, or nil."
  [conn]
  (:simmis.book/title (about conn)))

(defn guard!
  "Have Kontor check every write to a Memory that keeps a book. Call when its
   store opens. Files are written to the same store and pass unchanged."
  [conn]
  (when (title conn) (governance/govern! conn))
  conn)

(defn unguard! [conn] (governance/ungovern! conn))

(defn- today [] (LocalDate/now ZoneOffset/UTC))

(defn- day ^Date [date]
  (let [date (try (if date (LocalDate/parse date) (today)) (catch DateTimeParseException _ nil))]
    (check (and date (<= 1 (.getYear ^LocalDate date) 9999)) :invalid)
    (Date/from (.toInstant (.atStartOfDay ^LocalDate date ZoneOffset/UTC)))))

(defn read-report
  "The report of `report/report` with days as text. `names` maps who posted
   an entry to what to call them."
  [conn names {:keys [from through as-of-tx] :as request}]
  (let [conn (atom @conn)]
    (check (title conn) :missing)
    (cond-> (merge {:entries (or (d/q '[:find (count ?t) . :where [?t :kontor.transaction/effective-date]] @conn) 0)
                    :paths (:accounts (report/report @conn {:view "accounts"}))}
                   (report/report @conn (cond-> request
                                   from (assoc :from (day from))
                                   through (assoc :through (day through))
                                   as-of-tx (assoc :as-of-tx (Date. (long as-of-tx))))))
      true (assoc :currency (:simmis.book/currency (about conn)))
      (= "journal" (:view request)) (update :rows #(mapv (fn [row] (update row :by names)) %)))))

(defn- lines
  "One account and amount per line, a positive amount being a debit."
  [text digits]
  (let [rows (for [line (str/split-lines text) :when (not (str/blank? line))]
               (let [[_ path amount] (re-matches #"\s*(\S.*?)\s+(-?\d{1,12}(?:\.\d{1,4})?)\s*" line)
                     amount (some-> amount bigdec)]
                 (check (and amount (not (zero? amount)) (<= (.scale (.stripTrailingZeros ^BigDecimal amount)) digits)) :invalid-amount)
                 {:account path :amount (.setScale ^BigDecimal amount (int digits))}))]
    (check (<= 2 (count rows) 50) :invalid)
    (check (zero? (reduce + (map :amount rows))) :unbalanced)
    (vec rows)))

(defn- entry! [conn actor {:keys [command date note] :as cmd}]
  (let [{digits :kontor.commodity/precision :as commodity} (currency (or (:currency cmd) (:simmis.book/currency (about conn))))
        postings (lines (:lines cmd) digits)]
    ;; Names used for the first time. An entry refers to them by lookup.
    (d/transact conn (into [commodity {:kontor.actor/uid actor}]
                           (comp (map :account) (distinct) (remove #(d/entity @conn [:kontor.account/path %])) (map account))
                           postings))
    (build/entry-tx-data {:journal "GEN" :commodity (:kontor.commodity/symbol commodity) :actor actor
                          :external-id command :effective-date (day date) :narration (str/trim note) :postings postings})))

(defn- reversal! [conn actor {:keys [command entry date]}]
  (let [{:kontor.transaction/keys [effective-date narration] :as original} (d/entity @conn entry)
        date (if date (day date) (max-key #(.getTime ^Date %) (or effective-date (Date. 0)) (day nil)))]
    (check (and effective-date (not (:kontor.transaction/reverses original))) :invalid)
    (check (not (.before ^Date date effective-date)) :invalid-date)
    (check (nil? (d/q '[:find ?t . :in $ ?e :where [?t :kontor.transaction/reverses ?e]] @conn entry)) :reversed)
    (d/transact conn [{:kontor.actor/uid actor}])
    (book/reverse-tx-data @conn {:transaction entry :reversal-date date :actor actor :external-id command
                                 :narration (str "Reversal: " narration)})))

(defn recorded? [conn actor command]
  (boolean (and actor (title conn)
                (= actor (:simmis.book-command/actor (d/entity @conn [:simmis.book-command/id (parse-uuid command)]))))))

(defn- start!
  "Everything but the title, which makes it a book. An interrupted start can
   be repeated."
  [conn {:keys [currency] :as cmd}]
  (let [money (is.simm.desktop.books/currency currency)]
    (check (nil? (title conn)) :conflict)
    (kontor/install-schema! conn)
    (d/transact conn schema)
    (governance/govern! conn)
    (into [{:simmis.book/key :self :simmis.book/title (str/trim (:title cmd)) :simmis.book/currency currency}
           money
           {:kontor.journal/code "GEN" :kontor.journal/name "General journal" :kontor.journal/type :general}]
          (map account) starting-accounts)))

(defn command!
  "Start the book, post an entry or reverse one, once per command."
  [conn actor {:keys [op command] :as cmd}]
  (check (or (= op :create-book) (title conn)) :missing)
  (let [;; The path to the Memory may differ when a command is repeated.
        request (pr-str (into (sorted-map) (dissoc cmd :room :memory :generation)))
        id (parse-uuid command)
        prior (when (title conn) (d/entity @conn [:simmis.book-command/id id]))]
    (if prior
      (check (= [actor request] ((juxt :simmis.book-command/actor :simmis.book-command/request) prior)) :conflict)
      (let [tx (case op
                 :create-book (start! conn cmd)
                 :post-entry (entry! conn actor cmd)
                 :reverse-entry (reversal! conn actor cmd))]
        (gate/transact-with-validation conn
          (conj (vec tx) {:simmis.book-command/id id :simmis.book-command/actor actor
                          :simmis.book-command/request request}))))
    {:receipt (select-keys cmd [:op :command :room :memory])}))
