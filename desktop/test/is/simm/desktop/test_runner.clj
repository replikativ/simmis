(ns is.simm.desktop.test-runner
  (:require [clojure.test :as t]
            is.simm.desktop.ancestry-test
            is.simm.desktop.channel-test
            is.simm.desktop.excerpt-test
            is.simm.desktop.enquiries-test
            is.simm.desktop.session-test
            is.simm.desktop.layout-test))

(defn -main []
  (let [result (t/run-tests 'is.simm.desktop.excerpt-test 'is.simm.desktop.ancestry-test 'is.simm.desktop.channel-test 'is.simm.desktop.enquiries-test
                            'is.simm.desktop.layout-test 'is.simm.desktop.session-test)]
    (shutdown-agents)
    (System/exit (if (t/successful? result) 0 1))))
