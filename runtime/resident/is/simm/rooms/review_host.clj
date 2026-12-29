(ns is.simm.rooms.review-host
  "Run one approved draft exercise. Only start! can issue an ask-model.
   The caller owns the private journal, the versioned checker and its inputs."
  (:require [clojure.string :as str]
            [dvergr.agent.sci-program :as sci-program]
            [dvergr.room.resident :as resident]
            [hasch.core :as hasch]
            [is.simm.desktop.contract :as contract]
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

(defn- current? [env state]
  (= (select-keys state [:run :output])
     (select-keys (observe-run env state) [:run :output])))

(defn- sample [{:keys [experiment] :as env} {:keys [basis output job] :as state}]
  (if-not (current? env state)
    {:phase :stale}
    (let [pin (assoc output :proposal (:proposal basis))
          args (merge pin (select-keys basis [:memory :path])
                      {:generation (:generation experiment)}
                      (if job
                        {:batch "status" :batch_id (:batch_id job)}
                        (assoc (select-keys experiment [:seconds :seed :workers :repetitions])
                               :batch "start" :verify true)))
          reply (try (call env :simulation-job args)
                     (catch clojure.lang.ExceptionInfo e
                       (if (= :busy (:reason (ex-data e))) :busy (throw e))))
          r (:job reply)]
      (cond
        (= :busy reply) {:phase :batch-busy}
        (not (and (:batch_id r) (= pin (:playtest r)) (= (:path basis) (:path r))
                  (or (nil? job) (= (:batch_id job) (:batch_id r)))
                  (current? env state))) {:phase :stale}
        (and (= :completed (:status r)) (:settled? r) (:repeatable? r)
             (= (:repetitions experiment) (:done r)) (seq (:means r)))
        {:phase :checking :job (select-keys r [:batch_id :attempt :done :repeatable? :means :study-id
                                              :result-id :sample-sd :mean-se])}
        :else
        {:phase (if (or (:mismatch r) (:cleanup-required? r)
                        (#{:failed :interrupted :cancelled} (:status r)) (:settled? r))
                  :batch-stopped :sampling)
         :job (select-keys r [:batch_id :attempt :status :done :mismatch])}))))

(defn- check-draft [{:keys [check cases] :as env} {:keys [basis output] :as state}]
  (if (current? env state)
    (let [request (merge (select-keys basis [:memory :proposal :path])
                         {:version (:version output) :side "after"})
          data (get-in (call env :read-proposal request) [:document :base64])
          passed (check (.decode (java.util.Base64/getDecoder) ^String data))]
      (cond
        (not (current? env state)) {:error :stale}
        (and (integer? passed) (<= 0 passed cases)) {:passed passed}
        :else {:error :invalid-score}))
    {:error :stale}))

(defn- guarded [f key failure]
  (fn [x]
    (try (f x)
         (catch Exception e
           {key (or (#{:denied :stale} (:reason (ex-data e))) failure)}))))

(defn- program [{:keys [cases evaluation experiment] :as env}]
  (let [handlers (cond-> {:observe-run {:invoke (guarded (partial observe-run env) :phase :unavailable)}
                          :check-draft {:invoke (guarded (partial check-draft env) :error :check-failed)}}
                   experiment (assoc :sample {:invoke (guarded (partial sample env) :phase :unavailable)}))]
    (assoc (rooms/resident :review (rooms/source :review) handlers nil)
           :initial (cond-> {:phase :ready :evaluation evaluation :cases cases}
                      experiment (assoc :experiment experiment))
           :timeout-ms 120000)))

(def ^:private experiment-schema
  (let [ks [:generation :seconds :seed :workers :repetitions]]
    (contract/object (assoc (select-keys (get-in contract/catalog [:simulation-job 2]) ks)
                            :max-microdollars (:max-microdollars contract/model-fields))
                     (conj ks :max-microdollars))))

(defn open!
  "Bind one trusted checker to a private Dvergr journal. The evaluation ID
   must identify the checker, settings and reference data together."
  [{:keys [room actor storage evaluation cases check experiment] :as env}]
  (when-not (and (fn? (:invoke! env)) (:conn storage) (uuid? (:workflow storage)) room actor evaluation
                 (or (nil? experiment) (contract/valid? experiment-schema experiment))
                 (pos-int? cases) (fn? check))
    (throw (ex-info "Missing evaluation basis" {})))
  (let [opts (assoc (program env) :revision [room actor evaluation cases experiment] :storage storage)]
    (assoc env :session (resident/open! opts))))

(defn close! [{:keys [session]}] (resident/close! session))
(defn status [{:keys [session]}] (:state (resident/observe session)))

(defn- request [{:keys [experiment]} {:keys [agent route proposal text]} workflow]
  (cond-> (merge {:agent agent :route route :review proposal :text text}
                 (select-keys experiment [:max-microdollars]))
    workflow (assoc :workflow workflow)))

(defn- measurement [env assignment]
  (assoc (select-keys env [:evaluation :cases :experiment]) :output (:path assignment)))

(defn preview-workflow
  "Read a proposed program for inspection. No execution or authorization.
   The owner supplies the assignment, checker, limits and output path."
  [{:keys [experiment] :as env} assignment path timeout-ms]
  (let [pin (select-keys assignment [:memory :proposal])
        {:keys [version tip status]} (draft env pin)
        doc (:document (call env :read-proposal (assoc pin :version version :path path :side "after")))
        bytes (some->> (:base64 doc) (.decode (java.util.Base64/getDecoder)))]
    (when-not (and experiment (= :draft status) bytes
                   (<= 1 (alength ^bytes bytes) sci-program/max-source-bytes))
      (throw (ex-info "Expected a draft workflow" {:reason :invalid})))
    (let [workflow {:path path :source-id (str (hasch/uuid bytes)) :timeout-ms timeout-ms}
          context (:context (call env :model-context (request env assignment workflow)))]
      (when-not (and (= workflow (:workflow context)) (= tip (get-in context [:review-basis :tip])))
        (throw (ex-info "Workflow changed during preview" {:reason :stale})))
      (assoc assignment :source (String. ^bytes bytes "UTF-8") :context context
             :measurement (measurement env assignment)))))

(defn start!
  "Approve one exact preview. A lost response is recovered with advance!,
   never by issuing another assignment. The prompt stays out of the journal."
  [{:keys [session experiment] :as env} {:keys [memory proposal path agent route context source] :as assignment}]
  (let [{:keys [digest review-basis workflow]} context
        p (draft env {:memory memory :proposal proposal})
        request (request env assignment workflow)
        id (random-uuid)
        basis (cond-> {:memory memory :proposal proposal :path path :version (:version p)
                       :tip (:tip p) :agent agent :route route :digest digest}
                workflow (assoc :workflow workflow))]
    (when-not (and (string? digest) (string? path) (seq path)
                   (or (nil? workflow)
                       (and experiment (string? source)
                            (= (:source-id workflow) (str (hasch/uuid (.getBytes ^String source "UTF-8"))))
                            (= (:measurement assignment) (measurement env assignment))))
                   (= :draft (:status p)) (= review-basis (select-keys p [:tip :status]))
                   (or (nil? experiment)
                       (and (str/ends-with? path ".model.clj")
                            (= digest (get-in (call env :model-context request) [:context :digest])))))
      (throw (ex-info "Stale draft preview" {:reason :stale})))
    (when-not (= :claimed (resident/step! session {:id id :op :claim :basis basis}))
      (throw (ex-info "Assignment already claimed" {:reason :closed})))
    (call env :ask-model (assoc request :command (str id) :context-digest digest))))

(defn advance!
  "Advance the approved work by one step. Once a batch ID is recorded
   later steps only inspect it. No paid dispatch."
  [{:keys [session] :as env}]
  (when (#{:claimed :running :batch-ready :batch-busy :sampling :batch-stopped :checking} (:phase (status env)))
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
        (:running :sampling) (if (await-change!) (recur) state)
        (:batch-ready :checking) (recur)
        state))))

(defn measure!
  "For a Run already admitted by Simmis, its room journal owns both the
   claim and the result. Evaluate the recorded request without another hire."
  [env claim]
  (let [opts (update (program env) :initial merge claim {:phase :claimed}
                     (select-keys (:resume env) [:phase :output :job]))
        exercise (assoc env :session (resident/open! opts))]
    (try (select-keys (follow! exercise (constantly false)) [:phase :output :job :score])
         (finally (close! exercise)))))
