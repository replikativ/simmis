(ns is.simm.suite
  "Run compatible groups in one JVM. Load only the requested namespaces."
  (:require [clojure.test :as test]))

(def groups
  {"memory"      '[is.simm.memory-test]
   "schemas"     '[is.simm.schema.crm-test is.simm.schema.managed-test]
   "simulation"  '[is.simm.simulation.coupled-test
                   is.simm.simulation.dynamics-test
                   is.simm.simulation.evolution-test
                   is.simm.simulation.history-test
                   is.simm.simulation.invoice-test
                   is.simm.simulation.lifecycle-test
                   is.simm.simulation.network-test
                   is.simm.simulation.runtime-test
                   is.simm.simulation.search-test
                   is.simm.simulation.store-test]
   "experiments" '[is.simm.reference-memory-test is.simm.wiki-eval-test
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
