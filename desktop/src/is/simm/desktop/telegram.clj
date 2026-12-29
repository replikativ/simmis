(ns is.simm.desktop.telegram
  "One paired group. No credential, delivery or agent adapter here."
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

(defn pair-request? [{:keys [challenge phase]} {:keys [update_id message]} handle]
  (and (= :waiting phase) (pos-int? update_id)
       (neg-int? (get-in message [:chat :id])) (pos-int? (get-in message [:from :id]))
       (contains? #{"group" "supergroup"} (get-in message [:chat :type]))
       (false? (get-in message [:from :is_bot])) (not (:sender_chat message))
       (not (:forward_origin message)) (not (:via_bot message)) (not (:business_connection_id message))
       (= (str "/pair" handle " " challenge) (:text message))))

(defn confirm-group!
  "Consume the challenge after the host has verified the numeric administrator."
  [{:keys [external fence notify!] :as host} bot {:keys [update_id message] :as update}]
  (locking fence
    (let [{:keys [state now chat admin live? handle]} external
          pending @state]
      (when (and (= bot (:bot external))
                 (= chat (get-in message [:chat :id])) (= admin (get-in message [:from :id]))
                 (pair-request? pending update (when live? handle))
                 (source/current? host pending))
        (reset! state (merge (dissoc pending :challenge :until)
                             {:phase :matched :floor update_id :version (str (random-uuid))}
                             (when live? {:chat chat :admin admin :title (get-in message [:chat :title])
                                          :until (+ (now) 180000)})))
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

(defn- directed [binding group update-id msg edit?]
  ;; The code only exists after approval. Telegram can also deliver queued,
  ;; ordinary or forwarded text. Never import those, even as a quoted parent.
  (let [prefix (str "/share" (:handle group) " " (:share-code binding) " ")
        sender (get-in msg [:from :id])
        text (:text msg)
        forget? (= text (str "/forget" (:handle group)))
        shared? (and (not (:forward_origin msg)) (not (:via_bot msg)) (string? text) (str/starts-with? text prefix)
                     (not (str/blank? (subs text (count prefix)))))]
    (cond
      shared? (accept binding group update-id (assoc msg :text (subs text (count prefix))) edit?)
      (or forget? edit?)
      (let [rows (filterv #(not (and (= sender (:sender %))
                                     (or forget? (= (:message_id msg) (:remote %))))) (:rows binding))]
        (when (not= rows (:rows binding))
          (assoc binding :rows rows)))
      :else nil)))

(defn receive!
  "Handle one update on the authenticated stream. The live receiver owns the
   stream for less than a week and accepts only increasing update IDs."
  [{:keys [external fence notify!] :as host} bot {:keys [update_id message edited_message my_chat_member]}]
  (locking fence
    (let [{:keys [state live?]} external
          {:keys [audience floor]} @state
          chat (or (:chat @state) (:chat external))
          msg (or message edited_message)]
      (when (and (= bot (:bot external)) chat (pos-int? update_id)
                 (or (not live?) (and floor (> update_id floor))))
        (cond
          (or (= chat (get-in my_chat_member [:chat :id]))
              (and (= chat (get-in msg [:chat :id])) (:migrate_to_chat_id msg)))
          (source/withdraw! host)
          (and (= chat (get-in msg [:chat :id])) (not (and message edited_message)))
          (when-let [binding (source/admitted host (:owner audience))]
            (let [apply-message (if live? directed accept)]
              (when-let [next-state (apply-message binding (assoc external :chat chat) update_id msg (some? edited_message))]
                (if (and live? (>= (count (:seen next-state)) 500))
                  (source/withdraw! host)
                  (reset! state (cond-> next-state live? (assoc :floor update_id))))
                (notify!)
                true))))))))
