(ns is.simm.desktop.attendance
  "Session-bound room call attendance. The server holds the admission lock.")

(defn- join [issue membership actor display {:keys [room] :as request}]
  (if (and issue (= request {:room room}) (string? room) (some? membership))
    (issue room actor display)
    {:error :denied}))

;; What somebody in a call can tell about it, and what the room hears of that
(def ^:private told {"heartbeat" nil "captions" :captions "transcript-off" :transcript-off "transcript-on" :transcript-on
                    "video" :video "video-ended" :video-ended "video-off" :video-off "video-on" :video-on "video-busy" :video-busy "video-failed" nil})
(def ^:private asks {"transcript-ask" :transcript "video-ask" :video})

;; Only an invitation issued to this session can report its own attendance.
;; The embedded client reports presence, not an authoritative Jitsi audit.
(defn- leave! [leases signal! ticket]
  (let [{:keys [room actor joined?]} (get @leases ticket)]
    (when (and joined? (not-any? #(and (:joined? %) (= room (:room %)))
                                (vals (dissoc @leases ticket))))
      (signal! room actor :finished))
    (swap! leases dissoc ticket)))

(defn presence! [leases signal! session actor membership issue display {:keys [room ticket event] :as data}]
  (let [now (System/currentTimeMillis)
        lease (get @leases ticket)
        denied {:error :denied}]
    (cond
      (= data {:room room})
      (let [invite (join issue membership actor display data)]
        (if (:src invite)
          (let [id (str (random-uuid))]
            (swap! leases assoc id {:room room :actor actor :session session :membership membership :until (+ now 300000)})
            (assoc invite :ticket id))
          denied))
      (not (and lease (= session (:session lease)) (= actor (:actor lease))
                (= room (:room lease)) (= membership (:membership lease)) (< now (:until lease)))) denied
      (= event "left") (do (leave! leases signal! ticket) {:ok true})
      (and (= event "joined") (not (:joined? lease)))
      (if (signal! room actor :joined)
        (do (swap! leases update ticket assoc :joined? true :until (+ now 150000)) {:ok true})
        denied)
      ;; Jitsi starts a transcriber for each who asks at the same moment. One browser asks, the others join it.
      ;; Only a moderator can start the recorder, which no browser knows of itself. So who failed lets another try.
      (and (:joined? lease) (asks event))
      (let [kind (asks event)
            others (for [[id other] @leases :when (and (not= id ticket) (= room (:room other)))] other)
            since #(- now (get-in %1 [%2 kind] 0))
            start? (not-any? #(or (< (since % :asked) 20000)
                                  (and (:failed? lease) (not (:failed? %)) (< (since % :wants) 60000)))
                             others)]
        (swap! leases update ticket #(cond-> (assoc-in % [:wants kind] now) start? (assoc-in [:asked kind] now)))
        {:ok true :start? start?})
      (and (:joined? lease) (or (= event "joined") (contains? told event)))
      (do (some->> (told event) (signal! room actor))
          (when-let [kind ({"transcript-off" :transcript "video-off" :video} event)]
            (swap! leases update-vals #(cond-> % (= room (:room %)) (update :asked dissoc kind))))
          (when (= event "video-failed")
            (swap! leases update ticket #(-> % (assoc :failed? true) (update :asked dissoc :video))))
          (swap! leases assoc-in [ticket :until] (+ now 150000))
          {:ok true})
      :else denied)))

(defn expire! [leases signal! active?]
  (doseq [[id {:keys [until] :as lease}] @leases
          :when (or (<= until (System/currentTimeMillis)) (not (active? lease)))]
    (leave! leases signal! id)))
