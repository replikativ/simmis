(ns is.simm.desktop.suite
  (:require [clojure.test :as test]
            [is.simm.desktop.evaluation-test]
            [is.simm.desktop.agents-test]
            [is.simm.desktop.model-turn-test]
            [is.simm.desktop.collections-test]
            [is.simm.desktop.bootstrap-test]
            [is.simm.desktop.conversation-test]
            [is.simm.desktop.directory-test]
            [is.simm.desktop.files-test]
            [is.simm.desktop.notebook-test]
            [is.simm.desktop.forms-test]
            [is.simm.desktop.intake-test]
            [is.simm.desktop.observation-test]
            [is.simm.desktop.speaker-test]))

(defn -main []
  (let [result (test/run-all-tests #"is\.simm\.desktop\..*-test")]
    (System/exit (if (and (pos? (:test result)) (test/successful? result)) 0 1))))
