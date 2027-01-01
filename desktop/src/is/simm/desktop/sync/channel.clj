(ns is.simm.desktop.sync.channel
  "One replaceable wake-up per stream. The durable projection stays with
   the room. Capturing the cursor before reading closes the initial load gap."
  (:require [is.simm.desktop.organization :as organization]))

(defn- wakeup [] {:cursor (str (random-uuid)) :changed (promise)})

(defn stream [] (atom (wakeup)))

(defn invalidate!
  "Only a plain append can name a room. A nil reason means reconcile
   everything. Never link the old wake to the next promise."
  ([stream] (invalidate! stream nil))
  ([stream room]
   (let [next (wakeup)
         prior (first (reset-vals! stream next))]
     (deliver (:changed prior) [(:cursor next) room]))))

(defn cursor!
  "An already waiting reader may skip a known unrelated append. A lost
   successor, broad wake or timeout always reconciles. Keep one deadline
   even during a continuous sequence of unrelated posts."
  [stream cursor timeout-ms interested?]
  (let [until (+ (System/nanoTime) (* 1000000 timeout-ms))]
    (loop [expected cursor]
      (let [{:keys [cursor changed]} @stream
            ms (quot (- until (System/nanoTime)) 1000000)]
        (if (and (= cursor expected) (pos? ms))
          (let [[next room] (deref changed ms nil)]
            (if (and room (not (interested? room)))
              (recur next)
              (:cursor @stream)))
          cursor)))))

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
