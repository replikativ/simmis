(ns is.simm.desktop.intake
  "In-process synthetic intake. The server authenticates and authorizes
   each call and supplies the actor separately from the browser command."
  (:require [clojure.string :as str]
            [dvergr.room.ownership :as own]
            [hasch.core :as hasch]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.intake.host :as host]
            [is.simm.intake.process :as process]
            [is.simm.rooms.journal :as journal]
            [org.replikativ.spindel.core :as sp]))

(defn- require! [ok kind]
  (when-not ok (throw (ex-info (name kind) {:reason kind}))))

(defn- identifier [s]
  (or (and (string? s) (parse-uuid s)) (throw (ex-info "Missing identifier" {:reason :invalid}))))

(defn- view [desk after]
  (let [{:keys [cases position history]} @(:view desk)
        stopped? (process/stopped? desk)
        after (when (and after (<= after position) (not stopped?)) after)
        latest #(-> history (get %) peek :position)
        order (->> (keys cases) (filter #(> (latest %) (or after 0))) (sort-by latest >))
        row (fn [id]
              (let [{:keys [revision request draft status]} (cases id)]
                {:case (str id) :revision (str revision) :status status
                 :paused? (and (= :pending status) stopped?)
                 :history (mapv #(update % :revision str) (rseq (history id)))
                 :fields (dissoc request :id)
                 :missing (:missing draft) :suggestion (get-in draft [:suggestion :content])}))]
    (cond-> {:position position :cases (mapv row order)}
      after (assoc :after after))))

(defn- check-command! [{:keys [op fields] :as command}]
  ;; Reject malformed submissions before opening a journal for a new caller.
  (require! (and (map? command) (< (count (pr-str command)) 24000)) :invalid)
  (case op
    :list (require! (and (every? #{:op :after} (keys command))
                         (or (not (contains? command :after)) (nat-int? (:after command)))) :invalid)
    :assess (do
              (require! (and (every? #{:op :case :revision :event :fields} (keys command))
                             (map? fields) (every? #{:name :contact :summary} (keys fields))
                             (every? #(and (string? %) (<= (count %) 4000)) (vals fields))) :invalid)
              (identifier (:event command)))
    :decide (require! (every? #{:op :case :revision :decision :command} (keys command)) :invalid)
    (require! false :invalid)))

(defn- apply-command! [desk actor {:keys [op case revision event fields decision] :as command}]
  (let [id (when case (identifier case))
        prior (get-in @(:view desk) [:cases id])]
    (condp = op
      :list (view desk (:after command))
      :decide
      (let [rev (identifier revision)
            receipt (if (contains? command :command)
                      (process/decide! desk actor id rev decision (identifier (:command command)))
                      (process/decide! desk actor id rev decision))]
        (assoc (view desk nil) :receipt (-> receipt
                                        (select-keys [:command :case-id :id :decision :position :actor])
                                        (update :command str) (update :case-id str)
                                        (update :id str) (update :actor str))))
      :assess
      (let [eid (identifier event)
            target (or id eid)
            input (assoc (into {} (remove (comp str/blank? val) fields)) :id eid)]
        (require! (or (and (nil? id) (nil? revision))
                      (= eid (:revision prior))
                      (and prior (= revision (str (:revision prior))))) :stale)
        (require! (not (process/stopped? desk)) :paused)
        (process/submit! desk target input)
        ;; Preserve the fast demo response. Delivery outlives the RPC.
        (process/await-revision! desk target eid 5000)
        (view desk nil))
      (require! false :invalid))))

(defn execute! [desk actor command]
  (check-command! command)
  (apply-command! desk actor command))

(defn workflow-id [actor] (hasch/uuid [::demo actor]))

(defn- error [e]
  (let [{:keys [reason type]} (ex-data e)]
    {:error (or reason (case type
                         (::process/stale ::process/not-reviewable ::own/stale) :stale
                         (::process/conflict ::process/invalid) :invalid
                         :unavailable))}))

(defn- observe! [desk notify!]
  (when notify!
    (sp/observe! (:view desk)
      (fn [projection error?]
        (when-not error?
          ;; A lost invalidation must never fail a committed command.
          (try (notify! (:workflow desk) (:position projection))
               (catch Exception _ nil)))))))

(defn- close-desks! [desks]
  (let [failures (reduce (fn [errors {:keys [unsubscribe] :as desk}]
                           (try
                             (try (when unsubscribe (unsubscribe))
                                  (finally (process/close! desk)))
                             errors
                             (catch Throwable e (conj errors e))))
                         [] (vals desks))]
    (when-let [failure (first failures)]
      (doseq [e (rest failures)] (.addSuppressed ^Throwable failure e))
      (throw failure))))

(defn with-desks
  "Discover admitted work before the first read. Serialize command admission
   and fence retained dispatch handles before closing the services."
  [control run recover? notify! serve]
  (let [conn (get-in control [:store :conn])
        before (when recover? (own/install! conn) @conn)
        desks (atom {})
        start! (fn [workflow]
                 (let [desk (process/open!
                             {:control control :run run :workflow workflow
                              :replace (when before (own/active before workflow))
                              :route :stub :revision :desktop-v1 :handler host/stub
                              :authorized? (fn [who _ _] (= workflow (workflow-id who)))})]
                   (swap! desks assoc workflow desk)
                   (when-let [unsubscribe (observe! desk notify!)]
                     (swap! desks assoc-in [workflow :unsubscribe] unsubscribe))
                   (process/start! desk)
                   desk))
        dispatch! (fn [party command]
                    (try
                      (let [actor (if (uuid? party) party (identifier party))
                            workflow (workflow-id actor)]
                        (check-command! command)
                        (locking desks
                          (require! @desks :unavailable)
                          (if-let [desk (or (@desks workflow)
                                            (when (= :assess (:op command)) (start! workflow)))]
                            (apply-command! desk actor command)
                            (do (require! (= :list (:op command)) :invalid)
                                {:position 0 :cases []}))))
                      (catch Exception e (error e))))]
    (try
      (doseq [[workflow origin] (journal/origins conn)
              :when (and (= (:id control) (:room origin))
                         (= :desktop-v1 (:revision origin)) (= :stub (:route origin)))]
        (start! workflow))
      (serve dispatch!)
      (finally
        (close-desks! (locking desks (first (reset-vals! desks nil))))))))

(defn with-host
  "Hold the profile lock for this entire call. Only an exclusive supervisor
   can enable recovery. serve receives (dispatch! authenticated-uuid command)
   and must remain active for the lifetime of the server. Optional notify!
   receives (workflow-uuid position) and must only enqueue an invalidation."
  ([path recover? serve] (with-host path recover? nil serve))
  ([path recover? notify! serve]
   (ledger/with-profile path
     (fn [control run]
       (with-desks control run recover? notify! serve)))))
