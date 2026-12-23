(ns is.simm.desktop.directory-test
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.operations :as ops]))

(deftest interrupted-creation-requires-explicit-recovery
  (c/with-rooms {:peers ["Reader"]}
    (fn [{owner :owner [peer] :peers :keys [open]}]
      (open
       (fn [host]
         (let [command (c/id)
               request {:command command :parent c/room :title "Private"}
               attempts (atom 0) opened (atom {})
               ;; The first attempt to open the new room fails after the
               ;; organization has recorded it.
               host (assoc host
                           :open! (fn [{:keys [id]}]
                                    (is (= command id))
                                    (when (= 1 (swap! attempts inc)) (throw (ex-info "Interrupted installation" {})))
                                    (swap! opened assoc id (assoc ((:lookup host) c/room) :room-id id))
                                    (@opened id))
                           :lookup #(or (@opened %) ((:lookup host) %)))
               invoke (partial ops/invoke! host owner)
               rooms #(set (:rooms (invoke :rooms {})))]
           (is (= :denied (:error (invoke :create-room (assoc request :command (c/id) :parent (c/id))))))
           (is (= {:error :unavailable} (invoke :create-room request)))
           (testing "the room is recorded but not offered until someone recovers it"
             (is (:recorded (invoke :receipt {:command command})))
             (is (not (contains? (rooms) command)))
             (is (= 1 @attempts))
             (is (= {:recorded false} (ops/invoke! host peer :recover {:command command})))
             (is (= 1 @attempts)))
           (testing "recovery opens it once"
             (is (:recorded (invoke :recover {:command command})))
             (is (:recorded (invoke :recover {:command command})))
             (is (= 2 @attempts))
             (is (contains? (rooms) command))
             (is (not (contains? (set (:rooms (ops/invoke! host peer :rooms {}))) command))))
           (is (= :conflict (:error (invoke :create-room (assoc request :title "Changed")))))))))))

(deftest renaming-belongs-to-whoever-manages-it
  (c/with-rooms {:peers ["Reader"]}
    (fn [{owner :owner [peer] :peers :keys [open]}]
      (open
       (fn [host]
         (let [rename {:command (c/id) :memory c/memory :title "Archive"}
               title #(-> (c/entry host % c/room) :memories first :title)]
           (is (= :denied (:error (ops/invoke! host peer :rename-memory rename))))
           (is (= :denied (:error (ops/invoke! host peer :rename-room {:command (c/id) :room c/room :title "Mine"}))))
           (dotimes [_ 2] (is (:receipt (ops/invoke! host owner :rename-memory rename))))
           (is (= :conflict (:error (ops/invoke! host owner :rename-memory (assoc rename :title "Changed")))))
           (is (= ["Archive" "Archive"] (map title [owner peer])))
           (is (:receipt (ops/invoke! host owner :rename-room {:command (c/id) :room c/room :title "Launch"})))
           (is (= "Launch" (:title (c/entry host peer c/room))))
           (is (= "Archive" (title peer)) "a room's name and its Memory's are separate")
           (let [settings #(:settings (ops/invoke! host % :rooms {}))]
             (is (= "Reader" (get-in (settings peer) [:personal :name])))
             (is (nil? (:organization (settings peer))) "people and their accounts are for admins")
             (is (:people (:organization (settings owner)))))))))))
