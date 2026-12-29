(ns is.simm.desktop.telegram-bridge
  "The main conversation of a room and its Telegram group are one. What is said aloud in the room is
   sent to the group. What somebody with a linked account writes in the group is said by them in the
   room, with their own rights. Each step is recorded before it happens, so nothing is sent twice."
  (:require [clojure.string :as str]
            [dvergr.channels.telegram :as bot]
            [hasch.core :as hasch]
            [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as org]))

(def ^:private code-lasts 600000)
(def ^:private waits-for-room 600000)
(def ^:private remembered "How many messages can still be corrected or answered on the other side." 1000)

(defn- link-of
  "What a link stands for: this person during this stay in the room."
  [db {:keys [audience]} person]
  {:person person :membership (org/membership-epoch db (:room audience) person)})

(defn- valid? [db {:keys [audience] :as s} {:keys [person] :as link}]
  (and person (org/can? db person :contribute [:room (:room audience)]) (= link (link-of db s person))))

(defn linked? [s sender] (contains? (:links s) sender))

;; What the group says. Pure, and under the fence of the receiver.

(defn- tell [s chat text & [more]]
  (update s :notices (fnil conj []) (merge {:id (str (random-uuid)) :chat chat :text text} more)))

(defn unlinked
  "Nothing that is still on its way for a sender arrives, and what they said by the bot is withdrawn,
   also what they said before they unlinked their account themselves."
  [{:keys [posts] :as s} sender]
  (-> s (update :links dissoc sender)
      (update :inbox (partial filterv #(not= sender (:sender %))))
      (update :withdraw (fnil into []) (for [{:keys [post by person]} posts :when (= sender by)] {:post post :person person}))
      (update :posts (partial filterv #(not= sender (:by %))))))

(defn moved
  "The numbers of the messages begin at one again."
  [s]
  (-> s (update :posts (partial mapv #(dissoc % :remote)))
      (update :inbox (partial mapv #(dissoc % :message :thread)))
      (update :asked (partial mapv #(dissoc % :message :thread)))))

(defn link-requested
  "Whoever opens the link that Simmis shows them starts a private chat with the bot, and so proves
   which account is theirs."
  [{:keys [codes links title] :as s} {:keys [text chat from]} now]
  (when-let [code (second (re-matches #"/start ([a-z0-9]{32})" (or text "")))]
    (if-let [[person {:keys [link]}] (some (fn [[person known]] (when (and (= code (:code known)) (< now (:until known))) [person known])) codes)]
      (-> s (update :codes dissoc person)
          (assoc :links (assoc (into {} (remove #(= person (:person (val %)))) links) (:id from) link))
          (update :out #(disj (or % #{}) (:id from)))
          (tell (:id chat) (str "Your account is linked. What you write in “" title "” now appears in Simmis under your name.")))
      (tell s (:id chat) "This link has expired. Please open a new one in Simmis."))))

(defn- mention [{:keys [handle]}]
  (re-pattern (str "(?i)" (java.util.regex.Pattern/quote handle) "(?![a-z0-9_])")))

(defn unknown-asker
  "Tell somebody once why the assistant does not answer them."
  [{:keys [told chat] :as s} {:keys [text from message_id]}]
  (if (and text (re-find (mention s) text) (not (contains? told (:id from))))
    (-> s (update :told (fnil conj #{}) (:id from))
        (tell chat "Only people of the room can ask me. Open the room in Simmis and choose “Link my Telegram”." {:message message_id}))
    s))

(defn received
  "A message of somebody with a linked account waits to be said in the room."
  [{:keys [links posts inbox] :as s} {:keys [message_id message_thread_id is_topic_message date from reply_to_message]} text edit?]
  (let [link (get links (:id from))
        entry {:id (str (random-uuid)) :sender (:id from) :link link :message message_id :text text :at (* 1000 date)
               :author (str/trim (str (:first_name from) " " (:last_name from)))
               :thread (when (true? is_topic_message) message_thread_id)
               :to (:message_id reply_to_message)}
        waiting (first (keep-indexed #(when (and (= message_id (:message %2)) (= (:id from) (:sender %2)) (not (:edit %2))) %1) inbox))]
    (cond
      (not edit?) (when-not (or waiting (some #(= message_id (:remote %)) posts)) (update s :inbox (fnil conj []) entry))
      waiting (assoc-in s [:inbox waiting :text] text)
      :else (when-let [{:keys [post]} (some #(when (and (= message_id (:remote %)) (= (:id from) (:by %)) (= (:person link) (:person %))) %) posts)]
              (update s :inbox (fnil conj []) (assoc entry :edit post))))))

;; What people of the room do in Simmis.

(defn change! [{:keys [external organization notify!]} actor {:keys [action seen]}]
  (let [s @(:state external) person (parse-uuid actor)
        write! (fn [next] (source/publish! external next) (notify!) {:changed true})]
    (case action
      :link (if (org/can? @organization person :contribute [:room (get-in s [:audience :room])])
              (write! (assoc-in s [:codes person] {:link (link-of @organization s person) :until (+ ((:now external)) code-lasts)
                                                   :code (str/replace (str (random-uuid)) "-" "")}))
              {:error :denied})
      :unlink (write! (-> s (update :codes dissoc person)
                          (update :links #(into {} (remove (fn [[_ link]] (= person (:person link)))) %))
                          (update :inbox (partial filterv #(not= person (get-in % [:link :person]))))))
      ;; Only what the person saw. Another one can have been added since.
      :checked (if (sequential? seen)
                 (write! (update s :uncertain (partial filterv (fn [{:keys [post]}] (not-any? #{post} seen)))))
                 {:error :invalid}))))

(defn view
  "For one reader of the room. A link is shown only to whom it belongs."
  [{:keys [links codes handle posts uncertain]} person now]
  (let [{:keys [code until]} (get codes person)]
    {:from-group (into [] (keep #(when (:by %) (:post %))) posts) :uncertain (mapv :post uncertain)
     :link (cond (some #(= person (:person %)) (vals links)) {:linked? true}
                 (and code (< now until)) {:url (str "https://t.me/" (subs handle 1) "?start=" code)})}))

;; The way through. One worker, without the fence while it waits for Telegram.

(defn- act
  "Under the fence, one change of the state that is stored before it counts."
  [{:keys [external notify!]} f & args]
  (let [s @(:state external) next (apply f s args)]
    (when (not= s next) (source/publish! external next) (notify!))
    next))

(defn- change-state! [{:keys [fence] :as host} f & args]
  (locking fence (when (:path @(:state (:external host))) (apply act host f args))))

(defn- going?
  "Whether the connection still stands, checked again before each step."
  [{:keys [external] :as host}]
  (let [s @(:state external)]
    (and (:online? s) (source/receiving? host) (source/admitted host (get-in s [:audience :owner])))))

(defn- plain
  "Telegram opens no link into a Memory, and shows at most 4096 characters."
  [text]
  (let [text (str/replace text #"\[([^\]\n]+)\]\(simmis:[^)\s]*\)" "$1")]
    (if (<= (count text) 3900) text (str (subs text 0 3900) "…\n\nThe rest is in Simmis."))))

(defn- api!
  "What came of a call: {:result …}, {:wait ms} when Telegram asks to, {:refused? true} when it
   certainly did nothing, or nil when nobody knows."
  [token method params]
  (try {:result (bot/api-call token method params)}
       (catch InterruptedException e (throw e))
       (catch Exception e
         (let [{:keys [error_code retry_after]} (ex-data e)]
           (cond (= 429 error_code) {:wait (* 1000 (or retry_after 30))}
                 (and (int? error_code) (<= 400 error_code 499)) {:refused? true})))))

(defn- remember [s post] (update s :posts #(vec (take-last remembered (conj (vec %) post)))))

(defn- without-id [k id] (fn [s] (update s k (partial filterv #(not= id (:id %))))))

(defn- send!
  "Send one message at most once, after `claim` took it from what waits. `:keep` is what to
   remember of it, to correct it or to answer it later."
  [{:keys [external] :as host} {:keys [id chat text message thread keep] :as row} claim]
  (when-let [{:keys [token] group :chat}
             (locking (:fence host)
               (when (going? host) (act host #(assoc (claim %) :sending {:id id :post (:post keep)}))))]
    (let [to (or chat group)
          {:keys [result wait refused?]}
          (api! token "sendMessage"
                (cond-> {:chat_id to :text (plain text) :link_preview_options {:is_disabled true}}
                  thread (assoc :message_thread_id thread)
                  message (assoc :reply_parameters {:message_id message :allow_sending_without_reply true})))
          sent (when (= to (get-in result [:chat :id])) (:message_id result))]
      (change-state! host
        (fn [s]
          (let [s (dissoc s :sending)]
            (cond
              ;; The numbers of a group that has moved meanwhile mean nothing any more.
              sent (cond-> s keep (remember (cond-> keep (= group (:chat s)) (assoc :remote sent))))
              ;; It was not sent, so it is said again as it is then.
              wait (cond-> (assoc s :wait-until (+ ((:now external)) wait))
                     keep (update :passed disj id)
                     (not keep) (update :notices (fnil conj []) row))
              keep (update s :uncertain (fnil conj []) {:post (:post keep)})
              :else s)))))))

(def ^:private refusals
  {:no-credit "The owner of the room has no credit left, so nobody could answer."
   :room-spent "The room has spent its limit for this month, so nobody could answer."
   :denied "You cannot ask this assistant. The owner of the room decides who may, in Room settings."})

(defn- addressed
  "The assistant that a message is for, and what it is asked."
  [host {:keys [posts] :as s} {:keys [text to link]}]
  (let [room (str (get-in s [:audience :room]))
        known (ops/assistants host (str (:person link)) room)
        answered (some #(when (and to (= to (:remote %))) (:agent %)) posts)
        named (some (fn [{:keys [handle] :as a}]
                      (when (re-find (re-pattern (str "(?i)(^|[\\s(])" (java.util.regex.Pattern/quote handle) "(?![a-z0-9-])")) text) a)) known)
        agent (or named (some #(when (= answered (:id %)) %) known)
                  (when (re-find (mention s) text) (first known)))]
    {:agent agent
     :text (if-not agent text
             (let [said (str/trim (str/replace text (mention s) (java.util.regex.Matcher/quoteReplacement (:handle agent))))]
               (if named said (cond->> said (not (str/includes? said (:handle agent))) (str (:handle agent) " ")))))}))

(defn- done [s {:keys [id sender message thread link]} post]
  (cond-> ((without-id :inbox id) s)
    post (remember {:post post :remote message :by sender :person (:person link) :thread thread})))

(defn- say!
  "One message from the group, as its author says it in the room."
  [{:keys [external organization] :as host} {:keys [id link text edit at author message thread] :as entry}]
  (locking (:fence host)
    (let [s @(:state external) room (str (get-in s [:audience :room])) person (str (:person link)) now ((:now external))]
      (when (and (going? host) (some #(= id (:id %)) (:inbox s)))
        (cond
          ;; Who left the room since says nothing in it.
          (not (valid? @organization s link)) (act host (without-id :inbox id))
          edit (do (ops/invoke! host person :change-message {:room room :command id :message edit :text text})
                   (act host (without-id :inbox id)))
          :else
          (let [{:keys [agent text]} (addressed host s entry)
                post! (fn []
                        (let [{:keys [receipt]} (ops/invoke! host person :post {:room room :command (str (hasch/uuid [::post id])) :text text})]
                          (:message receipt)))
                late? (> (- now at) waits-for-room)
                {:keys [receipt error]} (when (and agent (not late?))
                                          (ops/invoke! host person :ask-model {:room room :agent (:id agent) :command id :text text}))
                {:keys [run]} receipt]
            (cond
              run (act host #(-> (done % entry (:trigger (ops/run-of host person room run)))
                                 (update :asked (fnil conj []) {:run run :person person :message message :thread thread})))
              ;; A room runs one assistant at a time.
              (= :busy error) nil
              :else
              (let [post (post!)]
                (act host (fn [s]
                            (cond-> (done s entry post)
                              ;; Nothing is lost if the room refuses it.
                              (nil? post) (update :rows (fnil conj []) {:id id :remote message :sender (:sender entry) :author author
                                                                        :text (:text entry) :time at :received now})
                              agent (tell (:chat s) (if late? "The room was busy for too long. Please ask again."
                                                      (refusals error "That did not work. Please ask in Simmis."))
                                          {:message message :thread thread}))))))))))))

(defn- pass-on!
  "The next thing that was said aloud in the room, except for what came from the group."
  [{:keys [external] :as host}]
  (let [{:keys [audience position posts passed]} @(:state external)
        {found :posts next-position :position} (ops/said host (str (:owner audience)) (str (:room audience)) position)
        known (into (set passed) (map :post) posts)]
    (if-let [{:keys [id author text reply agent]} (first (remove (comp known :id) found))]
      (let [asked (some #(when (= reply (:post %)) %) posts)]
        (send! host {:id id :text (str author ": " text) :message (:remote asked) :thread (:thread asked)
                     :keep {:post id :agent agent :author author :text (hasch/uuid text)}}
               #(update % :passed (fnil conj #{}) id)))
      ;; The place moves on once nothing before it is left.
      (when (not= position next-position)
        (change-state! host #(-> (assoc % :position next-position) (dissoc :passed)))))))

(defn- correct!
  "Bring what was sent up to what the room says now, after messages were corrected or deleted there.
   Doing this twice does no harm, so what fails is tried again. What Telegram refuses, because
   it is too old or gone, stays as it is."
  [{:keys [external] :as host} change]
  (let [{:keys [audience posts chat token]} @(:state external)
        sent (filter #(and (:text %) (:remote %)) posts)
        now (ops/words host (str (:owner audience)) (str (:room audience)) (map :post sent))
        correct-one! (fn [{:keys [post remote author]} words]
                       (let [{:keys [result refused? wait]}
                             (if words
                               (api! token "editMessageText" {:chat_id chat :message_id remote :text (plain (str author ": " words)) :link_preview_options {:is_disabled true}})
                               (api! token "deleteMessage" {:chat_id chat :message_id remote}))]
                         (if (or result refused?)
                           (change-state! host (fn [s] (update s :posts (partial into [] (keep #(cond (not= post (:post %)) % words (assoc % :text (hasch/uuid words))))))))
                           (do (change-state! host assoc :wait-until (+ ((:now external)) (or wait 10000))) nil))))
        stale (for [{:keys [post text] :as row} sent :let [words (get now post)]
                    :when (or (nil? words) (not= text (hasch/uuid words)))] [row words])]
    (when (every? (fn [[row words]] (correct-one! row words)) stale)
      (change-state! host assoc :change change))))

(defn- follow!
  "A request from the group: show that it is worked on, and say if nothing comes of it."
  [{:keys [external] :as host} {:keys [run person message thread]}]
  (let [{:keys [audience chat token]} @(:state external)
        {:keys [status published? silent?]} (ops/run-of host person (str (:room audience)) run)
        over (fn [s] (update s :asked (partial filterv #(not= run (:run %)))))]
    (cond
      (#{:queued :running :stopping} status) (api! token "sendChatAction" {:chat_id chat :action "typing"})
      (or published? silent? (nil? status)) (change-state! host over)
      (not= :completed status) (change-state! host #(tell (over %) chat "That did not work. The room in Simmis shows what happened."
                                                          {:message message :thread thread})))))

(defn begun
  "What a connection starts with: nothing that was said before goes out, and the group is told."
  [{:keys [audience chat voice? handle] :as s} host]
  (let [room (:room audience)
        {:keys [position change]} (ops/said host (str (:owner audience)) (str room) nil)]
    ;; What was sent before a pause can have been corrected or deleted since.
    (-> (assoc s :position position)
        (update :change #(if (seq (:posts s)) % change))
        (update :out #(or % #{}))
        (tell chat (str "This group is now connected to the room “" (org/title @(:organization host) room) "” in Simmis. What is written here also appears there and is kept, and what is said in the room appears here."
                        (when voice? " Voice messages are written down.")
                        "\n\nSend /forget" handle " to remove your messages from Simmis and to be left out.")))))

(defn drive!
  "One round over what waits in either direction. Only this worker sends."
  [{:keys [fence external organization] :as host}]
  (locking fence
    (when (:path @(:state external))
      ;; After a pause, too. Nobody expects that what was said meanwhile goes out.
      (when (and (going? host) (nil? (:position @(:state external)))) (act host begun host))
      (act host (fn [{:keys [sending] :as s}]
                  (let [now ((:now external))]
                    (cond-> (-> s (update :links #(into {} (filter (fn [[_ link]] (valid? @organization s link))) %))
                                (update :codes #(into {} (filter (fn [[_ {:keys [until]}]] (< now until))) %)))
                      ;; Nobody wrote down what became of it, so it is not sent again.
                      sending (dissoc :sending)
                      (:post sending) (update :uncertain (fnil conj []) (select-keys sending [:post]))))))))
  (let [{:keys [inbox notices asked withdraw change audience]} @(:state external)
        may-send? #(and (locking fence (going? host)) (>= ((:now external)) (or (:wait-until @(:state external)) 0)))]
    (doseq [{:keys [post person]} withdraw]
      ;; Who has left the room asks for it, too. Then it is deleted for them by its owner.
      (some #(not (:error (ops/invoke! host (str %) :change-message {:room (str (:room audience)) :command (str (hasch/uuid [::withdraw post %]))
                                                                     :message post :delete true})))
            [person (:owner audience)]))
    (when (seq withdraw) (change-state! host #(update % :withdraw (partial into [] (remove (set withdraw))))))
    (run! (partial say! host) inbox)
    (when (may-send?)
      (doseq [row notices :when (may-send?)] (send! host row (without-id :notices (:id row))))
      (run! (partial follow! host) asked)
      (loop [left 20]
        (when (and (pos? left) (may-send?) (pass-on! host)) (recur (dec left))))
      (let [latest (:change (ops/said host (str (:owner audience)) (str (:room audience)) nil))]
        (when (and (not= change latest) (may-send?)) (correct! host latest))))))
