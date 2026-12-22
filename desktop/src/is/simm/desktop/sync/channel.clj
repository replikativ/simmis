(ns is.simm.desktop.sync.channel
  "One replaceable wake-up per stream. The durable projection stays with
   the room. Capturing the cursor before reading closes the initial load gap.")

(defn- wakeup [] {:cursor (str (random-uuid)) :changed (promise)})

(defn stream [] (atom (wakeup)))

(defn invalidate! [stream]
  (let [[prior _] (reset-vals! stream (wakeup))]
    (deliver (:changed prior) true)))

(defn observe! [stream cursor timeout-ms read-view]
  (let [{:keys [changed] :as previous} @stream]
    (when (= cursor (:cursor previous))
      (deref changed timeout-ms false))
    ;; A supervisor may stop without appending another event. Reconcile its
    ;; status on timeout as well as after a signal notification.
    (let [next-cursor (:cursor @stream)]
      (assoc (read-view) :cursor next-cursor))))
