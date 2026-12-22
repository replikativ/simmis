(ns is.simm.desktop.allowance
  "Only the supervisor provisions a room. Model Runs are bounded by money, never by a count of model calls.
   Runs draw on demand from the room wallet. Dvergr reserves every call's
   cost bound before egress, charges subscriptions at their list price and
   refunds the unused balance when the Run closes."
  (:require [dvergr.resource :as r]
            [dvergr.room.store :as store]
            [hasch.core :as hasch]))

(def default-microdollars
  "Demo seed for Studio and the reviewer’s personal room only."
  10000000M)

(def ^:dynamic *grants*
  "Nil permits the demo seed. [] leaves the room unfunded. Each configured
   grant, `{:id :initial-or-uuid :microdollars n}`,
   is paid in once by its ID; each further top-up needs a new UUID. A room
   that was ever opened with configured grants never receives the default."
  nil)

(def policy
  "How every desktop Run is governed: by its money alone, with subscription
   calls charged at their list price."
  {:money-governed? true :list-price? true})

(defn- valid? [{:keys [id microdollars] :as grant}]
  (and (= #{:id :microdollars} (set (keys grant)))
       (or (uuid? id) (= :initial id))
       (integer? microdollars) (pos? microdollars) (<= microdollars 1000000000)))

(defn provision!
  "Pay in the configured grants once each, or the default budget when this
   room never had configured grants. Reopening is idempotent."
  [room]
  (let [store (:store room)
        configured (hasch/uuid [::configured (:id room)])]
    (if (seq *grants*)
      (do (when-not (and (every? valid? *grants*) (apply distinct? (map :id *grants*)))
            (throw (ex-info "Invalid room grant" {})))
          ;; Marked first: a crash after it can only withhold the default.
          (store/-mark! store configured)
          (doseq [{:keys [id microdollars]} *grants*]
            (r/pay-in! room {:id (hasch/uuid [::grant (:id room) id])
                             :who "Simmis supervisor" :why (str "Configured room grant " id)
                             :microdollars microdollars})))
      (when (and (nil? *grants*) (not (store/-marked? store configured)))
        (r/pay-in! room {:id (hasch/uuid [::default (:id room)])
                         :who "Simmis supervisor" :why "Initial demo room allowance"
                         :microdollars default-microdollars})))))

(defn balance [room]
  (get (r/balance room) r/microdollars 0M))

(defn draw-policy [room]
  (assoc policy :draw-from [(r/funding-wallet room)]))

(defn funded
  "Project supervisor receipts without rebuilding all historical Run statements
   on every chat refresh. Only Dvergr's live balance governs admission."
  [room]
  (reduce + 0 (keep #(get-in % [:resources r/microdollars]) (r/top-ups room))))
