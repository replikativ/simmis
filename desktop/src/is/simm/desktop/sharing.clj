(ns is.simm.desktop.sharing
  "Running screen shares. A share belongs to the session that started it and
   ends when that session, its access or its heartbeat does. The server holds
   the admission lock, except where a function says otherwise.")

(def ^:private lease-ms
  "A page in the background may be slowed down to one beat a minute."
  150000)

(defn- held [{:keys [shares]} session actor membership share]
  (let [lease (get @shares share)]
    (when (and lease (= [session actor] ((juxt :session :actor) lease))
               (= (membership actor (:room lease)) (:membership lease))
               (< (System/currentTimeMillis) (:until lease)))
      lease)))

(defn- finish! [{:keys [shares share-screen!]} share {:keys [room actor]}]
  (swap! shares dissoc share)
  (share-screen! room actor :finished {:share share}))

(defn control!
  "Start, keep or stop a share. `membership` answers the access a person has to a room."
  [{:keys [shares share-screen!] :as host} session actor membership {:keys [room sound share event]}]
  (let [until (+ (System/currentTimeMillis) lease-ms)]
    (if (= event "start")
      (let [access (membership actor room)
            ;; A page has one share. After a reload the old one would seem to go on.
            _ (when access
                (doseq [[old lease] @shares :when (= session (:session lease))] (finish! host old lease)))
            id (when access (share-screen! room actor :started {:sound (true? sound)}))]
        (if id
          (do (swap! shares assoc id {:room room :actor actor :session session :membership access :until until})
              {:share id})
          {:error :denied}))
      (if-let [lease (held host session actor membership share)]
        (case event
          "heartbeat" (do (swap! shares assoc-in [share :until] until) {:ok true})
          "stop" (do (finish! host share lease) {:ok true})
          {:error :invalid})
        {:error :denied}))))

(defn expire! [{:keys [shares] :as host} active?]
  (doseq [[share {:keys [until] :as lease}] @shares
          :when (or (<= until (System/currentTimeMillis)) (not (active? lease)))]
    (finish! host share lease)))

(defn- film!
  "Take the next piece of a video. Pieces of a part come in order, and one that
   arrives again after a lost answer changes nothing. `age` is for how long the
   part had been recording when its first piece was sent."
  [{:keys [shares add-video!]} share {:keys [room video]} at {:keys [part piece age]} bytes]
  (let [now-part? (= part (:part video)) next-piece (:pieces video)]
    (cond
      (not (and (nat-int? part) (nat-int? piece) (nat-int? age))) {:error :invalid}
      (and now-part? (< piece next-piece)) {:ok true}
      (or (and now-part? (= piece next-piece))
          (and (zero? piece) (> part (:part video -1))))
      (let [start (if now-part? (:start video) (- at (min age 600000)))]
        (try
          (add-video! room share start (not now-part?) bytes)
          (swap! shares update share assoc :until (+ at lease-ms) :video {:part part :pieces (inc piece) :start start})
          {:ok true}
          (catch clojure.lang.ExceptionInfo e {:error (or (:reason (ex-data e)) :unavailable)})))
      :else {:error :gap})))

(defn receive!
  "Take one picture, one piece of video or one stretch of sound of a running share. Call it without
   the lock: turning speech into text takes seconds, and the share may be over
   by then. `authorize` answers the actor of a session that is still signed in."
  [{:keys [fence shares narrate save-picture! add-speech!] :as host} session authorize membership share kind stream & [place]]
  (let [lease #(when-let [actor (authorize session)] (held host session actor membership share))
        at (System/currentTimeMillis)]
    (if-let [{:keys [room]} (locking fence (lease))]
      (case kind
        :picture (let [bytes (.readNBytes ^java.io.InputStream stream 4194305)]
                   (locking fence
                     (if (lease) (do (save-picture! room share at bytes)
                                     (swap! shares assoc-in [share :until] (+ (System/currentTimeMillis) lease-ms))
                                     {:ok true})
                         {:error :denied})))
        :video (let [bytes (.readNBytes ^java.io.InputStream stream 16777217)]
                 (locking fence
                   (if-let [lease (lease)] (film! host share lease at place bytes) {:error :denied})))
        :sound (let [{:keys [text error]} (narrate stream)]
                 (or (when error {:error error})
                     (locking fence
                       (if (lease) (do (add-speech! room share at text) {:ok true}) {:error :denied})))))
      {:error :denied})))
