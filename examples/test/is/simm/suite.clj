(ns is.simm.suite
  "Run compatible groups in one JVM. Load only the requested namespaces."
  (:require [clojure.test :as test]))

(def groups
  {"simulation"  '[is.simm.freight-test
                   is.simm.simulation.search-test]
   "experiments" '[is.simm.wiki-eval-test
                   is.simm.workflow-eval-test is.simm.shop-test]})

(defn- check! [group]
  (let [suites (or (groups group) (throw (ex-info "Unknown suite" {:group group})))
        start (System/nanoTime)]
    (run! require suites)
    (let [result (apply test/run-tests suites)]
      (println group "took" (quot (- (System/nanoTime) start) 1000000) "ms")
      (and (pos? (:test result)) (test/successful? result)))))

(defn -main [& selections]
  (let [results (mapv check! (or (seq selections) (keys groups)))]
    (System/exit (if (every? true? results) 0 1))))
