(ns is.simm.desktop.health
  "Whether this server works, and its measurements. The paths and the names are those of Datahike's server, so
   the same monitoring reads both. They hold numbers and ids, and nothing that anybody wrote."
  (:require [clojure.core.async.impl.protocols :as channel]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.connections :as connections]
            [datahike.metrics :as database]
            datahike.writer
            [is.simm.desktop.automation :as automation]
            [is.simm.desktop.large :as large]
            [konserve.core :as k]
            [konserve.metrics :as store]
            [replikativ.logging :as log]
            [replikativ.metrics :as metrics]
            [replikativ.metrics.jvm :as jvm]
            [replikativ.metrics.konserve :as store-metrics]
            [replikativ.metrics.prometheus :as prometheus]
            [taoensso.trove :as trove])
  (:import [java.io File]
           [java.nio.file Files]
           [java.security MessageDigest]))

(defn- works?
  "Read from the store of a connection, and see that it still takes changes. A key that is missing is fine."
  [[[id _] {:keys [conn]}]]
  (try
    (let [{:keys [store writer]} @(:wrapped-atom conn)]
      (k/get store ::probe nil {:sync? true})
      ;; After an error while writing a store can be read, but takes nothing any more
      (or (not (instance? datahike.writer.LocalWriter writer))
          (not (channel/closed? (:transaction-queue writer)))
          (do (log/warn ::closed "A database takes no changes any more" {:database id}) false)))
    (catch Exception e
      (log/warn ::unreadable "A database cannot be read" {:database id :error (class e)})
      false)))

(defn- spare
  "Bytes left and in all where the data is."
  [path]
  (let [file ^File (io/file path)] [(.getUsableSpace file) (.getTotalSpace file)]))

(defn ready? [path]
  (let [[left] (spare path)
        ;; all of them, so that the log names each that fails
        broken (into [] (remove works?) (filter (comp :conn val) @connections/*connections*))]
    (when (< left large/least-spare) (log/warn ::full "The disk is almost full" {:bytes left}))
    (and (empty? broken) (<= large/least-spare left))))

(defn- text
  "A file of the system, which has no length. Nil if there is none."
  [file]
  (try (str/trim (Files/readString (.toPath ^File file)))
       (catch java.io.IOException _)))

(defn- groups
  "The control group of this process and those around it, as far as they can be seen."
  []
  (let [root (io/file "/sys/fs/cgroup")
        own (some-> (text (io/file "/proc/self/cgroup")) (->> (re-find #"(?m)^0::/(.*)$")) second)]
    (when own
      (take-while some? (iterate #(when (not= root %) (.getParentFile ^File %))
                                 (if (str/blank? own) root (io/file root own)))))))

(defn- gauge [name help value]
  {:name name :type :gauge :help help :labels {} :value value})

(defn- counter [name help value]
  (assoc (gauge name help value) :type :counter))

(defn- fields [group file]
  (into {} (map (fn [[_ k n]] [k (parse-long n)]))
        (re-seq #"(?m)^(\w+) (\d+)$" (or (text (io/file group file)) ""))))

(defn- amount [group file]
  (some-> (text (io/file group file)) parse-long))

(defn- cgroup-samples [scope group]
  ;; Read only fixed kernel fields. A missing controller or an unlimited
  ;; group must never look like a zero limit.
  (when group
    (let [cpu (fields group "cpu.stat")
          events (fields group "memory.events")
          current (amount group "memory.current")
          limit (amount group "memory.max")
          idle (when current (get (fields group "memory.stat") "inactive_file"))
          [quota period] (some-> (text (io/file group "cpu.max")) (str/split #"\s+") (->> (map parse-long)))
          instance? (= scope :instance)]
      (concat
       (when (and current idle (or limit (not instance?)))
         [(gauge (if instance? :simmis_memory_used_bytes :simmis_pool_memory_used_bytes)
                 "Memory in use without inactive file cache" (max 0 (- current idle)))])
       (when limit
         [(gauge (if instance? :simmis_memory_limit_bytes :simmis_pool_memory_limit_bytes)
                 "Memory ceiling in bytes" limit)])
       (when (and quota period (pos? period))
         [(assoc (gauge :simmis_cpu_limit_cores "CPU ceiling in cores" (/ (double quota) period))
                 :labels {:scope scope})])
       (for [[k n help] [["usage_usec" :simmis_cpu_seconds_total "CPU time consumed"]
                         ["throttled_usec" :simmis_cpu_throttled_seconds_total "Time throttled by CPU limits"]]
             :let [v (get cpu k)] :when v]
         (assoc (counter n help (/ v 1e6)) :labels {:scope scope}))
       (for [k ["high" "max" "oom" "oom_kill"] :let [v (get events k)] :when v]
         (assoc (counter :simmis_memory_events_total "Kernel memory pressure events" v)
                :labels {:scope scope :event k}))))))

(defn- instance-group []
  ;; deploy/start.sh places the JVM under /server and guests under /machines.
  ;; Elsewhere retain the nearest visible memory limit.
  (let [gs (groups)]
    (if (= (first gs) (io/file "/sys/fs/cgroup/server"))
      (second gs)
      (or (some #(when (amount % "memory.max") %) gs) (first gs)))))

(defn- outstanding [desk now]
  (let [s (some-> desk :state deref)
        service (some-> desk :monitor-service deref)
        since (some-> desk :models :recovery-since deref)]
    (concat
     (when since [[:recovery (/ (max 0 (- now since)) 1000.0)]])
     (for [[kind at] (concat (automation/outstanding s service now)
                             (map #(vector :answer %) (vals (:pending-answers s))))]
       [kind (/ (max 0 (- now (or at now))) 1000.0)]))))

(defn- run-summary [desks]
  ;; Sample the running workers, without opening a room or reading its journal.
  (let [rooms (vals (desks))
        models (keep :models rooms)
        active (into [] (keep #(deref (:active %))) models)
        now (System/nanoTime)
        ms (System/currentTimeMillis)
        workers (for [worker active]
                  [(if (:waiting-for-helpers? worker) :helpers (:phase worker :execute))
                   (/ (max 0 (- now (or (:since-ns worker) now))) 1e9)])]
    {:work (group-by first (concat workers (mapcat #(outstanding % ms) rooms)))
     :blocked (count (filter #(deref (:blocked? %)) models))
     :active (count active)
     :waiting (count (filter :waiting-for-helpers? active))
     :quiet (reduce max 0 (for [worker active :let [at (:progress-ns worker)] :when at]
                            (/ (- now at) 1e9)))}))

(defn- samples [path {:keys [sessions streams desks diagnostic-stats machine-group pool-stats dispatch-stats observation-stats]}]
  (let [[left total] (spare path)
        pool (when pool-stats (pool-stats))
        {:keys [blocked active waiting quiet work]} (when desks (run-summary desks))]
    (cond-> [(gauge :simmis_disk_free_bytes "What is left of the disk with the data" left)
             (gauge :simmis_disk_size_bytes "The size of that disk" total)
             (gauge :simmis_sessions "People and programs signed in" (count @sessions))
             (gauge :simmis_streams "People who have it open or had it lately" (count @streams))]
      true (into (cgroup-samples :instance (instance-group)))
      machine-group (into (cgroup-samples :pool machine-group))
      pool (conj (gauge :simmis_pool_slots "Maximum resident machine accounts" (:slots pool))
                 (gauge :simmis_pool_occupied "Distinct resident machine accounts" (:occupied pool))
                 (counter :simmis_pool_refusals_total "Account admissions refused by the full pool" (:refusals pool)))
      observation-stats
      (into (let [{:keys [active queued occupied refused]} (observation-stats)]
              [(gauge :simmis_observations_rendering "Refreshes assembling or encoding an answer" active)
               (gauge :simmis_observations_queued "Refreshes waiting for a reader" queued)
               (gauge :simmis_observations_occupied "Refreshes from wake to end of write" occupied)
               (counter :simmis_observations_refused_total "Refreshes refused by the full queue" refused)]))
      dispatch-stats
      (into (let [{:keys [queued oldest started delay]} (dispatch-stats)]
              [(gauge :simmis_dispatch_queued "Submissions awaiting worker entry" queued)
               (gauge :simmis_dispatch_oldest_seconds "Age of oldest submission awaiting worker entry" oldest)
               (counter :simmis_dispatch_started_total "Room executor tasks started" started)
               (counter :simmis_dispatch_wait_seconds_total "Total wait until worker entry" delay)]))
      desks (conj (gauge :simmis_rooms_blocked "Open rooms blocking new model Runs for recovery" blocked)
                  (gauge :simmis_runs_active "Active top-level model workers, including those waiting for helpers" active)
                  (gauge :simmis_runs_waiting_for_helpers "Active model workers waiting for helpers" waiting)
                  (gauge :simmis_run_silence_seconds "Longest time since a model worker started or reported activity" quiet))
      desks
      (into (for [phase [:prepare :restore :execute :provider :tool :checkpoint :handover :helpers :record :publish :settle :evaluate
                         :answer :recovery :due :source :capacity :review :held]
                  :let [rows (get work phase)]
                  sample [(gauge :simmis_work "Current work and outstanding waits by phase" (count rows))
                          (gauge :simmis_work_oldest_seconds "Age of oldest work in phase" (reduce max 0 (map second rows)))]]
              (assoc sample :labels {:phase (name phase)})))
      diagnostic-stats
      (into (let [{:keys [alive? queued written dropped failures handler-failures capacity directory]} (diagnostic-stats)
                  [free size] (when directory (spare directory))]
              (cond-> [(gauge :simmis_diagnostics_up "Local diagnostic writer thread running" (if alive? 1 0))
                       (gauge :simmis_diagnostics_queued "Events waiting for the diagnostic writer" queued)
                       (counter :simmis_diagnostics_written_total "Diagnostic records stored" written)
                       (counter :simmis_diagnostics_dropped_total "Records lost to overload or storage failure" dropped)
                       (counter :simmis_diagnostics_failures_total "Failed batches and handler errors" (+ failures handler-failures))]
                capacity (conj (gauge :simmis_diagnostics_capacity "Diagnostic queue capacity in records" capacity))
                directory (conj (gauge :simmis_diagnostics_disk_free_bytes "Usable space on the diagnostic volume" free)
                                (gauge :simmis_diagnostics_disk_size_bytes "Size of the diagnostic volume" size))))))))

(defn- counting
  "A log function that also counts what may need somebody. Only the kind is counted, as the text can tell what
   people wrote."
  [write!]
  (fn [namespace coords level id event]
    (when (#{:warn :error :fatal} level)
      (metrics/inc! :simmis_log_total {:level level :kind (if (keyword? id) (subs (str id) 1) (str namespace))}))
    (write! namespace coords level id event)))

(defn measure!
  "Begin to count. Returns what ends that."
  []
  (database/describe!)
  (store-metrics/describe!)
  (metrics/describe! :simmis_operation_failures_total {:type :counter :help "Failures by operation and bounded reason"})
  (metrics/describe! :simmis_connector_operations_total {:type :counter :help "Connector attempts by stage and outcome"})
  (metrics/describe! :simmis_connector_operation_seconds
                     {:type :histogram :help "Connector operation time including approval and provider waits"})
  (metrics/describe! :simmis_run_stage_seconds {:type :histogram :help "Top-level model Run stage duration including failed calls"})
  (metrics/describe! :simmis_runs_total {:type :counter :help "Execution outcomes before publication and settlement"})
  (metrics/describe! :simmis_log_total {:type :counter :help "Warnings and errors in the log, by kind"})
  ;; Group before the registry allocates a histogram per store and operation.
  (store/add-sink! ::measure #(store-metrics/sink (assoc % :store-id "all")))
  (let [write! trove/*log-fn*]
    (trove/set-log-fn! (counting write!))
    #(do (trove/set-log-fn! write!) (store/remove-sink! ::measure))))

(defn observe!
  "Install the diagnostic sink around the optional metrics handler. Unwind in reverse order."
  [token dir]
  (let [end! (if token (measure!) (fn []))]
    (try
      (let [journal (when (seq dir)
                      ((requiring-resolve 'is.simm.desktop.diagnostics/start!) dir))]
        {:stats (:stats journal)
         :stop! #(try (when journal ((:stop! journal))) (finally (end!)))})
      (catch Throwable t (end!) (throw t)))))

(defn- same? [^String a ^String b]
  (MessageDigest/isEqual (.getBytes a "UTF-8") (.getBytes b "UTF-8")))

(defn token
  "Who may read the measurements, from the environment."
  []
  (when-let [token (not-empty (System/getenv "SIMMIS_METRICS_TOKEN"))]
    (when (< (count token) 32) (throw (ex-info "SIMMIS_METRICS_TOKEN needs 32 characters or more" {})))
    token))

(defn service
  "Answers a path with a status and text, or nil if the path is none of these. Anybody may ask for the health,
   so all who ask within some seconds get the same answer."
  [path host token]
  (let [checked (atom nil)
        fresh? #(and % (< (- (System/nanoTime) (:at %)) 5000000000))
        check! #(locking checked
                  (:ready? (if (fresh? @checked) @checked
                               (reset! checked {:ready? (ready? path) :at (System/nanoTime)}))))]
    (fn [uri authorization]
      (case uri
        "/health/live" [200 "live\n"]
        "/health/ready" (if (check!) [200 "ready\n"] [503 "not ready\n"])
        "/prometheus" (cond
                        (nil? token) [404 ""]
                        (not (same? (str "Bearer " token) (or authorization ""))) [401 ""]
                        :else [200 (prometheus/text (metrics/snapshot)
                                                    (concat (samples path host) (jvm/samples)
                                                            (database/connection-samples connections/*connections*)))])
        nil))))
