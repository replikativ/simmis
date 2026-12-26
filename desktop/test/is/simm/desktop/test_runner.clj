(ns is.simm.desktop.test-runner
  (:require [clojure.test :as t]
            is.simm.desktop.environment.timeline-test
            is.simm.desktop.meeting-test
            is.simm.desktop.review.ancestry-test
            is.simm.desktop.sharing-test
            is.simm.desktop.sync.channel-test
            is.simm.desktop.sync.excerpt-test
            is.simm.desktop.sync.session-test
            is.simm.desktop.workspace.layout-test))

(defn -main []
  (let [result (t/run-tests 'is.simm.desktop.environment.timeline-test 'is.simm.desktop.meeting-test 'is.simm.desktop.sharing-test 'is.simm.desktop.sync.excerpt-test 'is.simm.desktop.review.ancestry-test 'is.simm.desktop.sync.channel-test
                            'is.simm.desktop.workspace.layout-test 'is.simm.desktop.sync.session-test)]
    (shutdown-agents)
    (System/exit (if (t/successful? result) 0 1))))
