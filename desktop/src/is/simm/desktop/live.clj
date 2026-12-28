(ns is.simm.desktop.live
  "Experiment. The connection of a viewer to a shared world, over Kabel.

   A viewer has one topic, named by a ticket that only they get. Frames come
   down on it and what they do goes up on it, each way in order. A slow viewer
   skips frames and never delays others. The JDK's server speaks no WebSocket,
   so this listens on a port of its own, on this computer only. Behind a proxy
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
  "Listen. `address` is for browsers, by default the port on the page's host.
   `simulations` is the `worlds/service` to show."
  [port address simulations]
  (let [url (str "ws://127.0.0.1:" port "/")
        id (random-uuid)
        peer (peer/server-peer S (http-kit/create-http-kit-handler! S url id (atom {}) (atom {})
                                                                    {:server-opts {:ip "127.0.0.1"}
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
  "Follow a viewer until they go or lose access. Checks who they are, and picks
   up changed rules, every two seconds. Delivers `there` once they first came in."
  [{:keys [peer topics stopping] :as live} ticket there key {:keys [viewer actor source]}]
  (let [send! (fn [ids frame]
                (let [text (json/write-value-as-string frame)]
                  (doseq [id ids :let [topic (get @topics [key id])] :when (and topic (not (realized? stopping)))]
                    (pubsub/publish! peer topic text))))
        connected? #(and (not (realized? stopping)) (seq (pubsub/get-subscribers peer ticket)))]
    (Thread/startVirtualThread
     (fn []
       (try
         (loop [round 0 met? false tried nil failure nil]
           (let [met? (or met? (boolean (connected?)))]
             (when (and (not (realized? stopping)) (= ticket (get @topics [key viewer])) (if met? (connected?) (< round 40)))
               (let [check? (zero? (mod round 8))
                     {:keys [text person]} (if check? (source) {:text tried})]
                 (if-not text
                   (send! [viewer] {:failure "This world is not available to you any more."})
                   (let [failure (if (= text tried)
                                   failure
                                   (try (worlds/join! live key text viewer {:actor actor :name person} send!) nil
                                        (catch Throwable e
                                          (worlds/leave! live key viewer)
                                          (or (ex-message e) "The rules failed"))))]
                     (deliver there true)
                     (when failure (send! [viewer] {:failure failure}))
                     (deref stopping 250 nil)
                     (recur (inc round) met? text failure)))))))
         (finally
           (deliver there true)
           (locking topics
             (when (= ticket (get @topics [key viewer]))
               (swap! topics dissoc [key viewer])
               (worlds/leave! live key viewer)))
           ;; Let the last frame out.
           (when-not (deref stopping 1000 nil)
             (pubsub/unregister-topic! peer ticket))))))))

(defn ticket!
  "Start to follow a viewer, who has ten seconds to connect. The id of a viewer
   is known to the others, so nobody can take over that of somebody else.
   `source` gives the text of the rules and the name of the reader, or nil when
   they may not read it now."
  [{:keys [peer worlds topics address stopping] :as live} key {:keys [viewer actor] :as watching}]
  (locking topics
    (when (and (not (realized? stopping)) (= actor (get-in @worlds [key :viewers viewer :actor] actor)))
      (let [ticket (random-uuid)
            there (promise)]
        ;; What a viewer does while the simulation still opens waits for it.
        (pubsub/register-topic! peer ticket {:strategy (acts #(and (realized? there) (worlds/act! live key viewer %)))
                                             :live-overflow :latest
                                             :max-queued-publishes 1
                                             :live-window 2})
        (swap! topics assoc [key viewer] ticket)
        (attend! live ticket there key watching)
        {:ticket ticket :address address}))))
