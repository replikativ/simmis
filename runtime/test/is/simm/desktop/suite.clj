(ns is.simm.desktop.suite
  (:require [clojure.test :as test]
            [clojure.java.io :as io]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.home-lock :as home-lock]
            [dvergr.system.db :as system-db]
            [is.simm.desktop.evaluation-test]
            [is.simm.desktop.agents-test]
            [is.simm.desktop.adoption-test]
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
  ;; A working interpreter also resolves its agent in Dvergr's system DB.
  ;; Never take the developer's project lock or use its actor registry.
  (let [home (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-desktop-home-" (make-array java.nio.file.attribute.FileAttribute 0)))
        result (try
                 (paths/set-home! home)
                 (test/run-all-tests #"is\.simm\.desktop\..*-test")
                 (finally
                   (system-db/reset-conn!)
                   (home-lock/release!)
                   (paths/set-home! nil)
                   (doseq [file (reverse (file-seq home))] (io/delete-file file true))))]
    (System/exit (if (and (pos? (:test result)) (test/successful? result)) 0 1))))
