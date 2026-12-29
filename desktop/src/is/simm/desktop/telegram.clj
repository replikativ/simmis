(ns is.simm.desktop.telegram
  "One paired group. No credential, delivery or agent adapter here."
  (:require [clojure.string :as str]
            [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.telegram-ask :as ask]))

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
                 (and prior (= (:sender prior) (:id from)) (or (:managed? group) (> update-id (:update prior)))
                      (= message_thread_id (:thread prior)))
                 (and (nil? prior) (or (:keep? binding) (< (count rows) source/capacity)))))
      (let [topic (when message_thread_id
                    (or (some #(when (= message_thread_id (:thread %)) (:topic %)) rows)
                        (str (random-uuid))))
            row (if prior
                  (assoc prior :text text :edited? true :update update-id)
                  {:id (str (random-uuid)) :remote message_id :sender (:id from) :update update-id
                   :author author :text text :thread message_thread_id :topic topic
                   :forum-topic? (and (some? message_thread_id) (true? (:is_topic_message msg)))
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

(defn- direct-human? [msg]
  (and (pos-int? (get-in msg [:from :id]))
       (false? (get-in msg [:from :is_bot]))
       (not-any? msg [:sender_chat :forward_origin :via_bot :business_connection_id :is_automatic_forward])
       (#{"group" "supergroup"} (get-in msg [:chat :type]))))

(defn- mirror [{:keys [share-code rows members voice? assistant? keep?] :as s} group id msg edit?]
  (when (direct-human? msg)
    (let [sender (get-in msg [:from :id])
          text (:text msg)
          command #(str "/" % (:handle group) " " share-code)
          draft (str (command "draft") " ")
          suggest? (and assistant? (string? text) (str/starts-with? text draft))
          now ((:now group))]
      (cond
        (= text (str "/forget" (:handle group)))
        (-> s (update :members disj sender) (update :speakers disj sender)
            (assoc :rows (filterv #(not= (:sender %) sender) rows))
            (dissoc :draft))

        (and (not edit?) (= text (command "join")) (< (count members) 200))
        (update s :members conj sender)

        (not (contains? members sender)) nil

        (and (not edit?) voice? (= text (command "voice")))
        (update s :speakers (fnil conj #{}) sender)

        (and (string? text) (str/starts-with? text "/") (not suggest?))
        (when edit?
          (-> s (update :rows #(filterv (fn [row] (not= (:remote row) (:message_id msg))) %))
              (dissoc :draft)))

        :else
        (let [candidate (cond-> msg suggest? (assoc :text (subs text (count draft))))
              window (if (and (not keep?) (not edit?) (>= (count rows) source/capacity))
                       (assoc s :rows (vec (rest rows))) s)]
          (when-let [accepted (accept (assoc window :seen #{} :floor 0) group id candidate edit?)]
            (-> accepted
                (update :rows (fn [items]
                                (mapv #(if (= (:remote %) (:message_id msg))
                                         (assoc % :reply (some (fn [row] (when (and (:parent %) (= (:parent %) (:remote row))) (:id row))) items)
                                                  :suggest? (boolean suggest?) :voice? (boolean (:voice msg))
                                                  :received (or (:received %) now)) %) items)))
                (cond-> (and edit? (some #(and (= (:id %) (get-in s [:draft :reply]))
                                                (= (:remote %) (:message_id msg))) rows)) (dissoc :draft)))))))))

(defn- mirrored
  "What a standing group keeps, and what it asks the agent of the room."
  [s group id msg edit?]
  (when (direct-human? msg)
    (let [asked (ask/heard s group msg edit?)]
      (or (mirror (or asked s) group id msg edit?) asked))))

(defn- edited-page
  "An edit of a message that lies in a page. The page is written before the update counts as received."
  [{:keys [read-page write-page!]} {:keys [pages rows] :as s} group id {:keys [message_id] :as msg}]
  (when (and (int? message_id) (not-any? #(= message_id (:remote %)) rows))
    ;; Ranges can overlap, since what Simmis sends is numbered before what is still to be received.
    (when-let [n (first (for [[i {:keys [from to]}] (map-indexed vector pages)
                              :when (and from (<= from message_id to)
                                         (some #(= message_id (:remote %)) (read-page (inc i))))]
                          (inc i)))]
      (when-let [changed (mirrored (assoc s :rows (read-page n)) group id msg true)]
        (write-page! n (:rows changed))
        s))))

(defn- kept!
  "The same rules as for a mirror, over all that is kept."
  [external {:keys [pages members] :as s} group id msg edit?]
  (let [sender (get-in msg [:from :id])
        forget? (and (direct-human? msg) (= (:text msg) (str "/forget" (:handle group))))]
    (when forget? (source/forget-in-pages! external s sender))
    (if (and edit? (not forget?) (seq pages) (contains? members sender)
             (not-any? #(= (:message_id msg) (:remote %)) (:rows s)))
      (edited-page external s group id msg)
      (some->> (mirrored s group id msg edit?) (source/retain external)))))

(defn erase-person!
  "The owner removes everything of the author of one message, as if that person had asked the bot."
  [{:keys [external notify!]} {:keys [rows pages members speakers] :as s} {:keys [message page]}]
  (let [row (some #(when (= message (:id %)) %)
                  (if (and (int? page) (<= 1 page (count pages))) ((:read-page external) page) rows))]
    (if-let [sender (:sender row)]
      (do (source/forget-in-pages! external s sender)
          (source/publish! external (-> s (dissoc :draft)
                                        (assoc :rows (filterv #(not= sender (:sender %)) rows)
                                               :members (disj members sender)
                                               :links (dissoc (:links s) sender)
                                               :asks (filterv #(not= sender (:sender %)) (:asks s))
                                               :speakers (disj (or speakers #{}) sender))))
          (notify!)
          {:changed true})
      {:error :changed})))

(defn- moved
  "A group that becomes a supergroup gets a new ID, and its messages are counted from one again."
  [s chat]
  (-> s (assoc :chat chat)
      (update :rows (partial mapv #(-> % (dissoc :remote :parent :thread) (assoc :moved? true))))
      (update :pages (partial mapv (constantly {})))
      (update :asks (partial mapv #(dissoc % :message :thread)))
      (dissoc :draft :answer-ids)))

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

(defn- newer? [id {:keys [floor last-update]} now]
  (or (and floor (> id floor))
      (and last-update (> (- (now) last-update) 604800000))))

(defn- with-transcript [{:keys [external fence] :as host} bot {:keys [message update_id] :as u}]
  ;; One receiver, in order. Never do I/O under the admission lock.
  (if-let [token
           (when (and (:managed? external) (:voice message) (pos-int? update_id) (direct-human? message))
             (locking fence
               (let [{:keys [chat voice? speakers token] :as binding} (source/admitted host (:owner external))]
                 (when (and voice? (source/receiving? host) (= bot (:bot external)) (= chat (get-in message [:chat :id]))
                            (contains? speakers (get-in message [:from :id])) (newer? update_id binding (:now external)))
                   token))))]
    (if-let [text (voice-text host token message)] (assoc-in u [:message :text] text) u)
    u))

(defn receive!
  "A single authenticated stream. After a quiet week Telegram can reset the
   sequence. Retained rows have already aged out before accepting a lower ID."
  [{:keys [external fence notify!] :as host} bot update]
  (let [{:keys [update_id message edited_message my_chat_member]} (with-transcript host bot update)]
    (locking fence
      (let [{:keys [state live? managed? now]} external
            {:keys [audience]} @state
            chat (or (:chat @state) (:chat external))
            msg (or message edited_message)]
        (when (and (= bot (:bot external)) chat (pos-int? update_id)
                   (source/receiving? host)
                   (or (not live?) (newer? update_id @state now)))
          (cond
            (and (:keep? @state) (= chat (get-in my_chat_member [:chat :id])))
            (when-not (= "member" (get-in my_chat_member [:new_chat_member :status]))
              (source/pause! host {:reason :removed :received update_id}))
            (and (:keep? @state) (= chat (get-in msg [:chat :id])) (:migrate_to_chat_id msg))
            (when (neg-int? (:migrate_to_chat_id msg))
              (source/publish! external (assoc (moved @state (:migrate_to_chat_id msg)) :floor update_id :last-update (now)))
              (notify!)
              true)
            (or (= chat (get-in my_chat_member [:chat :id]))
                (and (= chat (get-in msg [:chat :id])) (:migrate_to_chat_id msg)))
            (source/withdraw! host)
            (and (= chat (get-in msg [:chat :id])) (not (and message edited_message)))
            (when-let [binding (source/admitted host (:owner audience))]
              (let [apply-message (cond (:keep? binding) (partial kept! external) managed? mirrored live? directed :else accept)]
                (when-let [next-state (apply-message binding (assoc external :chat chat) update_id msg (some? edited_message))]
                  (if (and live? (not managed?) (>= (count (:seen next-state)) 500))
                    (source/withdraw! host)
                    (source/publish! external (cond-> next-state live? (assoc :floor update_id)
                                                                   managed? (assoc :last-update (now)))))
                  (notify!)
                  true)))))))))
