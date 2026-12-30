(ns is.simm.desktop.usage
  "What rooms used of this server, by the hour: processor time, memory and disk for as
   long as they were held, and what programs exchanged with sites.

   A row belongs to one room, one hour, one start of the server and the person who owned
   the room then. It holds totals, so writing it again changes nothing twice. Rows are
   written every minute while something is used. A crash loses what came since, which
   nobody pays for. An hour counts from the minute in which it was measured.

   No listing for admins may name a room, as for credit."
  (:require [datahike.api :as d]
            [hasch.core :as hasch]
            [is.simm.desktop.credit :as credit]
            [replikativ.logging :as log])
  (:import [java.time Instant ZoneOffset]
           [java.time.temporal ChronoUnit]
           [java.util Date]
           [java.util.concurrent Executors ScheduledExecutorService ThreadFactory TimeUnit]))

(def measures
  "What is counted, and in what: `:cpu` microseconds, `:memory` and `:disk` of programs and `:code`, the
   memory of what agents evaluate here, bytes times seconds, `:sent` and `:received` bytes. `:code` is an estimate."
  [:cpu :memory :disk :code :sent :received])

(def ^:private lasting "What is held, and so counts while nothing happens. It is written with the hour." [:disk :code])

(defn- attribute [measure] (keyword "simmis.usage" (name measure)))

(def schema
  (into [{:db/ident :simmis.usage/id :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
         {:db/ident :simmis.usage/month :db/valueType :db.type/string :db/cardinality :db.cardinality/one :db/index true}]
        (map (fn [[ident type]] {:db/ident ident :db/valueType type :db/cardinality :db.cardinality/one}))
        (into [[:simmis.usage/room :db.type/uuid] [:simmis.usage/person :db.type/uuid] [:simmis.usage/hour :db.type/instant]]
              (map #(vector (attribute %) :db.type/long)) measures)))

(defn install! [conn]
  (when-not (d/entity @conn [:db/ident :simmis.usage/id]) (d/transact conn schema)))

;; Reading

(defn- by-person
  "{person {room {measure total}}} of a month."
  [db month]
  (reduce (fn [m [_ person room & totals]]
            (update-in m [person room] (partial merge-with +) (zipmap measures totals)))
          {}
          (d/q (into '[:find ?e ?person ?room ?cpu ?memory ?disk ?code ?sent ?received :in $ ?month
                       :where [?e :simmis.usage/month ?month] [?e :simmis.usage/person ?person] [?e :simmis.usage/room ?room]]
                     (map (fn [m] ['?e (attribute m) (symbol (str "?" (name m)))])) measures)
               db month)))

(defn statement
  "What the rooms of a person used this month, most of the processor first. Only for that person."
  [db person]
  (->> (get (by-person db (credit/this-month)) person)
       (mapv (fn [[room used]] (assoc used :room room)))
       (sort-by (juxt (comp - :cpu) (comp str :room))) vec))

(defn totals
  "What the rooms of each person used this month together, by person. All that admins see."
  [db]
  (update-vals (by-person db (credit/this-month)) #(apply merge-with + (vals %))))

;; Measuring

(defn- hour ^Date [^Instant now] (Date/from (.truncatedTo now ChronoUnit/HOURS)))

(defn- month [^Date hour] (subs (str (.atOffset (.toInstant hour) ZoneOffset/UTC)) 0 7))

(defn meter
  "Counts from now on. `rooms` answers the open ones as {:account :room :person :code}, where `:code` is
   how many bytes their code holds, and `spent` what `is.simm.desktop.programs/spent` does."
  [{:keys [rooms spent]}]
  {:rooms rooms :spent spent :start (random-uuid)
   ;; :last, when it was measured and what programs had used by then, :owners, whose account each is,
   ;; :totals by [hour room person], and :unwritten, those that changed
   :state (atom {:last {:nanos (System/nanoTime) :used (spent)} :owners {} :totals {} :unwritten #{}})})

(defn- plus [totals k more]
  (update totals k (partial merge-with +) (merge (zipmap measures (repeat 0)) more)))

(defn measure!
  "Add what was used since the last time to the hour of `now`."
  [{:keys [rooms spent state]} ^Instant now nanos]
  (let [open (rooms) used (spent) hour (hour now)]
    (swap! state
           (fn [{:keys [last owners totals] :as s}]
             ;; a computer that slept held nothing for anybody
             (let [seconds (min 300.0 (/ (- nanos (:nanos last)) 1e9))
                   ;; a room that was closed since is still charged for what it had used
                   owners (into owners (map (juxt :account (juxt :room :person))) open)
                   since (fn [account k] (max 0 (- (get-in used [account k] 0) (get-in last [:used account k] 0))))
                   held (fn [bytes] (long (* seconds (or bytes 0))))
                   code (into {} (map (juxt :account :code)) open)
                   added (for [[account owner] owners
                               :let [more {:cpu (since account :cpu-us) :memory (since account :byte-seconds)
                                           :sent (since account :sent) :received (since account :received)
                                           :disk (held (get-in used [account :disk])) :code (held (code account))}]
                               :when (some pos? (vals more))]
                           [(into [hour] owner) more])]
               (assoc s :last {:nanos nanos :used used} :owners owners
                      :totals (reduce (fn [t [k more]] (plus t k more)) totals added)
                      :unwritten (into (:unwritten s)
                                       (keep (fn [[k more]] (when (some pos? (vals (apply dissoc more lasting))) k))) added)))))
    nil))

(defn- row [{:keys [start]} [hour room person :as k] totals]
  (into {:simmis.usage/id (hasch/uuid [start k]) :simmis.usage/room room :simmis.usage/person person
         :simmis.usage/hour hour :simmis.usage/month (month hour)}
        (map (fn [m] [(attribute m) (m totals)])) measures))

(defn write!
  "Write what programs used, and hours that are over. With `all?` everything. What cannot be written now is
   tried again the next time."
  [{:keys [state] :as meter} conn ^Instant now all?]
  (let [{:keys [totals unwritten]} @state
        over? #(.before ^Date (first %) (hour now))
        rows (if all? totals (filter (fn [[k _]] (or (unwritten k) (over? k))) totals))]
    (when (seq rows)
      (d/transact conn (mapv (fn [[k t]] (row meter k t)) rows))
      (swap! state #(-> %
                        (update :unwritten (partial reduce disj) (keys rows))
                        (update :totals (partial reduce dissoc) (filter over? (keys rows))))))
    nil))

(defn start!
  "Count until the function that this returns is called, with the `:rooms` and `:spent` of `meter`."
  [conn options]
  (let [meter (meter options)
        tick! (fn [all?]
                (locking meter
                  (try (let [now (Instant/now)] (measure! meter now (System/nanoTime)) (write! meter conn now all?))
                       (catch Exception e (log/error ::unwritten "What rooms used was not written" {:exception (.getName (class e))})))))
        ^ScheduledExecutorService clock (Executors/newSingleThreadScheduledExecutor
                                         (reify ThreadFactory (newThread [_ r] (doto (Thread. ^Runnable r "simmis-usage") (.setDaemon true)))))]
    (.scheduleWithFixedDelay clock #(tick! false) 60 60 TimeUnit/SECONDS)
    (fn []
      (.shutdown clock)
      (tick! true))))
