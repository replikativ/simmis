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

(deftest only-the-transcriber-tells-what-is-said
  (let [secret (apply str (repeat 32 "s")) heard (atom [])
        listen (meeting/listener secret #(if (= "Boom" (:text %)) (throw (ex-info "No" {:reason :denied})) (swap! heard conj %)))
        conference "0b0c7a5e-0000-4000-8000-000000000001"
        event {:room_name (str conference "@muc.meet.jitsi") :event "SPEECH" :is_interim false :timestamp 7
               :participant {:name " Jo\nLee "} :transcript [{:text "Two  pumps"}]}
        send! (fn [e & [s]] (listen (str meeting/speech-path (or s secret)) (constantly e)))]
    (is (= 200 (send! event)))
    (is (= [{:conference conference :at 7 :who "Jo Lee" :text "Two pumps"}] @heard))
    (is (= [404 404] [(send! event "") (send! event (str secret "s"))]))
    (is (= [200 200 200] (map send! [(assoc event :is_interim true) {:room_name "x" :event "JOIN"} (assoc event :transcript [{:text " "}])])) "nothing to keep")
    (is (= [403 403 403] (map send! [(assoc event :room_name "studio") (assoc event :timestamp "7") (assoc event :transcript [{:text "Boom"}])])))
    (is (= 1 (count @heard)))
    (is (thrown? Exception (meeting/speech-secret {"SIMMIS_CALL_SPEECH_SECRET" "short"})))
    (is (nil? (meeting/speech-secret {})))))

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
    (is (= :denied (:error (event "first" a "transcript-off"))) "who left decides nothing")
    (is (= [{:ok true} {:ok true}] (map #(event "second" b %) ["transcript-off" "transcript-on"])))
    (is (= :denied (:error (event "second" b "finished"))))
    (is (= [:joined :joined :transcript-off :transcript-on] (mapv last @events)))
    (swap! leases assoc-in [b :until] 0)
    (attendance/expire! leases signal! (constantly true))
    (is (= [:joined :joined :transcript-off :transcript-on :finished] (mapv last @events)))
    (is (empty? @leases))))

(deftest one-browser-starts-the-transcriber
  (let [leases (atom {})
        send! #(attendance/presence! leases (constantly true) "session" "actor" 0 (constantly {:src "preview"}) "Name" %)
        [a b elsewhere] (map #(:ticket (send! {:room %})) ["team" "team" "studio"])
        event #(send! {:room (if (= elsewhere %1) "studio" "team") :ticket %1 :event %2})
        start? #(:start? (event % "transcript-ask"))]
    (is (= :denied (:error (event a "transcript-ask"))) "only who is in the call")
    (run! #(event % "joined") [a b elsewhere])
    (is (= [true false true true] (map start? [a b a elsewhere])))
    (event a "transcript-off")
    (is (= [true false] (map start? [b a])) "whoever wants it on again first")
    (event b "left")
    (is (start? a))))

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
