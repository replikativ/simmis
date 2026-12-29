(ns is.simm.desktop.batches
  "Repeated trials of an immutable playtest. Dvergr owns each attempt.
   Only the completed prefix of independent seeds survives an interruption.
   No agent, live clock, copy or proposal is resumed or changed here."
  (:require [clojure.java.io :as io]
            [dvergr.jobs :as jobs]
            [dvergr.runtime.host :as host]
            [hasch.core :as hasch]
            [is.simm.desktop.worlds :as worlds]
            [is.simm.simulation.result :as result]
            [is.simm.simulation.store :as store]
            [org.replikativ.spindel.core :as sp]))

(defn- library-version [artifact]
  (when-let [url (io/resource (str "META-INF/maven/org.replikativ/" artifact "/pom.properties"))]
    (with-open [stream (io/input-stream url)]
      (.getProperty (doto (java.util.Properties.) (.load stream)) "version"))))

(def engine
  ;; Bump when the interpretation of a repetition, input or metric changes.
  {:version 4 :hz worlds/hz :clojure (clojure-version) :java (System/getProperty "java.version")
   :sci (library-version "sci") :foerster (library-version "foerster") :boring (library-version "boring")})

(defn service [folder]
  {:conn (delay (store/open-batches! {:id (if folder (hasch/uuid [::batches (str folder)]) (random-uuid))
                                      :path (when folder (str folder "/batches"))}))
   :active (atom {}) :resumes (atom 0) :closed? (atom false)})

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- stopped? [control run]
  (let [{:keys [owner-state execution-lease] :as status} (jobs/observe-settlement control run)]
    ;; No Run at all if the process ended between reserving and admitting.
    (or (nil? status) (and (= :missing owner-state) (= :absent execution-lease)))))

(defn close! [{:keys [conn active closed?]}]
  ;; No lock across a join. A worker may be publishing its last checkpoint.
  (let [runs (locking active (reset! closed? true) (keys @active))]
    (try (doseq [run runs :when (not (stopped? (get-in @active [run :control]) run))] (jobs/cancel! run))
         (finally (locking active (when (realized? conn) (store/close! @conn)))))))

(defn- add-sample [{:keys [done means m2] :as progress} metrics]
  (check (or (zero? done) (= (set (keys means)) (set (keys metrics)))) :invalid)
  ;; Welford's recurrence, in seed order. m2 is the sum of squared
  ;; deviations from the running mean, saved in the same checkpoint.
  (let [n (inc done)]
    (reduce-kv
     (fn [p k x]
       (let [old (get means k 0.0)
             mean (+ old (/ (- x old) n))
             sum (+ (get m2 k 0.0) (* (- x old) (- x mean)))]
         (check (and (Double/isFinite mean) (Double/isFinite sum)) :invalid)
         (-> p (assoc-in [:means k] mean) (assoc-in [:m2 k] sum))))
     (assoc progress :done n) metrics)))

(defn- sampling-error [m2 n]
  (let [sd (update-vals m2 #(Math/sqrt (/ % (dec n))))]
    {:sample-sd sd :mean-se (update-vals sd #(/ % (Math/sqrt n)))}))

(defn- checkpoint! [{:keys [active conn closed?]} {:keys [id run done] :as old} rows]
  ;; A mismatch belongs to the experiment. Restarting a worker must never
  ;; turn the same refused experiment into a successful one.
  (let [ids (mapv #(some-> (:study %) hasch/uuid str) rows)
        expected (if (zero? done) (first ids) (:study-id old))
        mismatch (first (keep-indexed
                         (fn [i row]
                           (or (:mismatch row)
                               (when (not= expected (ids i))
                                 {:seed (+ (get-in old [:recipe :seed]) done i) :phase :study :tick 0})))
                         rows))
        progress (if mismatch
                   (assoc old :mismatch mismatch)
                   (cond-> (reduce add-sample old (map :metrics rows))
                     expected (assoc :study-id expected)))]
    (locking active
      (check (not @closed?) :closed)
      (let [prior (store/batch @conn id)]
        (check (and (= run (:run prior)) (= done (:done prior))) :stale))
      (store/checkpoint! @conn progress))))

(defn- samples [text {:keys [seed seconds inputs verify]} lo hi]
  (mapv (fn [i]
          (if verify
            (worlds/verified-sample text (+ seed i) seconds inputs)
            {:metrics (worlds/sample text (+ seed i) seconds inputs)}))
        (range lo hi)))

(defn- work [service {:keys [text authorize!]} {:keys [recipe workers] :as initial}]
  ;; Both tasks are children of the Job. Always fold in seed order. Changing
  ;; the number of workers or resuming does not regroup floating point sums.
  (sp/task
    (loop [progress initial]
      (let [lo (:done progress) hi (min (+ lo 8) (:repetitions recipe))]
        (if (= lo hi)
          (:id initial)
          (let [mid (if (and (= workers 2) (> (- hi lo) 1)) (quot (+ lo hi) 2) hi)
                _ (host/blocking (authorize!))
                right (when (< mid hi) (sp/task (host/blocking (samples text recipe mid hi))))
                left (host/blocking (samples text recipe lo mid))
                rows (if right (into left (sp/await right)) left)
                saved (host/blocking
                        (authorize!)
                        (checkpoint! service progress rows))]
            (check (not (:mismatch saved)) :not-repeatable)
            (recur saved)))))))

(defn- launch! [{:keys [active conn] :as service} {:keys [control actor] :as place} prior workers]
  (swap! active (fn [m] (into {} (remove (fn [[run slot]] (stopped? (:control slot) run))) m)))
  (check (<= (+ workers (reduce + 0 (map :workers (vals @active)))) 2) :busy)
  (let [run (random-uuid)
        progress (cond-> (assoc prior :run run :workers workers)
                   (:run prior) (assoc :previous (:run prior)))]
    ;; Reserve an attempt before construction. A crash here leaves an explicit
    ;; interrupted attempt, never an invitation to redispatch an unknown Run.
    (store/checkpoint! @conn progress)
    (swap! active assoc run {:control control :workers workers})
    (jobs/start! control {:kind :workflow :id run :actor (keyword actor)}
                 (fn [_] (work service place progress)))
    progress))

(defn- report [control {:keys [id run scope recipe done means m2 workers previous mismatch study-id]}]
  (let [{:keys [status settled? cleanup-required?]} (jobs/status-in control run)
        complete? (and (not mismatch) (= :completed status) settled? (= done (:repetitions recipe)))]
    (cond-> {:batch_id (str id) :attempt (str run) :done done :workers workers
             :status (or status :interrupted) :settled? (boolean settled?)
             :path (nth (:key scope) 3) :playtest (:playtest scope)
             :parameters (update (dissoc recipe :inputs) :model str) :input-id (str (hasch/uuid (:inputs recipe)))}
      mismatch (assoc :mismatch mismatch :repeatable? false)
      (and complete? (:verify recipe)) (assoc :repeatable? true)
      previous (assoc :previous (str previous))
      cleanup-required? (assoc :cleanup-required? true)
      complete? (assoc :means means)
      (and complete? study-id) (assoc :study-id study-id)
      (and complete? (> done 1)) (merge (sampling-error m2 done))
      complete? result/batch)))

(defn execute!
  "Caller checks the pin, human and grant on every request. Start is
   idempotent for the same experiment. Resume and cancel address one attempt."
  [{:keys [conn active closed?] :as service}
   {:keys [control scope text authorize!] :as place}
   {:keys [action batch_id attempt workers verify] :or {workers 1} :as request}]
  (check (and control scope text authorize! (#{1 2} workers)) :invalid)
  (let [start? (= action "start")
        _ (when verify (check (every? some? (vals engine)) :unavailable))
        recipe (when start?
                 (cond-> (assoc (select-keys request [:seed :seconds :repetitions :inputs])
                                :engine engine :model (hasch/uuid text))
                   verify (assoc :verify true)))
        id (if start? (hasch/uuid [::batch scope recipe]) (some-> batch_id parse-uuid))
        _ (check (and id (if start? (not (or batch_id attempt))
                             (not-any? #(contains? request %) [:seed :seconds :repetitions :inputs :verify]))) :invalid)
        _ (authorize!)
        progress
        (locking active
          (check (not @closed?) :closed)
          (let [prior (store/batch @conn id)]
            (when prior (check (= scope (:scope prior)) :denied))
            (if start?
              (or prior (launch! service place {:id id :scope scope :recipe recipe :done 0} workers))
              (do
                (check prior :missing)
                (when-not (= action "status") (check (= attempt (str (:run prior))) :stale))
                (case action
                  "resume"
                  (let [{:keys [run recipe]} prior]
                    (check (not (:mismatch prior)) :stale)
                    (check (and (= engine (:engine recipe)) (= (:model recipe) (hasch/uuid text))) :stale)
                    (check (and (stopped? control run)
                                (contains? #{nil :failed :cancelled} (:status (jobs/status-in control run)))) :busy)
                    (let [attempt (launch! service place prior workers)]
                      (swap! (:resumes service) inc)
                      attempt))
                  ("cancel" "status") prior
                  (check false :invalid))))))]
    (when (and (= action "cancel") (not (stopped? control (:run progress))))
      (jobs/cancel! (:run progress)))
    (authorize!)
    (locking active
      (check (not @closed?) :closed)
      (report control (store/batch @conn id)))))
