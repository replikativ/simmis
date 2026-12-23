(ns is.simm.examples.invoice.review
  "Company-scoped review state. Datahike rooms retain decisions across restarts."
  (:require [dvergr.artifact :as artifact]
            [datahike.api :as db]))

(defn- attr [id type unique?]
  (cond-> {:db/ident id :db/valueType type :db/cardinality :db.cardinality/one}
    unique? (assoc :db/unique :db.unique/identity)))

(def schema
  [(attr :invoice/company :db.type/string true)
   (attr :invoice/revision :db.type/uuid false)
   (attr :invoice/source :db.type/store-ref false)
   (attr :invoice.proposal/id :db.type/uuid true)
   (attr :invoice.proposal/company :db.type/ref false)
   (attr :invoice.proposal/data :db.type/store-ref false)
   (attr :invoice.proposal/status :db.type/keyword false)])

(defn- initialize-tx [snapshot owner revision source-ref]
  (if (db/q '[:find ?e . :in $ ?owner :where [?e :invoice/company ?owner]] snapshot owner)
    []
    [{:invoice/company owner :invoice/revision revision :invoice/source source-ref}]))

(defn open [room source]
  (let [revision (random-uuid)]
    (if-let [conn (get-in room [:store :conn])]
      (let [owner (pr-str (:id room))
            artifacts (artifact/datahike-store conn)
            ref [:invoice/company owner]]
        (when-not (db/q '[:find ?e . :where [?e :db/ident :invoice/company]] @conn)
          (db/transact conn schema))
        (when-not (db/q '[:find ?e . :in $ ?owner :where [?e :invoice/company ?owner]] @conn owner)
          (artifact/publish-value! artifacts source
                                   #(db/transact conn [[:db.fn/call initialize-tx owner revision %]])))
        {:room room :conn conn :company-ref ref :artifacts artifacts})
      {:room room :state (atom {:revision revision :source source :proposals {}})})))

(defn active [{:keys [conn company-ref state artifacts]}]
  (if conn
    (let [policy (db/pull @conn '[:invoice/revision :invoice/source] company-ref)]
      {:revision (:invoice/revision policy) :source (artifact/get-value artifacts (:invoice/source policy))})
    (select-keys @state [:revision :source])))

(defn- record-tx [snapshot company-ref id payload]
  (if-let [row (db/q '[:find (pull ?p [:invoice.proposal/data {:invoice.proposal/company [:db/id]}]) .
                       :in $ ?id :where [?p :invoice.proposal/id ?id]] snapshot id)]
    (if (and (= (:invoice.proposal/data row) payload)
             (= (:db/id (db/pull snapshot '[:db/id] company-ref)) (get-in row [:invoice.proposal/company :db/id])))
      []
      (throw (ex-info "Proposal identity is already in use" {:id id})))
    [{:invoice.proposal/id id :invoice.proposal/company company-ref
      :invoice.proposal/data payload :invoice.proposal/status :pending}]))

(defn record! [{:keys [conn company-ref state artifacts]} proposal]
  (if conn
    (artifact/publish-value! artifacts proposal
                             #(db/transact conn [[:db.fn/call record-tx company-ref (:id proposal) %]]))
    (swap! state update-in [:proposals (:id proposal)]
           (fn [existing]
             (cond
               (nil? existing) (assoc proposal :status :pending)
               (= proposal (dissoc existing :status)) existing
               :else (throw (ex-info "Proposal identity is already in use" {:id (:id proposal)}))))))
  proposal)

(defn proposal [{:keys [conn company-ref state artifacts]} id]
  (if conn
    (let [snapshot @conn
          eid (db/q '[:find ?e . :in $ ?id :where [?e :invoice.proposal/id ?id]] snapshot id)
          row (when eid
                (db/pull snapshot '[:invoice.proposal/data :invoice.proposal/status
                                    {:invoice.proposal/company [:db/id]}] eid))]
      (when (= (:db/id (db/pull snapshot '[:db/id] company-ref)) (get-in row [:invoice.proposal/company :db/id]))
        (assoc (artifact/get-value artifacts (:invoice.proposal/data row)) :status (:invoice.proposal/status row))))
    (get-in @state [:proposals id])))

(defn pending-ids [{:keys [conn company-ref state]}]
  (if conn
    (db/q '[:find [?id ...] :in $ ?owner
            :where [?p :invoice.proposal/company ?owner] [?p :invoice.proposal/status :pending]
                   [?p :invoice.proposal/id ?id]] @conn company-ref)
    (into [] (keep (fn [[id p]] (when (= :pending (:status p)) id))) (:proposals @state))))

(defn- validate! [p decision]
  (when-not p (throw (ex-info "Unknown proposal in this company" {})))
  (when-not (#{:adopt :discard} decision) (throw (ex-info "Unknown review decision" {})))
  (when-not (= decision (:status p))
    (when-not (= :pending (:status p)) (throw (ex-info "Proposal already decided" {})))
    (when (and (= :adopt decision) (not (:passed? p)))
      (throw (ex-info "Adoption requires passing checks" {:id (:id p)})))))

(defn- change? [p revision decision]
  (validate! p decision)
  (when (and (= :pending (:status p)) (= :adopt decision) (not= revision (:base p)))
    (throw (ex-info "The active policy differs from the reviewed base" {:id (:id p)})))
  (= :pending (:status p)))

(defn- decision-tx [snapshot company-ref p decision source-ref]
  (let [ref [:invoice.proposal/id (:id p)]
        status (:invoice.proposal/status (db/pull snapshot '[:invoice.proposal/status] ref))
        revision (:invoice/revision (db/pull snapshot '[:invoice/revision] company-ref))]
    (if (change? (assoc p :status status) revision decision)
      (cond-> [[:db/add ref :invoice.proposal/status decision]]
        (= :adopt decision) (conj [:db/add company-ref :invoice/revision (:id p)]
                                  [:db/add company-ref :invoice/source source-ref]))
      [])))

(defn publish-decision!
  "Keep the artifact rooted through the caller's transaction. A new
   command cannot appropriate an older decision, even with equal status."
  [{:keys [company-ref artifacts] :as company} id decision write!]
  (let [p (proposal company id)
        publish (fn [source-ref]
                  (write!
                   (fn [db]
                     (let [tx (decision-tx db company-ref (select-keys p [:id :base :passed?])
                                           decision source-ref)]
                       (when-not (seq tx) (throw (ex-info "Proposal already decided" {:id id})))
                       [tx decision]))))]
    (validate! p decision)
    (if (= :adopt decision)
      (artifact/publish-value! artifacts (get-in p [:diff :after]) publish)
      (publish nil))))

(defn decide! [{:keys [conn company-ref state artifacts] :as company} id decision]
  (if conn
    (let [p (proposal company id)
          transact #(db/transact conn [[:db.fn/call decision-tx company-ref
                                        (select-keys p [:id :base :passed?]) decision %]])]
      (validate! p decision)
      (when (= :pending (:status p))
        (if (= :adopt decision)
          (artifact/publish-value! artifacts (get-in p [:diff :after]) transact)
          (transact nil))))
    (swap! state
           (fn [s]
             (let [p (get-in s [:proposals id])]
               (if (change? p (:revision s) decision)
                 (cond-> (assoc-in s [:proposals id :status] decision)
                   (= :adopt decision) (assoc :revision id :source (get-in p [:diff :after])))
                 s)))))
  decision)
