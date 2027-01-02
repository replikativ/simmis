(ns is.simm.desktop.credit
  "Who pays for model calls. The organization's own database keeps two kinds of
   money, in microdollars at provider list price: the company's credit and each
   person's own credit. Kontor conserves both, so neither can go below zero.

   A person spends in two steps. Their monthly allowance is a limit on what they
   may take from the company's credit, so an unused allowance needs no booking
   to expire. Only when it is used up does their own credit pay, which never
   expires and which nobody can take back.

   A hold sets money aside for one room before a Run spends it and is settled
   with what was really spent. The hold names the room so that a restart can
   finish it, and so that the owner of the room can limit what is spent there in
   a month. No listing for admins may include it: the bill would reveal who
   works in a private room."
  (:require [datahike.api :as d]
            [hasch.core :as hasch]
            [kontor.resource :as kontor])
  (:import [java.time Instant YearMonth ZoneOffset]
           [java.util Date]))

(def unit "microUSD")

(def schema
  (mapv (fn [[ident type & [unique]]]
          (cond-> {:db/ident ident :db/valueType type :db/cardinality :db.cardinality/one}
            unique (assoc :db/unique unique)))
        [[:simmis.party/allowance :db.type/long]        ; per month, instead of the organization's
         [:simmis.organization/allowance :db.type/long] ; per month, for everyone else
         [:simmis.hold/id :db.type/uuid :db.unique/identity]
         [:simmis.hold/person :db.type/ref]
         [:simmis.hold/room :db.type/uuid]
         [:simmis.hold/month :db.type/string]
         [:simmis.hold/at :db.type/instant]
         [:simmis.hold/company :db.type/long]           ; held of the allowance
         [:simmis.hold/own :db.type/long]               ; held of the person's own credit
         [:simmis.hold/spent :db.type/long]             ; once settled, allowance first
         [:simmis.hold/open? :db.type/boolean]]))

(def company (hasch/uuid [::company]))
(def held (hasch/uuid [::held]))
(defn- own [person] (hasch/uuid [::own person]))
(def ^:private ref* kontor/account-ref)

(defn install!
  "Also registers the rules that conserve the money, so call it at every open."
  [conn]
  (when-not (d/entity @conn [:db/ident :simmis.hold/open?]) (d/transact conn schema))
  (kontor/install! conn)
  (when-not (d/entity @conn [:kontor.commodity/symbol unit])
    (kontor/install-unit! conn {:symbol unit :name "Micro US dollars" :precision 0}))
  (kontor/open-account! conn {:id company :name "Company credit"})
  (kontor/open-account! conn {:id held :name "Held for running agents"}))

(defn- refuse! [reason] (throw (ex-info (name reason) {:reason reason})))

(defn- balance [db wallet]
  (if (d/entity db (ref* wallet))
    (long (get (kontor/balance (atom db) (ref* wallet)) unit 0))
    0))

(defn- transfer [id kind source destination microdollars]
  (when (pos? microdollars)
    (let [now (Date.)]
      (kontor/transfer-tx-data {:id id :kind kind :source source :destination destination
                                :resources {unit (bigdec microdollars)} :tx-tempid (str id)
                                :effective-date now :posted-at now}))))

(defn this-month [] (str (YearMonth/from (.atOffset (Instant/now) ZoneOffset/UTC))))

(defn- holds [db person month]
  (->> (d/q '[:find [?h ...] :in $ ?id ?month
              :where [?p :party/id ?id] [?h :simmis.hold/person ?p] [?h :simmis.hold/month ?month]]
            db person month)
       (map #(d/entity db %))))

(defn- from-company
  "What a hold took from the allowance. Until it is settled, all it holds."
  [{:simmis.hold/keys [open? company spent]}]
  (if open? company (min company spent)))

(defn- limit [db person]
  (or (:simmis.party/allowance (d/entity db [:party/id person]))
      (:simmis.organization/allowance (d/entity db [:simmis.organization/key :self])) 0))

(defn- personal [db person rows]
  (let [limit (limit db person)
        used (reduce + (map from-company rows))
        left (max 0 (min (- limit used) (balance db company)))
        own (balance db (own person))]
    {:allowance limit :used used :own own :available (+ left own)}))

(defn statement
  "One person's money this month. Only they may see all of it."
  [db person]
  (let [month (this-month)
        rows (holds db person month)]
    (assoc (personal db person rows)
           :month month
           :held (reduce + (map #(+ (:simmis.hold/company %) (:simmis.hold/own %)) (filter :simmis.hold/open? rows)))
           :rooms (->> (remove :simmis.hold/open? rows)
                       (reduce (fn [m h] (update m (:simmis.hold/room h) (fnil + 0) (:simmis.hold/spent h))) {})
                       (filter (comp pos? val)) (sort-by (juxt (comp - val) (comp str key)))
                       (mapv (fn [[room spent]] {:room room :spent spent}))))))

(defn usage
  "What an admin may know about one person: their limit and how much of it is
   used. Not where, and not what they pay for themselves."
  [db person]
  {:allowance (limit db person)
   :used (reduce + (map from-company (holds db person (this-month))))
   :own-limit? (some? (:simmis.party/allowance (d/entity db [:party/id person])))})

(defn- room-limit [db room]
  (:simmis.room/monthly-limit (d/entity db [:room/id room])))

(defn- room-totals [db room month limit]
  (let [rows (->> (d/q '[:find [?h ...] :in $ ?room ?month
                          :where [?h :simmis.hold/room ?room] [?h :simmis.hold/month ?month]]
                        db room month)
                  (map #(d/entity db %)))
        held (reduce + (map #(+ (:simmis.hold/company %) (:simmis.hold/own %)) (filter :simmis.hold/open? rows)))
        spent (reduce + (map :simmis.hold/spent (remove :simmis.hold/open? rows)))]
    (cond-> {:spent spent :held held}
      limit (assoc :limit limit :left (max 0 (- limit spent held))))))

(defn room-budget [db room]
  (room-totals db room (this-month) (room-limit db room)))

(defn spending
  "Room spending power on one database value and UTC month. Only the
   display needs room totals when the owner has set no limit."
  [db person room include-budget?]
  (let [month (this-month)
        {:keys [available own]} (personal db person (holds db person month))
        limit (room-limit db room)
        {:keys [left] :as budget} (when (or limit include-budget?)
                                    (room-totals db room month limit))]
    (cond-> {:month month :company (- available own)
             :available (min available (or left available))
             :limited? (boolean (and left (< left available)))}
      include-budget? (assoc :budget (dissoc budget :left))
      (not (pos? available)) (assoc :unfunded :no-credit)
      (and (pos? available) left (zero? left)) (assoc :unfunded :room-spent))))

(defn overview [db]
  {:month (this-month) :company (balance db company)
   :allowance (:simmis.organization/allowance (d/entity db [:simmis.organization/key :self]) 0)})

;; Commands of admins. The organization authorizes them and records who and when.

(defn change-tx
  "Add to the company's credit, or take away what is not spent or held."
  [db id microdollars]
  (when (or (zero? microdollars) (neg? (+ (balance db company) microdollars))) (refuse! :invalid))
  (if (pos? microdollars)
    (transfer id :mint kontor/source-account (ref* company) microdollars)
    (transfer id :consume (ref* company) kontor/sink-account (- microdollars))))

(defn start!
  "What a new instance begins with, once. Later starts change nothing."
  [conn {:keys [credit allowance]}]
  (let [id (hasch/uuid [::start])]
    (when-not (kontor/receipt conn id)
      (d/transact conn
        (into [] cat [(when allowance [{:simmis.organization/key :self :simmis.organization/allowance allowance}])
                      (transfer id :mint kontor/source-account (ref* company) (or credit 0))])))))

(defn top-up!
  "Credit a person's own money once per payment. `id` is the payment's uuid."
  [conn {:keys [id person microdollars]}]
  (kontor/open-account! conn {:id (own person) :name "Own credit"})
  (kontor/mint! conn {:id id :destination (ref* (own person)) :resources {unit (bigdec microdollars)}}))

;; Holds

(defn- hold-tx [db {:keys [id person room most]}]
  (let [{:keys [month available unfunded] shared-left :company} (spending db person room false)
        amount (min most available)
        shared (min amount shared-left)]
    (when unfunded (refuse! unfunded))
    (when-not (pos? amount) (refuse! :room-spent))
    (into [{:simmis.hold/id id :simmis.hold/person [:party/id person] :simmis.hold/room room
            :simmis.hold/month month :simmis.hold/at (Date.) :simmis.hold/open? true
            :simmis.hold/company shared :simmis.hold/own (- amount shared)}]
          cat
          [(transfer (hasch/uuid [id :company]) :grant (ref* company) (ref* held) shared)
           (transfer (hasch/uuid [id :own]) :grant (ref* (own person)) (ref* held) (- amount shared))])))

(defn hold!
  "Set aside up to `:most` for one room and return how much it was."
  [conn {:keys [id] :as request}]
  ;; Only the writer decides. A concurrent hold may have used up a quote.
  (let [{:keys [db-after]} (d/transact conn [[:db.fn/call hold-tx request]])
        h (d/entity db-after [:simmis.hold/id id])]
    (+ (:simmis.hold/company h) (:simmis.hold/own h))))

(defn open-holds
  "Unsettled holds of a room, oldest first."
  [db room]
  (->> (d/q '[:find [?h ...] :in $ ?room :where [?h :simmis.hold/open? true] [?h :simmis.hold/room ?room]] db room)
       (map #(d/entity db %))
       (sort-by (juxt :simmis.hold/at (comp str :simmis.hold/id)))
       (mapv (fn [h] {:id (:simmis.hold/id h) :person (:party/id (:simmis.hold/person h))
                      :amount (+ (:simmis.hold/company h) (:simmis.hold/own h))}))))

(defn- settle-tx [db id spent]
  (let [{:simmis.hold/keys [open? person] shared :simmis.hold/company mine :simmis.hold/own} (d/entity db [:simmis.hold/id id])]
    (when open?
      (when-not (<= 0 spent (+ shared mine)) (refuse! :invalid))
      (let [from-shared (min shared spent)
            back (fn [k wallet n] (transfer (hasch/uuid [id k]) :return (ref* held) (ref* wallet) n))]
        (into [{:simmis.hold/id id :simmis.hold/open? false :simmis.hold/spent spent}]
              cat
              [(transfer (hasch/uuid [id :spent]) :consume (ref* held) kontor/sink-account spent)
               (back :company-back company (- shared from-shared))
               (back :own-back (own (:party/id person)) (- mine (- spent from-shared)))])))))

(defn settle!
  "Pay what a hold really cost and give back the rest, once."
  [conn id spent]
  (d/transact conn [[:db.fn/call (fn [db] (or (settle-tx db id spent) []))]]))
