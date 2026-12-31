(ns is.simm.desktop.sync.channel
  "One replaceable wake-up per stream. The durable projection stays with
   the room. Capturing the cursor before reading closes the initial load gap."
  (:require [is.simm.desktop.organization :as organization]))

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

(defn- stamp [scope value]
  (binding [*print-length* nil *print-level* nil]
    (organization/digest (pr-str [scope value]))))

(defn- chat-change [scope old rows]
  ;; Compare the actual authorized projection, including edits, rights,
  ;; names, thread counts and Run summaries. No ordering of DB hashes.
  (let [head (stamp scope rows)
        tail (when (= 50 (count rows)) (stamp scope (subvec rows 1)))
        prefix (when (and (seq rows) old (not= head (:all old)))
                 (stamp scope (pop rows)))]
    [(cond-> {:all head} tail (assoc :tail tail))
     (cond
       (= head (:all old)) {:retain head}
       (and prefix (= prefix (:all old))) {:retain prefix :append (peek rows)}
       (and prefix (= prefix (:tail old))) {:retain prefix :shift true :append (peek rows)}
       :else rows)]))

(defn compact
  "Run after rendering and outside the fence. A client hint can only elide
   already authorized data. Omission of a room means removal."
  [actor previous {:keys [directory loaded membership-revision] :as reply}]
  (if-not (and (map? previous) (vector? directory))
    reply
    (let [scope [actor membership-revision]
          head (stamp scope directory)
          base (assoc reply :view-heads {:directory head}
                      :directory (if (= head (:directory previous)) {:retain head} directory))]
      (reduce-kv
        (fn [result room {:keys [chat]}]
          (if (vector? chat)
            (let [[basis packet] (chat-change [scope room] (get-in previous [:chats room]) chat)]
              (-> result
                  (assoc-in [:view-heads :chats room] basis)
                  (assoc-in [:loaded room :chat] packet)))
            result))
        base loaded))))
