(ns is.simm.simulation.suite
  "Ordinary simulation tests. Cross-process recovery also needs the phase runners."
  (:require [clojure.test :as t]
            is.simm.simulation.coupled-test
            is.simm.simulation.dynamics-test
            is.simm.simulation.evolution-test
            is.simm.simulation.history-test
            is.simm.simulation.invoice-test
            is.simm.simulation.lifecycle-test
            is.simm.simulation.network-test
            is.simm.simulation.runtime-test
            is.simm.simulation.search-test))

(defn -main []
  (let [result (t/run-tests 'is.simm.simulation.coupled-test
                            'is.simm.simulation.dynamics-test
                            'is.simm.simulation.evolution-test
                            'is.simm.simulation.history-test
                            'is.simm.simulation.invoice-test
                            'is.simm.simulation.lifecycle-test
                            'is.simm.simulation.network-test
                            'is.simm.simulation.runtime-test
                            'is.simm.simulation.search-test)]
    (System/exit (if (t/successful? result) 0 1))))
