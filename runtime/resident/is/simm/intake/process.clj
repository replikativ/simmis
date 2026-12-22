(ns is.simm.intake.process
  "Single-owner, serial intake delivery. Only the trusted host holds this handle."
  (:require [dvergr.room.delivery :as delivery]
            [dvergr.room.commit :as commit]
            [dvergr.room.ownership :as own]
            [is.simm.rooms.journal :as log]
            [clojure.string :as str]
            [hasch.core :as hasch]
            [is.simm.intake.host :as host]
            [is.simm.simulation.history :as history]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.incremental.interval :as iv]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:type reason}))))

(def journal log/events)

(def initial {:position 0 :cursor 0 :cases {} :seen {} :pending clojure.lang.PersistentQueue/EMPTY})

(defn- fingerprint [case-id request context]
  (hasch/uuid (cond-> [case-id request] context (conj context))))

(defn- advance [state {:keys [position op case-id id request draft actor decision] :as event}]
  (check (= position (inc (:position state))) ::gap)
  ;; Keep only compact revision metadata. A single signal publication gives
  ;; readers the current case and its history at the same journal position.
  (let [state (cond-> (assoc state :position position)
                case-id (update-in [:history case-id] (fnil conj [])
                                   {:position position :revision id :kind op
                                    :status (or decision (:route draft))}))
        path [:cases case-id]]
    (case op
      :open (assoc state :origin (:origin event))
      :submit (-> state
                  (assoc-in [:seen id] (fingerprint case-id request (:context event)))
                  (update :pending conj event)
                  (assoc-in path {:revision id :status :pending :request request}))
      (:result :abandon)
      (do
        (check (= id (:id (peek (:pending state)))) ::out-of-order)
        (cond-> (-> state (update :pending pop) (update :cursor inc))
          (= id (get-in state (conj path :revision)))
          (update-in path merge (if draft
                                  {:status (:route draft) :draft draft}
                                  {:status :abandoned :actor actor}))))
      :decision (cond-> (update-in state path assoc :status decision :actor actor)
                  (:command event) (assoc-in [:receipts (:command event)] event)))))

(defn- authorize! [authorized? {:keys [op actor case-id decision]}]
  (check (and actor (authorized? actor case-id (if (= :abandon op) :abandon decision))) ::denied))

(defn- check-row [request route authorized? db workflow {:keys [op id draft] :as row}]
  (when (#{:decision :abandon} op) (authorize! authorized? row))
  (when (#{:result :abandon} op)
    (let [saved (host/evidence db [::desk workflow] id)]
      (case op
        :abandon (check (nil? saved) ::not-uncertain)
        :result (check (and saved
                            (= (:digest saved) (host/digest route request (dissoc draft :suggestion)))
                            (= (:answer saved) (:suggestion draft)))
                       ::unconfirmed))))
  [])

(defn- record! [{:keys [state signal] :as desk} event]
  (let [row (log/record! (assoc desk :check-row!
                               (partial check-row (:request (peek (:pending @state))) (:route desk) (:authorized? desk)))
                         advance event)]
    (reset! signal (select-keys @state [:position :cursor :cases :history]))
    (.notifyAll state)
    row))

(defn- build!
  "Pin source and effect interpretation across restarts. One owner per workflow.
   authorized? checks the current actor, case and decision at commit."
  [{:keys [control workflow route authorized? ticket] :as options} source origin]
  (let [conn (get-in control [:store :conn])
        state (atom (reduce advance initial (journal {:conn conn :workflow workflow})))
        _ (check (or (zero? (:position @state)) (= origin (:origin @state))) ::changed-interpreter)
        world (sp/world)]
    (try
      (let [signal (sp/signal world (select-keys @state [:position :cursor :cases :history]))
            desk {:conn conn :workflow workflow :ticket ticket :control control :state state :signal signal
                  :view (sp/with-world world (sp/spin (iv/get-new (sp/track signal))))
                  :authorized? authorized? :delivery (delivery/owner state) :world world
                  :source source :route route
                  :endpoint (assoc (select-keys options [:control :run :handler :revision :model :ticket])
                                   :admitted? #(= % (:request (peek (:pending @state))))
                                   :scope [::desk workflow])}]
        (when (zero? (:position @state))
          (locking state (record! desk {:op :open :origin origin})))
        desk)
      (catch Throwable e (sp/release-world! world) (throw e)))))

(defn open!
  "The trusted supervisor may supply :replace with the exact prior generation."
  [{:keys [control run workflow route revision handler authorized? replace model] :as opts}]
  (check (and (uuid? run) (uuid? workflow) (keyword? route)
              (keyword? revision) (fn? handler) (fn? authorized?)) ::invalid-host)
  (let [conn (get-in control [:store :conn])
        source (host/source)
        origin {:room (:id control) :workflow workflow :source (hasch/uuid source)
                :route route :revision revision}]
    (host/install! conn)
    (log/claim! conn workflow {:origin origin :model model} replace
                #(build! (assoc opts :ticket %) source origin))))

(defn submit!
  ([desk case-id request] (submit! desk case-id request nil))
  ([{:keys [state] :as desk} case-id request context]
     (let [id (:id request)]
       (check (and (uuid? case-id) (uuid? id) (map? request)
                   (every? #{:id :name :contact :summary} (keys request))
                   (every? #(and (string? %) (not (str/blank? %))) (vals (dissoc request :id))))
              ::invalid-input)
       (locking state
         (delivery/ensure-open! (:delivery desk))
         (if-let [prior (get-in @state [:seen id])]
           (do (check (= prior (fingerprint case-id request context)) ::conflict) (log/acknowledge-duplicate! desk))
           (do (when context
                 (let [current (get-in @state [:cases case-id :revision])]
                   (check (and (= current (:basis context))
                               (= (some? current) (some? (:target context)))) ::stale)))
               (record! desk (cond-> {:op :submit :case-id case-id :id id :request request}
                               context (assoc :context context)))
               (delivery/wake! (:delivery desk))
               :accepted))))))

(defn decide!
  "Return the original journal receipt on an authorized retry, even if a
   correction has since superseded the revision. The host supplies actor."
  ([desk actor case-id id decision]
   (decide! desk actor case-id id decision (hasch/uuid [::decision actor case-id id decision])))
  ([{:keys [state authorized? delivery conn ticket] :as desk} actor case-id id decision command]
   (locking state
     (delivery/ensure-open! delivery)
     (check (and (uuid? command) (uuid? case-id) (uuid? id) (#{:approved :rejected} decision)) ::invalid)
     (let [event {:op :decision :actor actor :case-id case-id :id id :decision decision :command command}
           {:keys [revision status]} (get-in @state [:cases case-id])]
       (authorize! authorized? event)
       (if-let [receipt (get-in @state [:receipts command])]
         (do
           (check (= event (dissoc receipt :position)) ::conflict)
           (own/transact! conn ticket [[:db.fn/call (fn [_] (authorize! authorized? event) [])]])
           receipt)
         (do
           (check (= id revision) ::stale)
           (check (or (= status :review)
                      (and (= status :clarify) (= decision :rejected))) ::not-reviewable)
           (record! desk event)))))))

(defn pending [{:keys [state control workflow]}]
  (when-let [{:keys [case-id id]} (peek (:pending @state))]
    {:case-id case-id :id id :outcome (host/outcome control [::desk workflow] id)}))

(defn step!
  "Process one event. The SCI task stays parked on the open inbox between calls."
  [{:keys [state delivery] :as desk}]
  (delivery/with-delivery delivery
    (when-let [{:keys [id case-id request]} (peek (:pending @state))]
      (check (not= :uncertain (:outcome (pending desk))) ::uncertain)
      (delivery/exchange! delivery (partial host/open-stream! desk) request 90000
        (fn [draft]
          (check (= id (:id draft)) ::wrong-output)
          (record! desk {:op :result :id id :case-id case-id :draft draft}))))))

(defn start! [desk]
  (delivery/start! (:delivery desk) #(step! desk)))

(defn stopped? [desk]
  (delivery/stopped? (:delivery desk)))

(defn await-revision!
  "Bounded command acknowledgement. Never starts work or cancels delivery."
  [{:keys [state delivery]} case-id id timeout-ms]
  (delivery/await-while! delivery
    (fn []
      (let [{:keys [revision status]} (get-in @state [:cases case-id])]
        (and (= revision id) (= status :pending))))
    timeout-ms))

(defn abandon!
  "Close an uncertain item without retry, refund or approval."
  [{:keys [state authorized?] :as desk} actor case-id id]
  (delivery/with-delivery (:delivery desk)
    (locking state
      (check (and actor (authorized? actor case-id :abandon)) ::denied)
      (check (= {:case-id case-id :id id :outcome :uncertain} (pending desk)) ::not-uncertain)
      (record! desk {:op :abandon :actor actor :case-id case-id :id id})
      (delivery/wake! (:delivery desk)))))

(defn capture!
  ([desk archive links] (capture! desk archive links (random-uuid)))
  ([{:keys [state control workflow conn ticket] :as desk} archive links command]
   (delivery/with-delivery (:delivery desk)
     (locking state
       (let [projection @(:view desk)
             components {:intake {:workflow workflow :origin (:origin @state)
                                  :generation (:generation ticket)
                                  :projection projection :pending (pending desk)}}
             {:keys [cut tx]} (history/prepare-cut control links components
                                                   (hasch/uuid [::cut workflow command]))]
         (commit/execute! conn ticket archive
                          {:command command :op :intake/capture :actor ::supervisor
                           :target {:cut (:id cut) :position (:position projection) :links links}
                           :prepared (:token cut)}
                          (constantly true) (fn [write!] (write! (fn [_] [tx cut])))))))))

(defn close! [{:keys [delivery world] :as desk}]
  (delivery/close! delivery #(do (sp/release-world! world) (log/release! desk))))
