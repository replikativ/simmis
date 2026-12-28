(ns is.simm.desktop.live
  "Experiment. The connection of a viewer to a shared world, over Kabel.

   A viewer has one topic, named by a ticket that only they get. Frames come
   down on it and what they do goes up on it, each way in order. A slow viewer
   skips frames and never delays others. The JDK's server speaks no WebSocket,
   so this listens on a port of its own. Behind a proxy
   `SIMMIS_LIVE_URL` says where browsers find it."
  (:require [clojure.core.async :as async]
            [is.simm.desktop.worlds :as worlds]
            [jsonista.core :as json]
            [kabel.http-kit :as http-kit]
            [kabel.middleware.cbor :refer [cbor]]
            [kabel.peer :as peer]
            [kabel.pubsub :as pubsub]
            [kabel.pubsub.protocol :as proto]
            [superv.async :refer [<?? S]]))

(def ^:private mapper (json/object-mapper {:decode-key-fn keyword}))

(defn open!
  "Listen on the interface with the address `listen`. `address` is for browsers, by default the port on the page's host.
   `simulations` is the `worlds/service` to show."
  [listen port address simulations]
  (let [url (str "ws://127.0.0.1:" port "/")
        id (random-uuid)
        peer (peer/server-peer S (http-kit/create-http-kit-handler! S url id (atom {}) (atom {})
                                                                    {:server-opts {:ip listen}
                                                                     :max-frame-bytes 5242880})
                               id (pubsub/make-pubsub-peer-middleware {}) cbor)]
    (<?? S (peer/start peer))
    (assoc simulations :peer peer :address (or address port) :topics (atom {}) :stopping (promise))))

(defn close! [{:keys [peer topics stopping]}]
  ;; Keep ownership until each attendance loop has left its world, including
  ;; one in the middle of opening a saved copy. The service can outlive us.
  (when (locking topics
          (when-not (realized? stopping) (deliver stopping true)))
    (<?? S (peer/stop peer))))

(defn- done [result] (doto (async/chan 1) (async/put! result) async/close!))

(defn- acts [act!]
  (reify proto/PSyncStrategy
    (-init-client-state [_] (done {}))
    ;; Nothing to catch up with, the next frame is complete.
    (-handshake-items [_ _] (doto (async/chan) async/close!))
    (-apply-handshake-item [_ _] (done {:ok true}))
    (-apply-publish [_ text]
      (let [act (try (when (and (string? text) (<= (count text) 4096))
                       (update (json/read-value text mapper) :op keyword))
                     (catch Exception _ nil))]
        (async/go
          (if (map? act)
            ;; Until this is taken nothing after it is, so the viewer waits
            ;; and nothing gets lost.
            (loop [] (if (act! act) {:ok true} (do (async/<! (async/timeout 20)) (recur))))
            {:error (ex-info "Not an act" {:type ::invalid})}))))))

(defn- attend!
  "Wait for the actual subscription, then check the source every two seconds.
   Only a connected viewer makes the simulation move."
  [{:keys [peer topics stopping] :as live} key viewer source {:keys [ticket actor ready gate over?]}]
  (let [current? #(and (not (realized? stopping)) (= ticket (:ticket (get @topics [key viewer]))))
        connected? #(and (current?) (seq (pubsub/get-subscribers peer ticket)))
        send! (fn [ids frame]
                (let [text (json/write-value-as-string frame)]
                  (doseq [id ids :let [topic (get @topics [key id])]
                          :when (and topic (realized? (:ready topic)) (not (realized? stopping)))]
                    (locking (:over? topic)
                      (when-not @(:over? topic) (pubsub/publish! peer (:ticket topic) text))))))
        problem! #(pubsub/publish! peer ticket (json/write-value-as-string {:failure %}))
        ;; Only the newest message waits for a viewer, and the simulation still
        ;; runs. A frame after the last word would replace it.
        end! #(locking over? (reset! over? true) (problem! %))]
    (Thread/startVirtualThread
     (fn []
       (try
         (loop [left 200]
           (when (and (current?) (not (connected?)) (pos? left))
             (deref stopping 50 nil)
             (recur (dec left))))
         (loop [round 0 tried nil failure nil]
           (when (connected?)
             (let [{:keys [text person]} (if (zero? (mod round 8)) (source) {:text tried})]
               (if-not text
                 (end! "This world is not available to you any more.")
                 (let [failure (if (= text tried)
                                 failure
                                 ;; A slow read may have outlived this connection. Serialize
                                 ;; joins of this viewer only, never the repository reads.
                                 (locking gate
                                   (when (connected?)
                                     (try (worlds/join! live key text viewer {:actor actor :name person} send!) nil
                                          (catch Throwable e
                                            (worlds/leave! live key viewer)
                                            (or (ex-message e) "The rules failed"))
                                          (finally (deliver ready true))))))]
                   (when failure (problem! failure))
                   (deref stopping 250 nil)
                   (recur (inc round) text failure))))))
         (finally
           (locking gate
             (locking topics
               (let [current (get @topics [key viewer])
                     last? (= ticket (:ticket current))]
                 ;; A replacement can still be waiting for its socket. Only
                 ;; a completed join takes over the existing viewer.
                 (when (and (identical? gate (:gate current))
                            (or last? (not (realized? (:ready current)))))
                   (worlds/leave! live key viewer))
                 (when last? (swap! topics dissoc [key viewer])))))
           ;; Let the last frame out.
           (when-not (deref stopping 1000 nil)
             (pubsub/unregister-topic! peer ticket))))))))

(defn ticket!
  "Reserve a viewer for ten seconds. Reconnecting replaces that actor's
   earlier ticket, including any actions still waiting for a tick.
   `source` gives the rules and the name of the reader, or nil after revocation."
  [{:keys [peer worlds topics address stopping] :as live} key {:keys [viewer actor source]}]
  (locking topics
    (let [prior (get @topics [key viewer])]
      (when (and (not (realized? stopping))
                 (= actor (:actor prior actor) (get-in @worlds [key :viewers viewer :actor] actor)))
        (let [ticket (random-uuid)
              ready (promise)
              topic {:ticket ticket :actor actor :ready ready :over? (atom false) :gate (or (:gate prior) (Object.))}
              act! (fn [act]
                     ;; Check ownership on every retry. Consume an obsolete message
                     ;; without ever applying it to the replacement viewer.
                     (locking topics
                       (or (realized? stopping)
                           (not= ticket (:ticket (get @topics [key viewer])))
                           (and (realized? ready) (worlds/act! live key viewer act)))))]
          (pubsub/register-topic! peer ticket {:strategy (acts act!)
                                               :live-overflow :latest
                                               :max-queued-publishes 1
                                               :live-window 2})
          (swap! topics assoc [key viewer] topic)
          (attend! live key viewer source topic)
          {:ticket ticket :address address})))))
