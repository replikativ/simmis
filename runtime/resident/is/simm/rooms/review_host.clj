(ns is.simm.rooms.review-host
  "Run one approved draft exercise. Only start! can issue an ask-model.
   The caller owns the private journal, the versioned checker and its inputs."
  (:require [dvergr.room.resident :as resident]
            [is.simm.rooms.host :as rooms]))

(defn- call [{:keys [invoke! actor room]} op args]
  (let [reply (invoke! actor op (cond-> args (not= op :read-proposal) (assoc :room room)))]
    (when-let [error (:error reply)]
      (throw (ex-info "Room operation refused" {:op op :reason error})))
    reply))

(defn- draft [env {:keys [memory proposal]}]
  (:proposal (call env :read-proposal {:memory memory :proposal proposal})))

(defn- successor [env {:keys [proposal version tip] :as basis} run]
  (let [p (draft env basis)
        current (peek (:versions p))]
    (when (and (= :draft (:status p)) (= proposal (:id p))
               (= (inc version) (:version p))
               (= tip (:oid (nth (:versions p) (dec version) nil)))
               (= run (:run current)) (= (:tip p) (:oid current)))
      (select-keys p [:version :tip]))))

(defn- observe-run [env {:keys [command basis run]}]
  (let [id (:run (call env :receipt {:command command}))]
    (cond
      (nil? id) {:phase :unknown}
      (and run (not= id run)) {:phase :stale}
      :else
      (let [entry (:run (call env :model-run {:run id}))
            {:keys [proposal digest]} basis
            status (:status entry)]
        (assoc
         (cond
           (not= [id command digest] [(:run entry) (:command entry) (get-in entry [:context :digest])])
           {:phase :stale}
           (#{:running :stopping} status) {:phase :running}
           (not (and (= :completed status) (:published? entry) (:settled? entry)
                     (= :merged (:settlement-status entry))))
           {:phase :incomplete}
           :else
           (if-let [output (and (some #{proposal} (:reviews entry))
                                (successor env basis id))]
             {:phase :checking :output output}
             {:phase :stale}))
         :run id)))))

(defn- check-draft [{:keys [check cases] :as env} {:keys [basis output] :as state}]
  (let [current? #(= (select-keys state [:run :output])
                     (select-keys (observe-run env state) [:run :output]))]
    (if (current?)
      (let [request (merge (select-keys basis [:memory :proposal :path])
                           {:version (:version output) :side "after"})
            data (get-in (call env :read-proposal request) [:document :base64])
            passed (check (.decode (java.util.Base64/getDecoder) ^String data))]
        (cond
          (not (current?)) {:error :stale}
          (and (integer? passed) (<= 0 passed cases)) {:passed passed}
          :else {:error :invalid-score}))
      {:error :stale})))

(defn- guarded [f key failure]
  (fn [x]
    (try (f x)
         (catch Exception e
           {key (if (= :denied (:reason (ex-data e))) :denied failure)}))))

(defn- program [{:keys [cases evaluation] :as env}]
  (let [handlers {:observe-run {:invoke (guarded (partial observe-run env) :phase :unavailable)}
                  :check-draft {:invoke (guarded (partial check-draft env) :error :check-failed)}}]
    (assoc (rooms/resident :review (rooms/source :review) handlers nil)
           :initial {:phase :ready :evaluation evaluation :cases cases} :timeout-ms 120000)))

(defn open!
  "Bind one trusted checker to a private Dvergr journal. The evaluation ID
   must identify the checker, settings and reference data together."
  [{:keys [room actor storage evaluation cases check] :as env}]
  (when-not (and (fn? (:invoke! env)) (:conn storage) (uuid? (:workflow storage)) room actor evaluation
                 (pos-int? cases) (fn? check))
    (throw (ex-info "Missing evaluation basis" {})))
  (let [opts (assoc (program env) :revision [room actor evaluation cases] :storage storage)]
    (assoc env :session (resident/open! opts))))

(defn close! [{:keys [session]}] (resident/close! session))
(defn status [{:keys [session]}] (:state (resident/observe session)))

(defn start!
  "Approve one exact preview. A lost response is recovered with advance!,
   never by issuing another assignment. The prompt stays out of the journal."
  [{:keys [session] :as env} {:keys [memory proposal path agent route text context]}]
  (let [{:keys [digest review-basis]} context
        p (draft env {:memory memory :proposal proposal})
        id (random-uuid)
        basis {:memory memory :proposal proposal :path path :version (:version p)
               :tip (:tip p) :agent agent :route route :digest digest}]
    (when-not (and (string? digest) (string? path) (seq path)
                   (= :draft (:status p)) (= review-basis (select-keys p [:tip :status])))
      (throw (ex-info "Stale draft preview" {:reason :stale})))
    (when-not (= :claimed (resident/step! session {:id id :op :claim :basis basis}))
      (throw (ex-info "Assignment already claimed" {:reason :closed})))
    (call env :ask-model {:command (str id) :agent agent :route route :review proposal
                          :text text :context-digest digest})))

(defn advance!
  "On wake, check the receipt or check the exact revision. No paid dispatch."
  [{:keys [session] :as env}]
  (when (#{:claimed :running :checking} (:phase (status env)))
    (resident/step! session {:id (random-uuid) :op :advance}))
  (status env))

(defn follow!
  "Call on a worker after start or reopen. await-change! waits for a buffered
   instance wake and returns false on timeout or shutdown. A pause only stops
   observation. The caller may resume without commissioning more work."
  [env await-change!]
  (loop []
    (let [state (advance! env)]
      (case (:phase state)
        :running (if (await-change!) (recur) state)
        :checking (recur)
        state))))

(defn measure!
  "For a Run already admitted by Simmis, its room journal owns both the
   claim and the result. Evaluate the recorded request without another hire."
  [env claim]
  (let [opts (update (program env) :initial merge claim {:phase :claimed})
        exercise (assoc env :session (resident/open! opts))]
    (try (select-keys (follow! exercise (constantly false)) [:phase :output :score])
         (finally (close! exercise)))))
