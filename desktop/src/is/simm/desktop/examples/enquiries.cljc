(ns is.simm.desktop.examples.enquiries
  "Pure projection and command state. Drafts retain the revision they were
   based on. A lost response retains the entire original command for retry.")

(def example {:name "Alex Example" :contact ""
              :summary "I would like to arrange a consultation about a Canadian work permit."})

(defn selected [{:keys [cases editing]}]
  (some #(when (= (:case %) (:case editing)) %) cases))

(defn edit [state row]
  (assoc state :editing (select-keys row [:case :revision :fields])
         :draft (or (:fields row) {}) :error nil))

(defn dirty? [{:keys [draft editing]}]
  (not= draft (or (:fields editing) {})))

(defn stale? [state]
  (not= (:revision (selected state)) (get-in state [:editing :revision])))

(defn basis [state]
  (select-keys (:editing state) [:case :revision]))

(defn- restore-pending [state {:keys [case event revision fields]}]
  (let [id (or case event)
        row (some #(when (= id (:case %)) %) (:cases state))]
    (assoc state
           :editing (if (or case row)
                      {:case id :revision (or revision event) :fields (:fields row)}
                      {})
           :draft (or fields (:fields row) {}) :error :unknown)))

(defn- reconcile [state after cases]
  (let [changed (into #{} (map :case) cases)]
    (if (some? after)
      (into cases (remove #(changed (:case %))) (:cases state))
      cases)))

(defn gap? [state {:keys [after]}]
  (and (some? after) (> after (get state :position -1))))

(defn project
  "Changed rows arrive in most-recent-first order. Commands can return a
   newer full projection while a subscription response is in flight."
  [{:keys [editing] :as state} {:keys [position cases after]}]
  (if (and (vector? cases) (integer? position) (>= position (get state :position -1))
           (not (gap? state {:after after})))
    (let [cases (reconcile state after cases)
          ;; A stopped room cannot resume in this session. Its final
          ;; notification may overtake a delayed acknowledgement.
          cases (if (and (= position (:position state)) (some :paused? (:cases state)))
                  (:cases state)
                  cases)
          next (assoc state :position position :cases cases)]
      (cond
        (and (nil? editing) (:pending state)) (restore-pending next (:pending state))
        (nil? editing) (if (seq cases)
                         (edit next (first cases))
                         (assoc (edit next nil) :draft example))
        (or (dirty? state) (:pending state) (nil? (:case editing))) next
        :else (assoc next :editing (select-keys (selected next) [:case :revision :fields])
                     :draft (:fields (selected next)))))
    state))

(defn command [{:keys [draft pending] :as state} action displayed id]
  (cond
    pending (when (= :retry action) pending)
    (or (stale? state) (not= displayed (basis state))) nil
    :else
    (let [basis (basis state)]
      (case action
        :assess (when (dirty? state)
                  (assoc basis :op :assess :event id :fields draft))
        (:approved :rejected)
        (when (and (not (dirty? state)) (= :review (:status (selected state))))
          (assoc basis :op :decide :command id :decision action))
        nil))))

(defn complete [state sent result]
  (if (not= sent (:pending state))
    state
    (let [done (dissoc state :pending :sending?)]
      (cond
        (#{:invalid :stale :paused :denied :conflict} (:error result)) (assoc done :error (:error result))
        (and (vector? (:cases result)) (integer? (:position result)))
        (let [next (project done result)
              id (or (:case sent) (:event sent))]
          (edit next (some #(when (= id (:case %)) %) (:cases next))))
        :else (assoc state :sending? false :error :unknown)))))
