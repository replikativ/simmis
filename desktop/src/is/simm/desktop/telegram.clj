(ns is.simm.desktop.telegram
  "Host-only rehearsal of one explicitly paired group. No polling, Telegram
   credentials or provider writes. Events never enter the agent adapter."
  (:require [clojure.string :as str]
            [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.organization :as org]))

(defn rehearsal
  "A synthetic authority supplies the verified bot, group and group admin.
   One receiver owns this selection for its whole lifetime."
  [{:keys [bot chat admin title handle expires now] :as group}]
  (when-not (and (pos-int? bot) (neg-int? chat) (pos-int? admin)
                 (every? #(and (string? %) (<= 1 (count %) 128)) [title handle])
                 (pos-int? expires) (< (now) expires))
    (throw (ex-info "Invalid group" {})))
  (assoc (select-keys group [:bot :chat :admin :title :handle :expires :now])
         :provider "Telegram" :state (atom {:phase :new})))

(defn begin!
  "Pin the owner's current room audience before asking the group admin."
  [{:keys [external organization fence]} owner room]
  (locking fence
    (let [{:keys [state now expires]} external]
      (when (and (= :new (:phase @state)) (< (now) expires))
        (let [challenge (str (random-uuid))]
          (reset! state {:phase :waiting :challenge challenge :until (min expires (+ (now) 120000))
                         :audience (org/room-audience @organization owner room)})
          challenge)))))

(defn confirm-group!
  "Consume the single-use challenge from the simulated admin. Only
   subsequent events on this bot's stream can enter the selection."
  [{:keys [external fence notify!]} bot {:keys [update_id message]}]
  (locking fence
    (let [{:keys [state now chat admin]} external
          {:keys [phase until challenge audience]} @state]
      (when (and (= :waiting phase) (< (now) until) (= bot (:bot external))
                 (= chat (get-in message [:chat :id])) (= admin (get-in message [:from :id]))
                 (contains? #{"group" "supergroup"} (get-in message [:chat :type]))
                 (false? (get-in message [:from :is_bot])) (not (:sender_chat message))
                 (not (:business_connection_id message)) (pos-int? update_id)
                 (= (str "/pair " challenge) (:text message)))
        (reset! state {:phase :matched :audience audience :floor update_id :version (str (random-uuid))})
        (notify!)
        true))))

(defn- accept [binding group update-id msg edit?]
  (let [{:keys [from text message_id date message_thread_id reply_to_message]} msg
        {:keys [rows seen floor]} binding
        index (first (keep-indexed #(when (= message_id (:remote %2)) %1) rows))
        prior (get rows index)
        parent (when (and (= (:chat group) (get-in reply_to_message [:chat :id]))
                          (pos-int? (:message_id reply_to_message)))
                 (:message_id reply_to_message))
        author (str/trim (str (:first_name from) " " (:last_name from)))]
    (when (and (pos-int? update-id) (> update-id floor) (not (seen update-id)) (< (count seen) 500)
               (pos-int? message_id) (pos-int? date) (pos-int? (:id from)) (false? (:is_bot from))
               (not= (:bot group) (:id from)) (not (:sender_chat msg)) (not (:business_connection_id msg))
               (contains? #{"group" "supergroup"} (get-in msg [:chat :type]))
               (string? text) (not (str/blank? text)) (<= (count text) 4096) (<= 1 (count author) 256)
               (or (nil? message_thread_id) (pos-int? message_thread_id))
               (if edit?
                 (and prior (= (:sender prior) (:id from)) (> update-id (:update prior))
                      (= message_thread_id (:thread prior)))
                 (and (nil? prior) (< (count rows) source/capacity))))
      (let [topic (when message_thread_id
                    (or (some #(when (= message_thread_id (:thread %)) (:topic %)) rows)
                        (str (random-uuid))))
            row (if prior
                  (assoc prior :text text :edited? true :update update-id)
                  {:id (str (random-uuid)) :remote message_id :sender (:id from) :update update-id
                   :author author :text text :thread message_thread_id :topic topic
                   :parent parent :time (* 1000 date)})]
        (-> binding (update :seen conj update-id)
            (assoc :rows (assoc rows (or index (count rows)) row)))))))

(defn receive!
  "Feed an authenticated Bot API update through its one group binding.
   Replays, unknown edits, bots and unrelated chats are inert."
  [{:keys [external fence notify!] :as host} bot {:keys [update_id message edited_message my_chat_member]}]
  (locking fence
    (let [{:keys [chat state]} external
          owner (get-in @state [:audience :owner])
          msg (or message edited_message)]
      (when (= bot (:bot external))
        (cond
          (or (= chat (get-in my_chat_member [:chat :id]))
              (and (= chat (get-in msg [:chat :id])) (:migrate_to_chat_id msg)))
          (source/withdraw! host)
          (and (= chat (get-in msg [:chat :id])) (not (and message edited_message)))
          (when-let [binding (source/admitted host owner)]
            (when-let [next-state (accept binding external update_id msg (some? edited_message))]
              (reset! state next-state)
              (notify!)
              true)))))))
