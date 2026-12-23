(ns is.simm.desktop.meeting-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.attendance :as attendance]))

(deftest only-confirmed-attendance-counts
  (let [leases (atom {})
        events (atom [])
        signal! #(swap! events conj [%1 %2 %3])
        send! (fn [session request]
                (attendance/presence! leases signal! session "actor" ["team" "studio"]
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
