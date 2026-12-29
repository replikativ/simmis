(ns is.simm.desktop.telegram-ask
  "A person of the room asks its agent from the group. The question is an ordinary request of that
   person in the room, and only its published answer goes back. Nothing else of the group reaches
   the agent. Each step is recorded before it happens, and an answer is sent at most once."
  (:require [clojure.string :as str]
            [dvergr.channels.telegram :as bot]
            [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as org]))

(def ^:private code-lasts 600000)
(def ^:private waits-for-room 600000)
(def ^:private at-once 10)

(defn- person? [db {:keys [audience]} person]
  (org/can? db person :contribute [:room (:room audience)]))

(defn- linked
  "What a link stands for: this person during this stay in the room."
  [db {:keys [audience]} person]
  {:person person :membership (org/membership-epoch db (:room audience) person)})

(defn- valid? [db s {:keys [person] :as link}]
  (and person (person? db s person) (= link (linked db s person))))

;; What the group says. Pure, and under the fence of the receiver.

(defn- question [{:keys [answer-ids]} {:keys [handle bot]} {:keys [text reply_to_message]}]
  (when (and (string? text) (not (str/starts-with? text "/")))
    (let [[_ rest] (re-matches (re-pattern (str "(?is)" (java.util.regex.Pattern/quote handle) "(?![a-z0-9_])[\\s,:]*(.*)")) text)
          answer? (and (= bot (get-in reply_to_message [:from :id]))
                       (some #{(:message_id reply_to_message)} answer-ids))
          said (str/trim (or rest (when answer? text) ""))]
      (when (<= 1 (count said) 3500) said))))

(defn heard
  "The state after a message of a human, or nil if it is not about asking. An edit can only withdraw."
  [{:keys [codes links answers asks] :as s} {:keys [handle now] :as group} {:keys [text date message_id message_thread_id is_topic_message] :as msg} edit?]
  (let [sender (get-in msg [:from :id])
        code (when (and (not edit?) (string? text)) (second (re-matches (re-pattern (str "/link" (java.util.regex.Pattern/quote handle) " ([a-z0-9]{10})")) text)))
        linking (when code (some (fn [[person {:keys [until] c :code}]] (when (and (= c code) (< (now) until)) person)) codes))
        link (get-in codes [linking :link])
        said (when (and answers (not edit?) (contains? links sender)) (question s group msg))]
    (cond
      linking (-> s (update :codes dissoc linking)
                  (assoc :links (assoc (into {} (remove #(= linking (:person (val %)))) links) sender link)))
      (= text (str "/forget" handle)) (when (contains? links sender)
                                        (-> s (update :links dissoc sender)
                                            (assoc :asks (filterv #(not= sender (:sender %)) asks))))
      (and said (< (count asks) at-once))
      (assoc s :asks (conj (vec asks) {:id (str (random-uuid)) :sender sender :link (links sender) :person (:person (links sender))
                                       :message message_id :text said
                                       ;; When it was asked. It can arrive much later.
                                       :at (min (now) (* 1000 (or date 0)))
                                       :thread (when (true? is_topic_message) message_thread_id)})))))

(defn- uncertain
  "Note answers of which nobody knows whether they arrived. They stay until the owner has looked."
  [s asks]
  (update s :unanswered #(into (vec %) (map (fn [ask] (select-keys ask [:id :at]))) asks)))

(defn- off
  "Nobody stays linked to an agent that does not answer."
  [s]
  (dissoc s :answers :codes :asks :links))

;; What people of the room set up in Simmis.

(defn change!
  "Under the fence. Only the owner chooses the agent, and everybody links only themselves."
  [{:keys [external organization notify!]} actor {:keys [action agent seen]} owner? terminal?]
  (let [s @(:state external)
        person (parse-uuid actor)
        write! (fn [next] (source/publish! external next) (notify!) {:changed true})]
    (case action
      :answers (cond
                 (not owner?) {:error :denied}
                 (nil? agent) (write! (off s))
                 ;; Whoever confirms every message in a terminal has not agreed to answers without it.
                 (or terminal? (:terminal? s)) {:error :terminal}
                 (and (string? agent) (parse-uuid agent)) (write! (cond-> s (not= agent (:answers s)) (-> (dissoc :asks) (assoc :answers agent))))
                 :else {:error :invalid})
      ;; Only what the owner saw. Another one can have been added since.
      :checked (if (and owner? (sequential? seen))
                 (write! (update s :unanswered #(filterv (fn [{:keys [id]}] (not-any? #{id} seen)) %)))
                 {:error :denied})
      :link (if (and (:answers s) (person? @organization s person))
              (write! (assoc-in s [:codes person] {:link (linked @organization s person)
                                                   :code (str/replace (subs (str (random-uuid)) 0 10) "-" "x")
                                                   :until (+ ((:now external)) code-lasts)}))
              {:error :denied})
      :unlink (write! (-> s (update :codes dissoc person)
                          (update :links #(into {} (remove (fn [[_ link]] (= person (:person link)))) %))
                          (update :asks #(filterv (fn [ask] (not= person (:person ask))) %)))))))

(defn view
  "For one reader of the group. A code is shown only to whom it belongs."
  [{:keys [answers links codes handle asks unanswered]} person now]
  (when (or answers (seq unanswered))
    (let [{:keys [code until]} (get codes person)]
      {:answers answers :asking (count asks) :unanswered (not-empty unanswered)
       :link (cond (some #(= person (:person %)) (vals links)) {:linked? true}
                   (and code (< now until)) {:command (str "/link" handle " " code) :until until})})))

;; The way through the room and back. One worker, without the fence.

(defn- current
  "The ask as it is now, if it may still go on."
  [{:keys [external organization] :as host} {:keys [id]}]
  (let [ask (some #(when (= id (:id %)) %) (:asks @(:state external)))
        ;; The same check as for reading the group, so a detached or changed attachment answers nobody.
        s (when ask (source/admitted host (:person ask)))]
    (when (and s (:online? s) (source/receiving? host) (:answers s)
               (= (:link ask) (get (:links s) (:sender ask)))
               (valid? @organization s (:link ask)))
      ask)))

(defn- update-ask! [{:keys [external notify!]} id f]
  (source/publish! external (update @(:state external) :asks (fn [asks] (vec (keep #(if (= id (:id %)) (f %) %) asks)))))
  (notify!))

(defn- without [s id] (update s :asks (fn [asks] (filterv #(not= id (:id %)) asks))))

(defn- plain
  "Telegram opens no link into a Memory, and shows at most 4096 characters."
  [text]
  (let [text (str/replace text #"\[([^\]\n]+)\]\(simmis:[^)\s]*\)" "$1")]
    (if (<= (count text) 3900) text (str (subs text 0 3900) "…\n\nThe whole answer is in Simmis."))))

(defn- answer! [{:keys [fence external] :as host} {:keys [id] :as ask} text]
  (when-let [{:keys [token chat message path thread]}
             (locking fence
               (when-let [{:keys [message thread at]} (current host ask)]
                 ;; Recorded first, and apart from the questions, which can be withdrawn. After a crash
                 ;; nobody knows whether it was sent, so it is not sent again.
                 (source/publish! external (-> (without @(:state external) id)
                                               (update :sending #(conj (vec %) {:id id :at at}))))
                 ((:notify! host))
                 (assoc (select-keys @(:state external) [:token :chat :path]) :message message :thread thread)))]
    (let [text (plain text)
          result (try (bot/api-call token "sendMessage"
                                    (cond-> {:chat_id chat :text text :link_preview_options {:is_disabled true}}
                                      thread (assoc :message_thread_id thread)
                                      message (assoc :reply_parameters {:message_id message :allow_sending_without_reply true})))
                      (catch Exception _ nil))]
      (locking fence
        (let [s @(:state external) now ((:now external))]
          ;; Also if the question was withdrawn meanwhile, since the group has the answer.
          (when (= path (:path s))
            (source/publish! external
              (let [s (update s :sending (fn [claims] (filterv #(not= id (:id %)) claims)))
                    ;; Of a group that has moved meanwhile. Its new numbers begin at one again.
                    moved? (not= chat (:chat s))]
                (if (and (pos-int? (:message_id result)) (= chat (get-in result [:chat :id])))
                  (source/retain external
                    (-> (cond-> s
                          (not moved?) (update :answer-ids #(vec (take-last 2000 (conj (vec %) (:message_id result))))))
                        (update :rows conj
                                (merge {:id (str (random-uuid)) :author (:handle s) :text text
                                        :sent? true :answer? true :time now :received now}
                                       (if moved?
                                         {:moved? true}
                                         {:remote (:message_id result) :thread thread
                                          :reply (some #(when (and message (= message (:remote %))) (:id %)) (:rows s))})))))
                  (uncertain s [ask]))))
            ((:notify! host))))))))

(def ^:private refusals
  {:no-credit "The owner of the room has no credit left."
   :room-spent "The room has spent its limit for this month."
   :denied "You cannot ask this agent. The owner of the room decides who may, in Room settings."})

(defn- step! [{:keys [fence external] :as host} ask]
  (when-let [{:keys [run person text at] :as ask}
             (locking fence
               (or (current host ask)
                   ;; Who left the room or unlinked waits for nothing.
                   (when (and (:online? @(:state external)) (some #(= (:id ask) (:id %)) (:asks @(:state external))))
                     (update-ask! host (:id ask) (constantly nil))
                     nil)))]
    (let [{:keys [audience title token chat]} @(:state external)
          room (str (:room audience))]
      (cond
        run
        (let [{:keys [status published? silent? answer]} (ops/answer-of host (str person) room run)]
          (cond
            (and (= :completed status) published? (not (str/blank? answer))) (answer! host ask answer)
            (#{:queued :running :stopping nil} status)
            (if status
              (try (bot/api-call token "sendChatAction" {:chat_id chat :action "typing"}) (catch Exception _ nil))
              (answer! host ask "This question got lost. Please ask again."))
            silent? (locking fence (update-ask! host (:id ask) (constantly nil)))
            ;; Between its end and its publication in the room.
            (and (= :completed status) (not published?) (< (- ((:now external)) at) 3600000)) nil
            :else (answer! host ask "That did not work. The room in Simmis shows what happened.")))
        :else
        (let [{:keys [receipt error withdrawn? late?]}
              ;; One decision under the fence. Nobody can withdraw or choose another agent in between.
              (locking fence
                (cond
                  (not (current host ask)) {:withdrawn? true}
                  ;; Before it can cost anything. A Run that began just before a crash is recognized by its command.
                  (and (>= (- ((:now external)) at) waits-for-room)
                       (nil? (:run (ops/invoke! host (str person) :receipt {:room room :command (:id ask)}))))
                  {:late? true}
                  :else
                  (let [{:keys [receipt] :as reply}
                        (ops/invoke! host (str person) :ask-model
                                     {:room room :agent (:answers @(:state external)) :command (:id ask)
                                      :text (str "Asked in the Telegram group “" title "”. Everybody in that group reads the answer.\n\n" text)})]
                    (when-let [run (:run receipt)] (update-ask! host (:id ask) #(assoc % :run run)))
                    reply)))]
          (cond
            (or withdrawn? (:run receipt)) nil
            late? (answer! host ask "This question waited too long. Please ask again.")
            (= :busy error) nil
            :else (answer! host ask (refusals error "That did not work. Please ask in Simmis."))))))))

(defn drive!
  "One round over what was asked. A room runs one agent at a time, so the first waits for nobody."
  [{:keys [fence external organization reviewers notify!] :as host}]
  (locking fence
    (let [{:keys [links codes sending path] :as s} @(:state external)
          now ((:now external))
          next (cond-> s
                 ;; A link ends with the stay in the room, and a code with its time.
                 (seq links) (update :links #(into {} (filter (fn [[_ link]] (valid? @organization s link))) %))
                 (seq codes) (update :codes #(into {} (filter (fn [[_ {:keys [until]}]] (< now until))) %))
                 ;; Only this worker sends. The outcome of what is still here was not written.
                 (seq sending) (-> (dissoc :sending) (uncertain sending)))]
      (when (and path (not= s next))
        (source/publish! external next)
        (notify!)))
    (let [{:keys [answers audience path] :as s} @(:state external)]
      ;; A terminal that was set up since has to confirm everything that is sent.
      (when (and answers path (contains? (or reviewers {}) (str (:owner audience))))
        (source/publish! external (off s))
        (notify!))))
  (doseq [ask (:asks @(:state external))]
    (try (step! host ask)
         ;; The next round looks again, and nothing is sent twice.
         (catch InterruptedException e (throw e))
         (catch Exception _ nil))))

(defn restored
  "What a restart leaves of the asks. One that was being sent may have arrived."
  [{:keys [sending] :as s}]
  (cond-> s (seq sending) (-> (dissoc :sending) (uncertain sending))))
