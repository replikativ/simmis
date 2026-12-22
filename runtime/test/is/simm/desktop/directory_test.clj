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
                (is (= 1 (:version (invoke :rooms {}))))
                (let [before (invoke :rooms {})
                      project (-> before :directory last :memories first)
                      cmd {:command (str (random-uuid)) :memory (:id project) :title "Field notes" :basis 1}]
                  (is (= "Private" (:title project)))
                  (is (:rename? project))
                  (is (:manage-room? (last (:directory before))))
                  (is (:manage-links? (last (:directory before))))
                  (is (nil? (get-in before [:settings :system])))
                  (is (get-in before [:settings :organization :manage-directory?]))
                  (is (= :denied (:error (ops/invoke! (assoc host :owner "other") actor :rename-memory cmd))))
                  (is (:receipt (invoke :rename-memory cmd)))
                  (is (:receipt (invoke :rename-memory cmd)))
                  (let [peer "reader"
                        shared (-> host (assoc :operator peer :template {:commit "pin"})
                                   (assoc-in [:people peer] "Reader"))
                        rename {:command (str (random-uuid)) :memory "team" :basis 2 :title "Team archive"}]
                    (is (= :denied (:error (ops/invoke! shared peer :rename-memory rename))))
                    (is (:receipt (invoke :rename-memory rename)))
                    (let [view (ops/invoke! shared peer :rooms {})]
                      (is (= ["team"] (:rooms view)))
                      (is (false? (:manage-room? (first (:directory view)))))
                      (is (false? (-> view :directory first :memories first :rename?)))
                      (is (= "Team archive" (-> view :directory first :memories first :title)))
                      (is (= {:personal {:name "Reader"} :system {:template {:commit "pin"} :grant-policy {:frozen false :basis 0}}}
                             (:settings view)))
                      (is (not (contains? view :version)))))
                  (is (= :conflict (:error (invoke :rename-memory (assoc cmd :title "Changed")))))
                  (is (= :stale (:error (invoke :rename-memory (assoc cmd :command (str (random-uuid)))))))
                  (let [after (invoke :rooms {})]
                    (is (= 3 (:version after)))
                    (is (= "Private" (-> after :directory last :title)))
                    (is (= (assoc project :title "Field notes") (-> after :directory last :memories first))))))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))
