(ns is.simm.desktop.directory-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.operations :as ops]))

(deftest interrupted-creation-requires-explicit-recovery
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "directory-" (make-array java.nio.file.attribute.FileAttribute 0)))
        actor (str (random-uuid))
        command (str (random-uuid))
        request {:command command :parent "team" :basis 0 :title "Private"}
        receipt {:room "studio" :command command}
        installs (atom 0)
        installed (atom nil)]
    (try
      (ledger/with-studio root
        (fn [room]
          (ops/with-workspace room nil actor {actor "Reviewer"} nil (constantly nil)
            (fn [desk]
              (let [host (assoc desk :studio desk
                                :install! (fn [id title]
                                            (is (= [command "Private"] [id title]))
                                            (if (= 1 (swap! installs inc))
                                              (throw (ex-info "Interrupted installation" {}))
                                              (reset! installed desk)))
                                :lookup (fn [id] (when (= id command) @installed)))
                    invoke #(ops/invoke! host actor %1 %2)]
                (is (= {:error :unavailable} (invoke :create-room request)))
                (is (:recorded (invoke :receipt receipt)))
                (is (= ["team" "studio"] (:rooms (invoke :rooms {}))))
                (is (= 1 @installs))
                (is (:recorded (invoke :recover receipt)))
                (is (:recorded (invoke :recover receipt)))
                (is (= 2 @installs))
                (is (= ["team" "studio" command] (:rooms (invoke :rooms {}))))
                (is (= 1 (:version (invoke :rooms {})))))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))
