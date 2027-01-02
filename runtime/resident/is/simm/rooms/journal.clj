(ns is.simm.rooms.journal
  "Append under the workflow owner's lock. A conflicting position fails closed."
  (:require [clojure.edn :as edn]
            [datahike.api :as dh]
            [dvergr.resource :as resource]
            [dvergr.room.store.datahike :as store]
            [dvergr.room.delivery :as delivery]
            [dvergr.room.ownership :as own]
            [hasch.core :as hasch]))

(defn install! [conn]
  (when-not (dh/entity @conn [:db/ident :desk/slot])
    (dh/transact conn
      [{:db/ident :desk/slot :db/valueType :db.type/uuid
        :db/cardinality :db.cardinality/one :db/unique :db.unique/value}
       {:db/ident :desk/workflow :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one}
       {:db/ident :desk/event :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])))

(defn events [{:keys [conn workflow]}]
  (->> (dh/q '[:find ?s :in $ ?workflow :where [?e :desk/workflow ?workflow] [?e :desk/event ?s]]
             @conn workflow)
       (map (comp edn/read-string first))
       (sort-by :position)
       vec))

(defn- slot-id [workflow position]
  (hasch/uuid [:is.simm.intake.process/slot workflow position]))

(defn publications
  "One replaceable wake per owner. Arm before read-basis. Neither a
   successful installation nor a lost acknowledgement can strand a waiter."
  [state delivery]
  (let [signal (atom (promise))
        wake (fn [_ _ _ _] (deliver (first (reset-vals! signal (promise))) true))]
    (add-watch state ::publication wake)
    (add-watch (:closed? delivery) ::publication wake)
    signal))

(defn read-basis
  "Pin the published fold first, then the database. A fold is installed
   only after its slot commits. If the next slot already exists, the
   database has overtaken this fold. Leave reconciliation to its writer."
  [{:keys [state conn workflow]}]
  (let [s @state db @conn]
    (when-not (dh/entity db [:desk/slot (slot-id workflow (inc (:position s)))])
      {:state (delay s) :conn (delay db)})))

(defn- first-event [db workflow]
  (some-> (dh/entity db [:desk/slot (slot-id workflow 1)]) :desk/event edn/read-string))

(defn origins
  "Read only the first slot of each workflow from one database snapshot."
  [conn]
  (let [db @conn]
    (when (dh/entity db [:db/ident :desk/slot])
      (for [[workflow] (dh/q '[:find ?w :where [_ :desk/workflow ?w]] db)
            :let [row (first-event db workflow)]
            :when (= :open (:op row))]
        [workflow (:origin row)]))))

(defn check-payment!
  "On recovery, an interrupted admission must name the payment for its
   own journal slot. Reading the link never repeats a payment."
  [{:keys [conn workflow]} {:keys [position opening-hold]}]
  (let [db @conn
        slot (:db/id (dh/entity db [:desk/slot (slot-id workflow position)]))]
    (when-not (and slot (uuid? opening-hold) (= slot (store/pay-in-entry-at db opening-hold)))
      (throw (ex-info "Run payment and journal slot disagree" {:position position})))))

(defn append! [{:keys [conn workflow ticket check-row! projection-tx opening-payment control]} {:keys [position] :as row}]
  ;; Preserve the original intake slot identities on existing stores.
  (let [encoded (binding [*print-length* nil *print-level* nil] (pr-str row))
        slot (slot-id workflow position)]
    (when-not (= row (edn/read-string encoded)) (throw (ex-info "nonportable" {})))
    (when-not (= workflow (:workflow ticket)) (throw (ex-info "Wrong workflow" {})))
    (if (= :ask-model (:op row))
      ;; One owned event only. Never silently drop a projection or precondition.
      (do
        (when-not (and (uuid? (:opening-hold row))
                       (= (:id opening-payment) (:opening-hold row))
                       (not check-row!) (empty? projection-tx))
          (throw (ex-info "Invalid funded admission" {:position position})))
        (when-not (= :committed
                     (:status (resource/pay-in! control opening-payment
                                               {:conn conn :ticket ticket :slot slot :event encoded
                                                :attributes [:desk/slot :desk/workflow :desk/event]})))
          (throw (ex-info "Reconstruct an existing admission before delivery" {:position position}))))
      (do
        (when opening-payment
          (throw (ex-info "Only Run admission can receive an opening payment" {:position position})))
        (own/transact! conn ticket
                       (cond-> (vec projection-tx)
                         check-row! (conj [:db.fn/call check-row! workflow row])
                         true (conj {:desk/workflow workflow :desk/slot slot :desk/event encoded})))))))

(defn acknowledge-duplicate!
  "The caller matched the original command under the admission monitor.
   Confirm that the local projection still belongs to the active generation."
  [{:keys [delivery conn ticket]}]
  (delivery/ensure-open! delivery)
  (own/transact! conn ticket [])
  :duplicate)

(defn record!
  "Caller holds the admission monitor. A lost acknowledgement requires
   reconstruction from durable slots before any further delivery."
  [{:keys [state delivery] :as desk} project event]
  (delivery/ensure-open! delivery)
  (let [row (assoc event :position (inc (:position @state)))
        after (project @state row)]
    (try
      (append! (cond-> desk (:projection desk) (assoc :projection-tx ((:projection desk) after row))) row)
      (reset! state after)
      row
      (catch Throwable e
        (delivery/fence! delivery)
        (throw e)))))

(defn claim! [conn workflow basis expected build!]
  (install! conn)
  (own/install! conn)
  ;; Validate legacy stores before pinning their first durable basis.
  (when-let [row (first-event @conn workflow)]
    (when-not (= (:origin basis) (:origin row))
      (throw (ex-info "changed-interpreter" {:workflow workflow}))))
  (let [ticket (own/acquire! conn workflow (hasch/uuid basis) expected)]
    (try (build! ticket)
         (catch Throwable e
           (own/release! conn ticket)
           (throw e)))))

(defn release! [{:keys [conn ticket]}]
  (own/release! conn ticket))
