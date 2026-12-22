(ns is.simm.desktop.suite
  (:require [clojure.test :as test]
            [clojure.java.io :as io]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.home-lock :as home-lock]
            [dvergr.system.db :as system-db]))

(defn- desktop-tests []
  ;; Discover the replacement's tests on this module's test path. A new
  ;; namespace must run in CI without a second, hand-maintained inventory.
  (let [root (.getParentFile (io/file (io/resource "is/simm/desktop/suite.clj")))]
    (->> (file-seq root)
         (filter #(re-find #"_test\.clj$" (.getName %)))
         (map (fn [file]
                (with-open [r (java.io.PushbackReader. (io/reader file))]
                  (let [[form ns-name] (read r)]
                    (when-not (= 'ns form)
                      (throw (ex-info "Expected test namespace" {:file file})))
                    ns-name))))
         sort vec)))

(defn -main []
  ;; A working interpreter also resolves its agent in Dvergr's system DB.
  ;; Never take the developer's project lock or use its actor registry.
  (let [home (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-desktop-home-" (make-array java.nio.file.attribute.FileAttribute 0)))
        result (try
                 (paths/set-home! home)
                 (let [tests (desktop-tests)]
                   (run! require tests)
                   (apply test/run-tests tests))
                 (finally
                   (system-db/reset-conn!)
                   (home-lock/release!)
                   (paths/set-home! nil)
                   (doseq [file (reverse (file-seq home))] (io/delete-file file true))))]
    (System/exit (if (and (pos? (:test result)) (test/successful? result)) 0 1))))
