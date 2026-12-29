(ns is.simm.desktop.telegram
  "What the bot of one room hears in its Telegram group. Everybody's messages are shown in the room.
   Those of a person who linked their account are said there by that person, see `telegram-bridge`.
   The others stay here, and no assistant is given them."
  (:require [clojure.string :as str]
            [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.telegram-bridge :as bridge]))

(defn pair-request?
  "The challenge, as Telegram posts it for whoever adds the bot with the link, or as somebody pastes it."
  [{:keys [challenge phase handle]} {:keys [update_id message]}]
  (and (= :waiting phase) (pos-int? update_id)
       (neg-int? (get-in message [:chat :id])) (pos-int? (get-in message [:from :id]))
       (contains? #{"group" "supergroup"} (get-in message [:chat :type]))
       (= (str "/start" handle " " challenge) (some-> (:text message) str/trim))))

(defn confirm-group!
  "Consume the challenge after the host has verified the numeric administrator."
  [{:keys [external fence notify!] :as host} {:keys [update_id message] :as update}]
  (locking fence
    (let [{:keys [state now]} external
          pending @state]
      (when (and (pair-request? pending update) (source/current? host pending))
        (reset! state (merge (dissoc pending :challenge :problem)
                             {:phase :matched :floor update_id :version (str (random-uuid))
                              :chat (get-in message [:chat :id]) :admin (get-in message [:from :id])
                              :title (get-in message [:chat :title]) :until (+ (now) 600000)}))
        (notify!)
        true))))

(defn- human? [msg]
  (and (pos-int? (get-in msg [:from :id])) (false? (get-in msg [:from :is_bot]))
       (not-any? msg [:sender_chat :via_bot :business_connection_id :is_automatic_forward])))

(defn- group? [msg] (contains? #{"group" "supergroup"} (get-in msg [:chat :type])))

(defn- words
  "The text of a message. What Simmis cannot show is named, so that nobody misses it."
  [{:keys [text caption forward_origin] :as msg}]
  (let [kind (some (fn [[k label]] (when (get msg k) label))
                   [[:photo "Picture"] [:video "Video"] [:voice "Voice message"] [:audio "Audio"] [:document "File"]
                    [:sticker "Sticker"] [:video_note "Video message"] [:location "Location"] [:contact "Contact"] [:poll "Poll"]])
        said (or text (when kind (str/trim (str "[" kind " in Telegram] " caption))))]
    (when-not (str/blank? said) (cond->> said forward_origin (str "Forwarded: ")))))

(defn- row [{:keys [rows]} id {:keys [from message_id date message_thread_id is_topic_message reply_to_message] :as msg} text now]
  {:id (str (random-uuid)) :remote message_id :sender (:id from) :update id
   :author (str/trim (str (:first_name from) " " (:last_name from))) :text text
   :thread (when (true? is_topic_message) message_thread_id)
   :reply (when-let [parent (:message_id reply_to_message)] (some #(when (= parent (:remote %)) (:id %)) rows))
   :voice? (boolean (:voice msg)) :time (* 1000 date) :received now})

(defn- shown
  "A message of somebody whose account is not linked, or a new version of one."
  [{:keys [rows] :as s} id {:keys [message_id from] :as msg} text now edit?]
  (let [at (first (keep-indexed #(when (= message_id (:remote %2)) %1) rows))]
    (cond
      (nil? at) (when-not edit? (update s :rows (fnil conj []) (row s id msg text now)))
      (and edit? (= (:id from) (:sender (rows at)))) (update-in s [:rows at] assoc :text text :edited? true :update id))))

(defn- edited-page
  "An edit of a message that lies in a page. The page is written before the update counts as received."
  [{:keys [read-page write-page!]} {:keys [pages rows] :as s} id {:keys [message_id] :as msg} text]
  (when (not-any? #(= message_id (:remote %)) rows)
    (when-let [n (first (for [[i {:keys [from to]}] (map-indexed vector pages)
                              :when (and from (<= from message_id to)
                                         (some #(= message_id (:remote %)) (read-page (inc i))))]
                          (inc i)))]
      (when-let [changed (shown {:rows (vec (read-page n))} id msg text nil true)]
        (write-page! n (:rows changed))
        s))))

(defn- without
  "The state without the messages of one sender, who is left out from now on."
  [external s sender]
  (source/forget-in-pages! external s sender)
  (-> (bridge/unlinked s sender)
      (update :rows (partial filterv #(not= sender (:sender %))))
      (update :out (fnil conj #{}) sender)))

(defn erase-person!
  "The owner removes everything of the author of one message, as if that person had asked the bot."
  [{:keys [external notify!]} {:keys [rows pages] :as s} {:keys [message page]}]
  (let [found (some #(when (= message (:id %)) %)
                    (if (and (int? page) (<= 1 page (count pages))) ((:read-page external) page) rows))]
    (if-let [sender (:sender found)]
      (do (source/publish! external (without external s sender))
          (notify!)
          {:changed true})
      {:error :changed})))

(defn- moved
  "A group that becomes a supergroup gets a new ID, and its messages are counted from one again."
  [s chat]
  (-> (bridge/moved s)
      (assoc :chat chat)
      (update :rows (partial mapv #(dissoc % :remote :thread)))
      (update :pages (partial mapv (constantly {})))))

(defn- heard
  "The state after one message of a person in the group, or nil if nothing changes."
  [external {:keys [out handle] :as s} id msg edit?]
  (let [sender (get-in msg [:from :id]) command (some-> (:text msg) str/trim)
        text (words msg) now ((:now external))]
    (cond
      (= command (str "/forget" handle)) (without external s sender)
      (= command (str "/join" handle)) (when (contains? out sender) (update s :out disj sender))
      (or (contains? out sender) (nil? text) (and command (str/starts-with? command "/"))) nil
      ;; Forwarded words are somebody else's, who linked nothing.
      (and (not edit?) (bridge/linked? s sender) (not (:forward_origin msg))) (bridge/received s msg text false)
      ;; A message stays where it was when its author has linked an account since.
      edit? (or (shown s id msg text now true) (edited-page external s id msg text)
                (when (bridge/linked? s sender) (bridge/received s msg text true)))
      :else (some-> (shown s id msg text now false)
                    (bridge/unknown-asker msg)
                    (->> (source/retain external))))))

(defn- voice-text [host token message]
  (let [{:keys [file_size duration file_id]} (:voice message)]
    (when (and (pos-int? file_size) (<= file_size 4194304)
               (pos-int? duration) (<= duration 120) (string? file_id))
      (try
        (when-let [audio ((:telegram-audio host) token file_id)]
          (let [{:keys [chunks]} ((:transcribe-file host) audio)
                text (str/join " " (map :text chunks))]
            (when (and (not (str/blank? text)) (<= (count text) 4096)) text)))
        (catch Exception _ nil)))))

(defn- with-transcript [{:keys [external fence] :as host} {:keys [message] :as u}]
  ;; One receiver, in order. Never do I/O under the admission lock.
  (if-let [token (when (and (:voice message) (human? message))
                   (locking fence
                     (let [{:keys [chat voice? out token]} @(:state external)]
                       (when (and voice? (source/receiving? host) (= chat (get-in message [:chat :id]))
                                  (not (contains? out (get-in message [:from :id]))))
                         token))))]
    (if-let [text (voice-text host token message)] (assoc-in u [:message :text] text) u)
    u))

(defn- newer? [id {:keys [floor last-update]} now]
  ;; After a quiet week Telegram can reset the sequence.
  (or (nil? floor) (> id floor) (and last-update (> (- now last-update) 604800000))))

(defn receive!
  "One update, in order. It counts as received once what follows from it is stored."
  [{:keys [external fence notify!] :as host} update]
  (let [{:keys [update_id message edited_message my_chat_member]} (with-transcript host update)]
    (locking fence
      (let [{:keys [state now]} external
            {:keys [chat] :as s} @state
            msg (or message edited_message)
            here? (= chat (get-in msg [:chat :id]))]
        (when (and chat (pos-int? update_id) (source/receiving? host) (newer? update_id s (now)))
          (if (= chat (get-in my_chat_member [:chat :id]))
            (when-not (#{"member" "administrator"} (get-in my_chat_member [:new_chat_member :status]))
              (source/pause! host {:reason :removed :received update_id}))
            (when-let [next-state
                       (cond
                         (and here? (neg-int? (:migrate_to_chat_id msg))) (moved s (:migrate_to_chat_id msg))
                         (not (and msg (human? msg) (pos-int? (:message_id msg)) (pos-int? (:date msg)))) nil
                         (and here? (group? msg)) (when (source/admitted host (get-in s [:audience :owner]))
                                                    (heard external s update_id msg (some? edited_message)))
                         (and message (= "private" (get-in msg [:chat :type]))) (bridge/link-requested s msg (now)))]
              (source/publish! external (assoc next-state :floor update_id :last-update (now)))
              (notify!)
              true)))))))
