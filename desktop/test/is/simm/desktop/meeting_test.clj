(ns is.simm.desktop.meeting-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.attendance :as attendance]))

(deftest only-confirmed-attendance-counts
  (let [leases (atom {})
        events (atom [])
        signal! #(swap! events conj [%1 %2 %3])
        send! (fn [session request]
                (attendance/presence! leases signal! session "actor" 0
                                   (constantly {:src "preview"}) "Name" request))
        invite #(get (send! % {:room "team"}) :ticket)
        a (invite "first")
        b (invite "second")
        event (fn [session ticket action]
                (send! session {:room "team" :ticket ticket :event action}))]
    (is (empty? @events))
    (is (= :denied (:error (event "second" a "joined"))))
    (is (= :denied (:error (send! "first" {:room "studio" :ticket a :event "joined"}))))
    (is (= :denied (:error (event "first" a "captions"))))
    (is (:ok (event "first" a "joined")))
    (is (:ok (event "first" a "joined")))
    (is (:ok (event "second" b "joined")))
    (is (:ok (event "first" a "left")))
    (is (= :denied (:error (event "first" a "joined"))))
    (is (= [:joined :joined] (mapv last @events)))
    (swap! leases assoc-in [b :until] 0)
    (attendance/expire! leases signal! (constantly true))
    (is (= [:joined :joined :finished] (mapv last @events)))
    (is (empty? @leases))))

(deftest withdrawal-retires-only-the-lost-room
  (let [leases (atom {}) events (atom [])
        signal! #(swap! events conj [%1 %2 %3])
        send! #(attendance/presence! leases signal! "session" "actor" 0
                                     (constantly {:src "preview"}) "Name" %)]
    (doseq [room ["a" "b"]]
      (let [ticket (:ticket (send! {:room room}))]
        (is (:ok (send! {:event "joined" :room room :ticket ticket})))))
    (attendance/expire! leases signal! #(= "b" (:room %)))
    (is (= ["b"] (map :room (vals @leases))))
    (is (= ["a" "actor" :finished] (last @events)))
    (attendance/expire! leases signal! (constantly false))
    (is (empty? @leases))
    (is (= ["b" "actor" :finished] (last @events)))))

(deftest rejoining-cannot-renew-an-old-ticket
  (let [leases (atom {})
        send! #(attendance/presence! leases (constantly true) "session" "actor" %1
                                     (constantly {:src "preview"}) "Name" %2)
        ticket (:ticket (send! 0 {:room "a"}))
        joined {:room "a" :ticket ticket :event "joined"}]
    (is (:ok (send! 0 joined)))
    (is (= :denied (:error (send! nil {:room "a"}))))
    (is (= :denied (:error (send! 1 (assoc joined :event "heartbeat")))))))
