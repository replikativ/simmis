(ns is.simm.desktop.access-change-test
  "Access that ends stays ended, even when the command's reply was lost."
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.operations :as ops]
            [is.simm.intake.host :as host]
            [is.simm.intake.room-test :as fixture]
            [is.simm.rooms.journal :as journal]))

(deftest withdrawal-after-lost-acknowledgement
  (fixture/funded! {host/unit 1M}
    (fn [control run]
      (let [owner (str (random-uuid))
            peer (str (random-uuid))
            open #(ops/with-workspace control run owner {owner "Owner" peer "Colleague"}
                                      nil (constantly nil) %)
            args {:basis 0 :command (str (random-uuid)) :subject peer :relation "direct" :enabled false}
            append! journal/append!]
        (open
          (fn [workspace]
            (is (= :denied (:error (ops/invoke! workspace peer :membership args))))
            (is (= :invalid (:error (ops/invoke! workspace peer :workspace {:actor owner}))))
            (with-redefs [journal/append! (fn [desk row]
                                            (append! desk row)
                                            (throw (ex-info "lost reply" {})))]
              (is (= :unavailable (:error (ops/invoke! workspace owner :membership args)))))
            (doseq [actor [peer owner]]
              (is (not (ops/can? workspace actor :read)))
              (is (= :denied (:error (ops/invoke! workspace actor :workspace {})))))))
        (open
          (fn [workspace]
            (is (not (ops/can? workspace peer :read)))
            (is (= 1 (get-in (ops/invoke! workspace owner :membership args) [:receipt :position])))
            (is (= :conflict (:error (ops/invoke! workspace owner :membership (assoc args :enabled true)))))))))))

(deftest interrupted-detach-fences-cross-room-reads
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-links-" (make-array java.nio.file.attribute.FileAttribute 0)))
        owner (str (random-uuid))
        peer (str (random-uuid))
        append! journal/append!
        link {:destination "studio" :memory "team" :basis 0 :mode "attach" :command (str (random-uuid))}
        detach (assoc link :mode "detach" :basis 1 :command (str (random-uuid)))
        path {:room "studio" :memory "team" :generation 3}]
    (try
      (fixture/funded! {host/unit 1M}
        (fn [team run]
          (ops/with-workspace team run owner {owner "Owner" peer "Colleague"} nil (constantly nil)
            (fn [workspace]
              (let [open (fn [f]
                           (ledger/with-studio root
                             (fn [studio]
                               (ops/with-workspace studio nil owner {owner "Owner"} nil (constantly nil)
                                 #(f (assoc workspace :studio %))))))]
                (open
                 (fn [host]
                   (is (= :denied (:error (ops/invoke! host peer :link-memory link))))
                   (is (:receipt (ops/invoke! host owner :link-memory link)))
                   (is (:page (ops/invoke! host owner :document path)))
                   (is (= :denied (:error (ops/invoke! host peer :document path))))
                   (with-redefs [journal/append! (fn [desk row]
                                                   (append! desk row)
                                                   (throw (ex-info "lost reply" {})))]
                     (is (= :unavailable (:error (ops/invoke! host owner :link-memory detach)))))
                   (is (= :denied (:error (ops/invoke! host owner :document path))))
                   (is (= ["team"] (:rooms (ops/invoke! host owner :rooms {}))))
                   (is (:page (ops/invoke! host owner :workspace {})))))
                (open
                 (fn [host]
                   (is (= 2 (:version (ops/invoke! host owner :rooms {}))))
                   (is (:receipt (ops/invoke! host owner :link-memory detach)))
                   (is (= :denied (:error (ops/invoke! host owner :document path)))))))))))
      (finally
        (doseq [file (reverse (file-seq root))] (clojure.java.io/delete-file file true))))))
