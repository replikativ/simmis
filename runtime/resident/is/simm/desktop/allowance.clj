(ns is.simm.desktop.allowance
  "Only the supervisor provisions a room. Its wallet holds microdollars and
   nothing else: Runs are bounded by money, never by a count of model calls.
   Each Run receives a split of the room wallet. Dvergr reserves every call's
   cost bound before egress, charges subscriptions at their list price and
   refunds the unused balance when the Run closes."
  (:require [dvergr.resource :as r]
            [dvergr.room.store :as store]
            [hasch.core :as hasch]))

(def default-microdollars
  "A room the supervisor never configured grants for starts with USD 10."
  10000000M)

(def ^:dynamic *grants*
  "Configured grants, `[{:id :initial-or-uuid :microdollars n}]`. Each grant
   is minted once by its ID; each further top-up needs a new UUID. A room
   that was ever opened with configured grants never receives the default."
  nil)

(def run-cap
  "The most one Run takes from the room. Until Runs draw on demand from a
   funding chain, this keeps one Run from holding the whole room budget."
  1000000M)

(def policy
  "How every desktop Run is governed: by its money alone, with subscription
   calls charged at their list price."
  {:money-governed? true :list-price? true})

(defn- valid? [{:keys [id microdollars] :as grant}]
  (and (= #{:id :microdollars} (set (keys grant)))
       (or (uuid? id) (= :initial id))
       (integer? microdollars) (pos? microdollars) (<= microdollars 1000000000)))

(defn provision!
  "Mint the configured grants once each, or the default budget when this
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
            (r/mint! room {:id (hasch/uuid [::grant (:id room) id])
                           :resources {r/microdollars (bigdec microdollars)}})))
      (when-not (store/-marked? store configured)
        (r/mint! room {:id (hasch/uuid [::default (:id room)])
                       :resources {r/microdollars default-microdollars}})))))

(defn balance [room]
  (get (r/balance room) r/microdollars 0M))

(defn split
  "What one Run takes from the room wallet, or nil when the room is empty."
  [room]
  (let [amount (min run-cap (balance room))]
    (when (pos? amount)
      {r/microdollars amount})))
