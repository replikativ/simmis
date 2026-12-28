(ns is.simm.desktop.proposal-checks
  "Required tests of a proposed merge. Only main supplies the suite and its
   tests. Each evaluation gets a new Dvergr base context without room tools."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [dvergr.sandbox :as sandbox]
            [is.simm.desktop.files :as files])
  (:import [java.io PushbackReader StringReader]))

(def settings "simmis-checks.edn")

(defn- suite [raw]
  (when-let [text (when (<= (alength ^bytes raw) 4096) (files/decode raw))]
    (with-open [r (PushbackReader. (StringReader. text))]
      (let [{:keys [sci] :as config} (edn/read r)]
        (when (and (= #{:sci} (set (keys config)))
                   (vector? sci) (<= 1 (count sci) 32)
                   (every? #(and (simple-symbol? %)
                                 (re-matches #"[a-zA-Z][\w-]*(?:\.[a-zA-Z][\w-]*)*" (str %))) sci)
                   (apply distinct? sci)
                   (= ::end (edn/read {:eof ::end} r)))
          sci)))))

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

(defn check
  "Each reader takes a relative path and returns bytes or nil. No configuration
   means no execution. Invalid settings and incomplete runs never count as passes."
  [main merged]
  (when-let [raw (main settings)]
    (if-let [tests (try (suite raw) (catch Exception _ nil) (catch StackOverflowError _ nil))]
      (try (run-suite main merged tests)
           (catch InterruptedException e (throw e))
           (catch Exception _ {:status :error :report "The test runner could not finish."}))
      {:status :invalid :report "Expected {:sci [example-test]} in simmis-checks.edn on main."})))
