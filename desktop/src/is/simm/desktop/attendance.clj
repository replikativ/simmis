(ns is.simm.desktop.attendance
  "Session-bound room call attendance. The server holds the admission lock.")

(defn- join [issue membership actor display {:keys [room] :as request}]
  (if (and issue (= request {:room room}) (string? room) (some? membership))
    (issue room actor display)
    {:error :denied}))

;; What somebody in a call can tell about it, and what the room hears of that
(def ^:private told {"heartbeat" nil "captions" :captions "transcript-off" :transcript-off "transcript-on" :transcript-on})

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
      (and (:joined? lease) (= event "transcript-ask"))
      (let [asked? (some (fn [[id other]] (and (not= id ticket) (= room (:room other)) (< (- now (:asked other 0)) 20000))) @leases)]
        (when-not asked? (swap! leases assoc-in [ticket :asked] now))
        {:ok true :start? (not asked?)})
      (and (:joined? lease) (or (= event "joined") (contains? told event)))
      (do (some->> (told event) (signal! room actor))
          (when (= event "transcript-off")
            (swap! leases update-vals #(cond-> % (= room (:room %)) (dissoc :asked))))
          (swap! leases assoc-in [ticket :until] (+ now 150000))
          {:ok true})
      :else denied)))

(defn expire! [leases signal! active?]
  (doseq [[id {:keys [until] :as lease}] @leases
          :when (or (<= until (System/currentTimeMillis)) (not (active? lease)))]
    (leave! leases signal! id)))
