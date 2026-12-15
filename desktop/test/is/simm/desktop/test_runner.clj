(ns is.simm.desktop.test-runner
  (:require [clojure.test :as t]
            is.simm.desktop.channel-test
            is.simm.desktop.enquiries-test
            is.simm.desktop.layout-test))

(defn -main []
  (let [result (t/run-tests 'is.simm.desktop.channel-test 'is.simm.desktop.enquiries-test
                            'is.simm.desktop.layout-test)]
    (shutdown-agents)
    (System/exit (if (t/successful? result) 0 1))))
