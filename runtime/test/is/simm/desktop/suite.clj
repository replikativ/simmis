(ns is.simm.desktop.suite
  "Every test of the runtime, or the files named as arguments."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as test]
            [dvergr.substrate.home-lock :as home-lock]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as system-db]))

(defn- test-files []
  ;; Found on this module's test path. A new namespace must run in CI without
  ;; a second, hand-maintained inventory.
  (let [root (io/file "test/is/simm")]
    (sort (for [file (file-seq root) :when (str/ends-with? (.getName ^java.io.File file) "_test.clj")] (str file)))))

(defn- namespace-of [file]
  (with-open [r (java.io.PushbackReader. (io/reader file))]
    (let [[form ns-name] (read r)]
      (when-not (= 'ns form) (throw (ex-info "Expected test namespace" {:file file})))
      ns-name)))

(defn namespaces "Those of `files`, or of every test." ([] (namespaces (test-files))) ([files] (map namespace-of files)))

(defn- run-timed
  "The summary of `clojure.test`, and one row for each test."
  [files]
  (let [file-of (zipmap (namespaces files) files) rows (atom []) started (atom nil) problems (atom []) report test/report]
    (run! require (keys file-of))
    [(binding [test/report (fn [{:keys [type] :as m}]
                             (case type
                               :begin-test-var (do (reset! started (System/nanoTime)) (reset! problems []))
                               (:fail :error) (swap! problems conj (with-out-str (binding [test/*test-out* *out* test/*report-counters* nil] (report m))))
                               :end-test-var (let [{:keys [ns name]} (meta (:var m)) of (ns-name ns)]
                                               (swap! rows conj {:ns of :name name :file (file-of of) :problems @problems
                                                                 :seconds (/ (- (System/nanoTime) @started) 1e9)}))
                               nil)
                             (report m))]
       (apply test/run-tests (keys file-of)))
     @rows]))

(defn- write-report!
  "In the form of JUnit. CI shares out the files of the next run by these times."
  [path rows]
  (let [escape #(str/escape (str %) {\& "&amp;" \< "&lt;" \> "&gt;" \" "&quot;"})]
    (io/make-parents path)
    (spit path (str "<testsuites><testsuite name=\"runtime\">"
                    (str/join (for [{:keys [ns name file seconds problems]} rows]
                                (format "<testcase classname=\"%s\" name=\"%s\" file=\"%s\" time=\"%.3f\">%s</testcase>"
                                        (escape ns) (escape name) (escape file) seconds
                                        (str/join (for [p problems] (str "<failure>" (escape p) "</failure>"))))))
                    "</testsuite></testsuites>"))))

(defn- minutes-running []
  (/ (.getUptime (java.lang.management.ManagementFactory/getRuntimeMXBean)) 60000.0))

(defn -main
  "SIMMIS_TEST_REPORT names a file for the times, and SIMMIS_TEST_MINUTES how
   long all this may take."
  [& files]
  ;; A working interpreter also resolves its agent in Dvergr's system DB.
  ;; Never take the developer's project lock or use its actor registry.
  (let [home (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-desktop-home-" (make-array java.nio.file.attribute.FileAttribute 0)))
        [result rows] (try
                        (paths/set-home! home)
                        (run-timed (or (seq files) (test-files)))
                        (finally
                          (system-db/reset-conn!)
                          (home-lock/release!)
                          (paths/set-home! nil)
                          (doseq [file (reverse (file-seq home))] (io/delete-file file true))))
        limit (some-> (System/getenv "SIMMIS_TEST_MINUTES") parse-double)
        late? (and limit (< limit (minutes-running)))]
    (some-> (System/getenv "SIMMIS_TEST_REPORT") (write-report! rows))
    ;; Again, because CI keeps only the end of a long log.
    (run! println (mapcat :problems rows))
    (println "\nSlowest tests:")
    (doseq [{:keys [ns name seconds]} (take 10 (sort-by (comp - :seconds) rows))]
      (println (format "%6.1f s  %s/%s" seconds ns name)))
    (println (format "%.1f minutes%s" (minutes-running) (if late? (str ", and the limit is " limit ". Make a slow test cheaper.") "")))
    (System/exit (if (and (pos? (:test result)) (test/successful? result) (not late?)) 0 1))))
