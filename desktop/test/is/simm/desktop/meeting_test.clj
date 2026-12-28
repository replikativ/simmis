(ns is.simm.desktop.meeting-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [jsonista.core :as json]
            [is.simm.desktop.attendance :as attendance]
            [is.simm.desktop.meeting :as meeting]))

(deftest an-invitation-is-for-one-room-and-allows-a-transcript-only
  (let [issue (meeting/issuer {"SIMMIS_JITSI_URL" "https://meet.example"
                               "SIMMIS_JITSI_JWT_SECRET" (apply str (repeat 32 "x"))} "owner")
        claims (fn [room]
                 (let [[_ token] (re-find #"jwt=([^#]+)" (:src (issue room "ada" "Ada")))]
                   (json/read-value (.decode (java.util.Base64/getUrlDecoder) ^String (second (str/split token #"\.")))
                                    json/keyword-keys-object-mapper)))
        {:keys [room nbf exp context]} (claims "studio")]
    (is (= (meeting/conference-id "owner" "studio") room))
    (is (not= room (:room (claims "team"))))
    (is (<= (- exp nbf) 310))
    (is (= {:user {:id "ada" :name "Ada"} :features {:transcription true}} context))))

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
