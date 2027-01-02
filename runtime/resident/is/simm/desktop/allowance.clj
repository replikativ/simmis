(ns is.simm.desktop.allowance
  "Money for the Runs of one room. A room keeps none of its own. When a Run
   starts, its owner's credit is held and paid into the room's ledger, where
   Dvergr reserves the largest possible cost of each call before it is sent.
   When the Run has ended, whatever is left goes back.

   Two databases take part, so each step has an id derived from its hold and can
   be repeated after a crash: hold, pay in with admission, pay back, settle. Refills pay in alone."
  (:require [dvergr.model.registry :as registry]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource :as r]
            [dvergr.room.store :as store]
            [dvergr.room.delivery :as delivery]
            [is.simm.rooms.journal :as journal]
            [hasch.core :as hasch]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.credit :as credit]
            [kontor.resource :as kontor]
            [is.simm.desktop.incident :as incident]))

(def policy
  "How every desktop Run is governed: by its money alone, with subscription
   calls charged at their list price."
  {:money-governed? true :list-price? true})

(def reserve
  "What a room holds while an agent works, topped up between its calls. It has
   to cover the largest possible cost of one call. More would only keep the same
   person's other rooms waiting."
  5000000)

(defn reserve-for
  "A subscription can reserve the full output window at API list price.
   Size its temporary hold for that and a context of input bytes. Actual
   requests still have to pass Dvergr's byte and image bound."
  [model]
  (let [{:keys [list-price-of context max-output provider]} (when model (registry/get-model model))]
    (or (when (and list-price-of context max-output)
          (when-let [price (registry/get-model list-price-of)]
            (when-let [bound (dispatch/dispatch-bound price {} context max-output {:provider provider})]
              (max reserve (long bound)))))
        reserve)))

(defn balance [room]
  (get (r/balance room) r/microdollars 0M))

(defn draw-policy [room]
  (assoc policy :draw-from [(r/funding-wallet room)]))

(defn funds
  "What agents of this room can spend now: what its owner has left, within the
   room's own monthly limit. `:unfunded` says why nothing is left."
  [{:keys [organization room-id] :as host}]
  (let [db @organization
        {:keys [available]} (credit/statement db (access/id (access/owner host)))
        {:keys [left] :as budget} (credit/room-budget db (access/id room-id))]
    (cond-> {:available (min available (or left available)) :budget (dissoc budget :left)
             ;; Which of the two ends first.
             :limited? (boolean (and left (< left available)))}
      (not (pos? available)) (assoc :unfunded :no-credit)
      (and (pos? available) left (zero? left)) (assoc :unfunded :room-spent))))

(defn- hold! [{:keys [organization room-id]} person amount]
  (let [id (random-uuid)
        held (credit/hold! organization {:id id :person person :room (access/id room-id) :most amount})]
    {:id id :who (str "Person " person) :why "Held for a Run" :microdollars held}))

(defn admit!
  "The owner holds credit first. The room admits the Run and receives
   that credit together. On an uncertain outcome only recovery may settle."
  [{:keys [control delivery] :as host} fold {:keys [intent model-spec] :as row}]
  (delivery/ensure-open! delivery)
  (let [limit (:max-microdollars intent)
        amount (or limit (+ (reserve-for (:model model-spec)) (get intent :helper-reserve 0)))]
    (when (and limit (not (zero? (balance control))))
      (throw (ex-info "Room still holds credit" {:reason :busy})))
    (try
      (let [payment (hold! host (access/id (access/owner host)) amount)]
        (journal/record! (assoc host :opening-payment payment) fold (assoc row :opening-hold (:id payment))))
      (catch Throwable e
        ;; A definite credit refusal moved nothing. A lost hold or room
        ;; acknowledgment can leave money in either database.
        (when-not (#{:no-credit :room-spent} (:reason (ex-data e)))
          (delivery/fence! delivery))
        (throw e)))))

(defn refill!
  "Hold more for a Run that has used up most of it. Whoever started paying
   continues to. Without credit or above the room's limit the Run goes on with what is left."
  [{:keys [organization control room-id] :as host} model]
  (let [target (reserve-for model)
        left (long (balance control))
        person (:person (first (credit/open-holds @organization (access/id room-id))))]
    (when (and person (< left (if (> target reserve) target (quot reserve 2))))
      (try (r/pay-in! control (hold! host person (- target left)))
           (catch clojure.lang.ExceptionInfo e
             (when-not (#{:no-credit :room-spent} (:reason (ex-data e))) (throw e)))))))

(defn- pay-back!
  "Take the unspent part of a hold out of the room and return how much it was."
  [{:keys [store] :as control} {:keys [id amount]}]
  (let [back (hasch/uuid [::back id])
        amount-of #(long (get-in % [:resources r/microdollars] 0))]
    (if-let [done (store/-resource-receipt store back)]
      (amount-of done)
      (if-not (store/-resource-receipt store id)
        amount ; Never arrived here.
        (let [left (min amount (long (balance control)))]
          (when (pos? left)
            (store/-transfer-resources! store {:id back :kind :consume :resources {r/microdollars (bigdec left)}
                                               :source (kontor/account-ref (r/funding-wallet control))
                                               :destination kontor/sink-account}))
          left)))))

(defn settle!
  "Give back what no Run spent. Call it only when none is active and their
   wallets are closed."
  [{:keys [organization control room-id]}]
  (doseq [{:keys [id amount] :as hold} (rseq (credit/open-holds @organization (access/id room-id)))]
    (credit/settle! organization id (- amount (pay-back! control hold)))))

(defn try-settle!
  "Settle after a Run. A failure costs nobody anything: the hold stays open and
   the next Run or restart settles it."
  [host]
  (try (settle! host)
       (catch Exception e
         (incident/report! :settle (some-> host :models :active deref :run) e))))
