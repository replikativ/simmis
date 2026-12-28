(ns is.simm.desktop.proposal-checks
  "Checks of a proposed merge. Only main supplies the policy and registered
   tests. Each SCI suite gets a new Dvergr base context without room tools."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [dvergr.sandbox :as sandbox]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.kondo :as kondo]
            [is.simm.desktop.machine-checks :as machine]
            [is.simm.desktop.meaning :as meaning])
  (:import [java.io PushbackReader StringReader]))

(def settings "simmis-checks.edn")

(defn- suite? [names]
  (and (vector? names) (<= 1 (count names) 32)
       (every? #(and (simple-symbol? %)
                     (re-matches #"[a-zA-Z][\w-]*(?:\.[a-zA-Z][\w-]*)*" (str %))) names)
       (apply distinct? names)))

(defn- valid-check? [[id {:keys [runner required namespaces] :as spec}]]
  (and (simple-keyword? id) (re-matches #"[a-z][a-z0-9-]{0,39}" (name id))
       (map? spec)
       (or (= runner :machine)
           (= (set (keys spec)) (cond-> #{:runner :required} (= runner :sci) (conj :namespaces))))
       (case runner
         :sci (and (boolean? required) (suite? namespaces))
         :clj-kondo (or (= :errors required) (false? required))
         :lesart (boolean? required)
         :machine (machine/valid? spec)
         false)))

(defn- runner-key [{:keys [runner] :as spec}]
  (if (= :machine runner) (machine/program spec) runner))

(defn- policy [raw]
  (when-let [text (when (<= (alength ^bytes raw) 4096) (files/decode raw))]
    (with-open [r (PushbackReader. (StringReader. text))]
      (let [eof (Object.)
            m (edn/read r)
            ;; Short form for a single required suite.
            {:keys [checks repair] :as config}
            (if (and (map? m) (= #{:sci} (set (keys m))))
              {:checks {:tests {:runner :sci :required true :namespaces (:sci m)}}} m)]
        (when (and (map? config) (every? #{:checks :repair} (keys config))
                   (map? checks) (<= 1 (count checks) 5)
                   (every? valid-check? checks)
                   (apply distinct? (map runner-key (vals checks)))
                   (or (not (contains? config :repair))
                       (and (map? repair) (= #{:automatic :max-attempts} (set (keys repair)))
                            (boolean? (:automatic repair)) (#{1 2} (:max-attempts repair))))
                   (identical? eof (edn/read {:eof eof} r)))
          config)))))

(defn- loader [main merged tests]
  (fn [{lib :namespace}]
    (let [stem (-> (str lib) (str/replace "." "/") (str/replace "-" "_"))
          ;; A proposed src/ file cannot shadow a registered test.
          roots (if (tests lib) [["test/" main]] [["src/" merged] ["test/" main]])]
      (some (fn [[root read]]
              (some (fn [ext]
                      (let [path (str root stem ext)]
                        (when-let [bytes (read path)]
                          {:file path :source (or (files/decode bytes)
                                                  (throw (ex-info "Unreadable Clojure source" {:path path})))})))
                    [".clj" ".cljc"]))
            roots))))

(def ^:private allocation-mib 192)

(defn- run-suite [main merged tests]
  (let [limit (sandbox/make-resource-limits :max-bytes (* allocation-mib 1024 1024))
        exhausted (volatile! nil)
        ;; An assertion can catch a resource exception. Keep the decision
        ;; outside SCI and stop again at the next interpreter checkpoint.
        check! (fn []
                 (when-let [e @exhausted] (throw e))
                 (try (limit)
                      (catch clojure.lang.ExceptionInfo e
                        (when (:limit-bytes (ex-data e)) (vreset! exhausted e))
                        (throw e))))
        ctx (sandbox/create-base-ctx :load-fn (loader main merged (set tests))
                                     :resource-limits check!)
        ;; Capture the runner before loading project code. Check each namespace
        ;; separately so an empty one cannot be covered up by another one.
        code (pr-str (list 'let ['runner 'clojure.test/run-tests]
                           (list 'mapv '(fn [lib] (require lib) (runner lib))
                                 (list 'quote tests))))
        {:keys [success value error stdout]} (sandbox/eval-code ctx code :timeout-ms 3000 :output-limit 4096)]
    (cond
      @exhausted
      {:status :error :report (str "SCI tests exceeded " allocation-mib
                                   " MiB of cumulative allocations. Reduce fixture sizes or repeated work.")}

      (not success)
      (let [message (str (:message error))]
        {:status (if (= :timeout (get-in error [:data :cause])) :timeout :error)
         :report (subs message 0 (min 512 (count message)))})

      (and (= (count tests) (count value))
           (every? (fn [{:keys [test pass fail error]}]
                     (and (pos? test) (pos? pass) (zero? fail) (zero? error))) value))
      {:status :passed :tests (reduce + (map :test value)) :assertions (reduce + (map :pass value))}

      :else {:status :failed :report stdout})))

(defn- static-result [runner views]
  (let [lint? (= runner :clj-kondo)
        {:keys [rows refused unread light?]}
        (if lint? (apply kondo/compare-versions @views) (meaning/findings @views))
        issues (if lint? (filter #(= :error (:level %)) rows) rows)]
    (cond
      (or refused (seq unread) light?)
      {:status :error :report (str (name runner) " could not complete the checks ("
                                  (name (or refused (if light? :partial :unreadable))) ").")}
      (seq issues)
      {:status :failed :report (str/join "\n" (for [{:keys [path line check code]} (take 6 issues)]
                                               (str (subs path 0 (min 200 (count path))) ":" line
                                                    " " (name check) " " code)))}
      :else {:status :passed})))

(defn- run-check [main merged views checker [id {:keys [runner required namespaces] :as spec}]]
  (let [start (System/nanoTime)
        result (try
                 (case runner
                   :machine (machine/run checker spec views)
                   :sci (run-suite main merged namespaces)
                   (static-result runner views))
                 (catch InterruptedException e (throw e))
                 (catch Exception _ {:status :error :report "The check could not finish."}))]
    (assoc result :id id :runner runner :required (boolean required)
           :ms (quot (- (System/nanoTime) start) 1000000))))

(defn evaluate
  "Only main names the checks. The two readers supply test and source files.
   Static and machine checks open the trees lazily. An advisory result never blocks."
  ([main merged views] (evaluate main merged views nil))
  ([main merged views checker]
   (when-let [raw (main settings)]
     (if-let [{:keys [checks repair]} (try (policy raw) (catch Exception _ nil) (catch StackOverflowError _ nil))]
       (let [results (mapv (partial run-check main merged views checker) (sort-by key checks))
             blocked (filter #(and (:required %) (not (#{:passed :pending} (:status %)))) results)
             ;; Explain why automatic retries stopped even if another check
             ;; also reported an ordinary assertion or lint failure.
             stopped (first (remove #(= :failed (:status %)) blocked))]
         (cond-> {:results results}
           (seq blocked) (assoc :failure (or stopped (first blocked)))
           (and (:automatic repair) (seq blocked) (not stopped))
           (assoc :attempts (:max-attempts repair))))
       (let [bad {:id :settings :runner :settings :required true :status :invalid
                  :report "Check simmis-checks.edn on main. Expected a test suite or a map of named checks."}]
         {:results [bad] :failure bad})))))
