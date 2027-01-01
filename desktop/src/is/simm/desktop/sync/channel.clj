(ns is.simm.desktop.sync.channel
  "One replaceable wake-up per stream. The durable projection stays with
   the room. Capturing the cursor before reading closes the initial load gap."
  (:require [clojure.string :as str]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.sync.observation :as observation]))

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
  ;; Print each authorized row once for the three overlapping windows.
  (let [text (binding [*print-length* nil *print-level* nil] (mapv pr-str rows))
        prefix-key (binding [*print-length* nil *print-level* nil] (pr-str scope))
        digest #(organization/digest (str prefix-key " " (str/join " " %)))
        head (digest text)
        tail (when (= 50 (count rows)) (digest (subvec text 1)))
        prefix (when (and (seq rows) old (not= head (:all old)))
                 (digest (pop text)))]
    [(cond-> {:all head} tail (assoc :tail tail))
     (cond
       (= head (:all old)) {:retain head}
       (and prefix (= prefix (:all old))) {:retain prefix :append (peek rows)}
       (and prefix (= prefix (:tail old))) {:retain prefix :shift true :append (peek rows)}
       :else rows)]))

(defn- content [fields k value]
  ;; Compare by identity before substituting a shared digest. A different
  ;; projection, even one derived by editing a single field, hashes in full.
  (if (and (identical? value (get fields k)) (get-in fields [:digests k]))
    (get-in fields [:digests k])
    value))

(defn- roster-head [scope {:keys [people members]} [area room k :as path] value]
  (stamp [scope path]
         (case area
           :directory (mapv (fn [{:keys [id] :as row}]
                              (cond-> row
                                (:members row) (update :members #(content (get members id) :directory %))))
                            value)
           :settings (content people :joined value)
           :loaded (if (= k :people)
                     (content people :names value)
                     (content (get members room) :active value)))))

(defn compact
  "Run after rendering and outside the fence. A client hint can only elide
   already authorized data. Omission of a room means removal."
  ([actor previous reply] (compact actor previous reply nil))
  ([actor previous {:keys [directory loaded membership-revision] :as reply} contacts]
   (if-not (and (map? previous) (vector? directory))
     reply
     (let [scope [actor membership-revision]
           base (reduce (fn [result path]
                          (let [head (roster-head scope contacts path (get-in reply path))]
                            (cond-> (assoc-in result (into [:view-heads] path) head)
                              (= head (get-in previous path)) (assoc-in path {:retain head}))))
                        reply (observation/roster-paths reply))]
       (reduce-kv
         (fn [result room {:keys [chat]}]
           (if (vector? chat)
             (let [[basis packet] (chat-change [scope room] (get-in previous [:chats room]) chat)]
               (-> result
                   (assoc-in [:view-heads :chats room] basis)
                   (assoc-in [:loaded room :chat] packet)))
             result))
         base loaded)))))
