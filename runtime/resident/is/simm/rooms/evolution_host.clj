(ns is.simm.rooms.evolution-host
  "The logical campaign survives its payer. Only the host can supply a
   live Run or select the replay-only interpreter."
  (:require [dvergr.room.store :as room-store]
            [dvergr.agent.run :as run]
            [dvergr.resource :as r]
            [dvergr.room.commit :as commit]
            [dvergr.room.effect :as effect]
            [dvergr.room.ownership :as own]
            [hasch.core :as hasch]
            [dvergr.room.resident :as resident]
            [is.simm.rooms.host :as rooms]
            [dvergr.room.meter :as meter]
            [is.simm.simulation.history :as history]
            [is.simm.simulation.search :as search]))

(def ^:private attrs [:campaign.batch/id :campaign.batch/evidence])

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:type reason}))))

(defn- batch!
  [{:keys [control archive base ticket payer]} id amount retained evaluate]
  (let [conn (room-store/room-connection control)
        resources {search/unit (bigdec amount)}
        operation {:id id :digest (hasch/uuid [id resources]) :resources resources}
        saved (meter/evidence @conn attrs id)]
    (when-not saved
      (check (uuid? payer) ::replay-miss)
      (effect/check!)
      (check (nil? (retained)) ::unconfirmed)
      (check (= :pending (meter/outcome control attrs id)) ::uncertain)
      (check (<= amount (get (r/run-balance control payer) search/unit 0M)) ::insufficient-grant)
      (meter/once! attrs operation
        (fn []
          (let [check-owner! (:check! (run/effect-owner control payer))
                trials (evaluate)
                {:keys [tx ids]} (history/prepare-trials archive base id trials)]
            (effect/check!)
            (commit/execute! conn ticket archive
                             {:command id :op :campaign/trials :actor payer :target ids
                              :prepared (hasch/uuid trials)}
                             (fn [_] (check-owner!) true)
                             (fn [write!]
                               (write! (fn [_] [tx {:ids ids :digest (hasch/uuid (mapv :result trials))}]))))))))

    ;; Keep IDs and a digest in the control ledger. Replay requires the original
    ;; payer's debit and all retained trial bodies, including rejected ones.
    (let [{:keys [answer receipt]} (meter/confirmed control attrs operation)
          rows (retained)]
      (check (and (seq rows) receipt
                  (= answer {:ids (mapv :id rows)
                             :digest (hasch/uuid (mapv #(dissoc % :id) rows))}))
             ::unconfirmed)
      (own/transact! conn ticket [])
      {:rows rows :receipt (assoc receipt :status (if saved :duplicate :committed))})))

(defn- run-program! [context source campaign strategy grant]
  (let [results (atom [])
        generations (if (= strategy :add-auditor) 2 1)
        claimed? (atom false)
        evaluate (fn [[generation proposals]]
                   (check (and (= generation (:generation (effect/current-input)) (count @results))
                               (< generation generations)
                               (vector? proposals) (<= 1 (count proposals) (count (:candidates campaign)))
                               (compare-and-set! claimed? false true))
                          ::outside-campaign)
                   (let [result (search/generation! context generation proposals)]
                     (swap! results conj result)
                     (:parents result)))
        options (rooms/resident :evolution source {:generation (assoc grant :invoke evaluate)} strategy)
        session (resident/open! (assoc options :initial {:generation 0} :timeout-ms 120000))]
    (try
      (dotimes [generation generations]
        (reset! claimed? false)
        (let [id (hasch/uuid [::generation (:scope grant) generation])
              status (resident/step! session {:id id :generation generation :campaign campaign})
              expected (inc generation)]
          (check (and (= expected (count @results))
                      (= (if (= expected generations) :done :advance) status)
                      (= {:generation expected :parents (:parents (peek @results))}
                         (:state (resident/observe session))))
                 ::diverged)))
      @results
      (finally (resident/close! session)))))

(defn with-campaign!
  "Run a bounded evolution program and optionally review its selected trials
   under the same ownership claim. payer is a live Run UUID or :replay."
  [{:keys [control run base rules-revision engine-revision seed scenarios objective] :as context}
   campaign strategy payer body]
  (check (and (or (uuid? payer) (= :replay payer)) (uuid? run)
              (= base (:id campaign)) (keyword? rules-revision) (keyword? engine-revision)
              (#{:add-auditor :review} strategy)) ::invalid-campaign)
  (let [source (rooms/source :evolution)
        execution {:rules rules-revision :engine engine-revision :source (hasch/uuid source)}
        workflow (hasch/uuid [::campaign (:id control) run base])
        basis (hasch/uuid [execution seed scenarios objective campaign strategy])
        conn (room-store/room-connection control)
        _ (meter/install! conn attrs)
        ticket (own/acquire! conn workflow basis nil)
        grant (cond-> {:scope workflow :revision basis}
                (uuid? payer) (assoc :control control :run payer :workflow-ticket ticket))
        host (assoc context :payer payer :ticket ticket :execution execution :grant grant)
        managed (assoc host :batch! (partial batch! host))]
    (try
      (body managed (run-program! managed source campaign strategy grant))
      (finally (own/release! conn ticket)))))

(defn evolve! [context campaign strategy payer]
  (with-campaign! context campaign strategy payer (fn [_ results] results)))
