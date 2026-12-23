(ns is.simm.desktop.books
  "The business books of rooms. A room's owner may keep one book there, with
   its own database. Everyone in the room can read it, and nobody else, so
   private accounts belong in a private room. Only the owner posts. Posted
   entries never change: a mistake is reversed by a second entry."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as d]
            [hasch.core :as hasch]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.period :as period]
            [is.simm.model.book-report :as report]
            [kontor.book :as book]
            [kontor.book.build :as build]
            [kontor.core :as kontor]
            [kontor.gate :as gate]
            [kontor.governance :as governance])
  (:import [java.util Currency Date]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(def ^:private schema
  [{:db/ident :simmis.book/key :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :simmis.book/title :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :simmis.book/currency :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   ;; One row per accepted command, so that a retry does not post twice.
   {:db/ident :simmis.book-command/id :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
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

(defn- about [conn] (d/entity @conn [:simmis.book/key :self]))

(defn- config [root room]
  (let [folder (io/file (.getCanonicalFile (io/file root)) (str "book-" (parse-uuid room)))]
    {:schema-flexibility :write :keep-history? true
     :store {:backend :file :path (.getPath folder) :id (hasch/uuid [::store room])}}))

(defn- open! [config]
  (when-not (d/database-exists? config) (d/create-database config))
  (let [conn (d/connect config)]
    (try
      (when-not (d/entity @conn [:db/ident :simmis.book-command/request])
        (kontor/install-schema! conn)
        (d/transact conn schema))
      (governance/govern! conn)
      conn
      (catch Throwable e (d/release conn) (throw e)))))

(defn with-books
  "Call `serve` with a function that returns the open book of a room, or nil.
   With `create?` it makes an empty one. Each opens on first use."
  [root serve]
  (let [stores (atom {})
        lookup (fn lookup
                 ([room] (lookup room false))
                 ([room create?]
                  (locking stores
                    (check @stores :unavailable)
                    (or (get @stores room)
                        (let [config (config root room)]
                          (when (or create? (.isDirectory (io/file (get-in config [:store :path]))))
                            (let [conn (open! config)]
                              (swap! stores assoc room conn)
                              conn)))))))]
    (try (serve lookup)
         (finally
           (doseq [conn (locking stores (vals (first (reset-vals! stores nil))))]
             (governance/ungovern! conn)
             (d/release conn))))))

(defn- book
  "The book of this room if its creation finished."
  [{:keys [books room-id]}]
  (when-let [conn (when books (books room-id))]
    (when (:simmis.book/title (about conn)) conn)))

(defn visible
  "The title of the room's book for anyone who can read the room."
  [desk actor]
  (when (access/can? desk actor :read)
    (some-> (book desk) about :simmis.book/title)))

(defn- day ^Date [date] (Date. (long (:from (period/coordinates {:date date})))))

(defn read-report [desk actor {:keys [from through as-of-tx] :as request}]
  (check (access/can? desk actor :read) :denied)
  (let [conn (book desk)
        names (access/people desk)]
    (check conn :missing)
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

(defn recorded? [desk command]
  (boolean (some-> (:books desk) (as-> books (books (:room-id desk))) deref
                   (d/entity [:simmis.book-command/id (parse-uuid command)]))))

(defn command!
  "Start the book, post an entry or reverse one, once per command."
  [{:keys [books room-id] :as desk} actor {:keys [op command title] :as cmd}]
  (check (and books (access/can? desk actor :admin)) :denied)
  (let [conn (if (= op :create-book)
               (do (currency (:currency cmd)) (books room-id true))
               (or (book desk) (check nil :missing)))
        request (pr-str (into (sorted-map) (assoc cmd :actor actor)))
        id (parse-uuid command)
        prior (d/entity @conn [:simmis.book-command/id id])]
    (if prior
      (check (= request (:simmis.book-command/request prior)) :conflict)
      (gate/transact-with-validation conn
        (conj (vec (case op
                     :create-book
                     (do (check (nil? (:simmis.book/title (about conn))) :conflict)
                         (into [{:simmis.book/key :self :simmis.book/title (str/trim title) :simmis.book/currency (:currency cmd)}
                                (currency (:currency cmd))
                                {:kontor.journal/code "GEN" :kontor.journal/name "General journal" :kontor.journal/type :general}]
                               (map account) starting-accounts))
                     :post-entry (entry! conn actor cmd)
                     :reverse-entry (reversal! conn actor cmd)))
              {:simmis.book-command/id id :simmis.book-command/request request})))
    {:receipt (select-keys cmd [:op :command :room])}))
