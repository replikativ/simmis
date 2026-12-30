(ns is.simm.desktop.telegram-bridge
  "The main conversation of a room and its Telegram group are one. What is said aloud in the room is
   sent to the group. What somebody with a linked account writes in the group is said by them in the
   room, with their own rights. Their files go into the Memory of the room. Each step is recorded before it happens, so nothing is sent twice."
  (:require [clojure.string :as str]
            [dvergr.channels.telegram :as bot]
            [hasch.core :as hasch]
            [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.telegram-media :as media]
            [is.simm.desktop.writing-down :as writing-down]
            [replikativ.logging :as log]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.sync.session :as session]
            [is.simm.desktop.organization :as org]))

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

(defn- forget "These files are to be taken away." [s rows]
  (update s :forget (fnil into []) (map #(assoc % :id (str (random-uuid)))) rows))

(defn- same-file [{:keys [memory digest]}] #(and digest (= [memory digest] [(:memory %) (:digest %)])))

(defn- handed-on
  "One that somebody else sent by now, too, is theirs, and is not erased with the row `id`."
  [{:keys [forget kept inbox] :as s} id]
  (let [{:keys [new?] :as row} (some #(when (= id (:id %)) %) forget)
        at (fn [rows of] (first (keep-indexed #(when ((same-file row) (of %2)) %1) rows)))
        place (when new?
                (if-let [n (at kept identity)] [:kept n :new?]
                  (when-let [n (at inbox #(when (:file %) (:saving %)))] [:inbox n :saving :new?])))]
    (cond-> s place (-> (assoc-in place true) (update :forget (partial mapv #(cond-> % (= id (:id %)) (assoc :new? false))))))))

(defn- dropped
  "These messages are not said. What was saved of their files already goes, too."
  [s gone?]
  (let [entries (filter gone? (:inbox s)) ids (set (map :id entries))
        lost? #(and (contains? ids (:entry %)) (nil? (:post %)))
        saved (filterv lost? (:kept s)) saving (keep #(when (:file %) (:saving %)) entries)]
    (-> s (update :inbox (partial filterv (complement gone?)))
        (update :kept (partial filterv (complement lost?)))
        (forget (into saved saving)))))

(defn unlinked
  "Nothing that is still on its way for a sender arrives, and what they said by the bot is withdrawn,
   also what they said before they unlinked their account themselves."
  [{:keys [posts kept] :as s} sender]
  (-> s (update :links dissoc sender)
      (update :claims dissoc sender)
      (dropped #(= sender (:sender %)))
      (update :kept (partial filterv #(not= sender (:by %))))
      (forget (filter #(= sender (:by %)) kept))
      (update :withdraw (fnil into []) (for [{:keys [post by person]} posts :when (= sender by)] {:post post :person person}))
      (update :posts (partial filterv #(not= sender (:by %))))))

(defn moved
  "The numbers of the messages begin at one again."
  [s]
  (-> s (update :posts (partial mapv #(dissoc % :remote)))
      (update :posts (partial mapv #(dissoc % :files)))
      (update :parcels (partial mapv #(dissoc % :message :thread)))
      (update :inbox (partial mapv #(dissoc % :message :thread)))
      (update :asked (partial mapv #(dissoc % :message :thread)))))

(defn- known? [{:keys [links claims]} {:keys [person]}] (some #(= person (:person %)) (concat (vals links) (vals claims))))

(defn claimed
  "The author of this message is a person of the room, as that person says. It counts once the group has been
   told, so that a wrong claim does not last. Nobody can take over an account that is linked."
  [{:keys [rows claims chat handle] :as s} link name message]
  (when-let [{:keys [sender author remote]} (some #(when (= message (:id %)) %) rows)]
    (when-not (or (linked? s sender) (contains? claims sender) (known? s link))
      (-> s (assoc-in [:claims sender] link)
          (tell chat (str "“" author "” is now " name " in Simmis. From now on what they write here is said by " name
                          " there, and the assistants of the room read it and answer them."
                          "\n\nIf that is not you, " author ", send /unlink" handle ".")
                {:message remote :claim sender})))))

(defn- told-of [{:keys [claims] :as s} sender]
  (cond-> s (contains? claims sender) (-> (update :claims dissoc sender) (assoc-in [:links sender] (get claims sender)))))

(defn- lasting-claims
  "Those that the group is still to be told of. What could not be sent, or may not have been, links nobody."
  [{:keys [claims notices] :as s}]
  (cond-> s (seq claims) (assoc :claims (select-keys claims (keep :claim notices)))))

(defn unlink
  "What was said before stays, and nothing that is still on its way arrives."
  [s which?]
  (let [gone (keys (filter which? (merge (:claims s) (:links s))))]
    (-> s (update :links #(apply dissoc % gone))
        (update :claims #(apply dissoc % gone))
        (dropped #(some #{(:sender %)} gone)))))

(defn- mention "The name of the bot or of an assistant." [{:keys [handle]}]
  (re-pattern (str "(?i)" (java.util.regex.Pattern/quote handle) "(?![a-z0-9_-])")))

(defn- plainly [s] (-> (java.text.Normalizer/normalize s java.text.Normalizer$Form/NFD) (str/replace #"\p{M}+" "") str/lower-case))

(defn- by-name
  "The assistant whose name a message begins with, as in “Hey Vár, …”, and the message with its handle instead.
   The longest name counts, so that “Mira Holm” is not taken for “Mira”, and a handle before a name."
  [known text]
  (let [text (or text "")
        greeting (or (re-find #"(?iu)^(?:hey|hi|hello|hallo|ok|okay)[\s,]+" text) "")
        after (subs text (count greeting))
        ;; Accents can be characters of their own, so the length of a name in the message is looked for.
        ends (fn [called] (last (filter #(= (plainly called) (plainly (subs after 0 %)))
                                        (range 1 (inc (min (count after) (* 3 (count called))))))))]
    (first (for [[_ _ called {:keys [handle] :as agent}]
                 (sort-by (juxt (comp - first) second)
                          (for [{:keys [handle name] :as agent} known [rank called] [[0 (subs handle 1)] [1 name]]]
                            [(count (plainly called)) rank called agent]))
                 :let [end (ends called) more (when end (subs after end))]
                 ;; “var@example.com” and “Var's” call nobody.
                 :when (and end (re-find #"^(?:$|\s|[,:;!?…]|\.+(?:\s|$))" more))]
             [agent (str greeting handle more)]))))

(defn unknown-asker
  "Whoever speaks to the assistant and is not known gets told each time what is missing."
  [{:keys [chat title audience notices posts] :as s} {:keys [origin] :as host} {:keys [text caption message_id from reply_to_message]}]
  (if (and (or (some #(and (:agent %) (:remote %) (= (:remote %) (:message_id reply_to_message))) posts)
               (when-let [text (or text caption)]
                    (let [known (ops/assistants host (str (:owner audience)) (str (:room audience)))]
                      (or (by-name known text)
                          (some #(re-find (mention %) text) (cons s known))))))
           ;; One answer is enough for somebody who writes faster than it is sent.
           (not-any? #(= (:id from) (:unknown %)) notices))
    (tell s chat (str "I do not know yet who you are in Simmis, so I cannot answer you. Open the room"
                      (if origin (str " (" origin "/?workspace=room." (:room audience) ")") (str " “" title "”"))
                      " and click “This is me” below your message. You do this once.")
          {:message message_id :unknown (:id from)})
    s))

(defn received
  "A message of somebody with a linked account waits to be said in the room."
  [{:keys [links posts inbox] :as s} {:keys [message_id message_thread_id is_topic_message date from reply_to_message] :as msg} text edit?]
  (let [link (get links (:id from))
        entry {:id (str (random-uuid)) :sender (:id from) :link link :message message_id :text text :at (* 1000 date)
               :author (str/trim (str (:first_name from) " " (:last_name from)))
               :thread (when (true? is_topic_message) message_thread_id)
               :file (when-not edit? (media/attached msg))
               :to (:message_id reply_to_message)}
        waiting (first (keep-indexed #(when (and (= message_id (:message %2)) (= (:id from) (:sender %2)) (not (:edit %2))) %1) inbox))]
    (cond
      (not edit?) (when-not (or waiting (some #(= message_id (:remote %)) posts)) (update s :inbox (fnil conj []) entry))
      waiting (assoc-in s [:inbox waiting :text] text)
      :else (when-let [{:keys [post]} (some #(when (and (= message_id (:remote %)) (= (:id from) (:by %)) (= (:person link) (:person %))) %) posts)]
              (update s :inbox (fnil conj []) (assoc entry :edit post))))))

;; What people of the room do in Simmis.

(defn change! [{:keys [external organization notify!]} actor {:keys [action seen message]}]
  (let [s @(:state external) person (parse-uuid actor)
        write! (fn [next] (source/publish! external next) (notify!) {:changed true})]
    (case action
      :link (if (org/can? @organization person :contribute [:room (get-in s [:audience :room])])
              (if-let [next (claimed s (link-of @organization s person) (get (org/names @organization) person) message)]
                (write! next)
                {:error :changed})
              {:error :denied})
      :unlink (write! (unlink s #(= person (:person (val %)))))
      ;; Only what the person saw. Another one can have been added since.
      :checked (if (sequential? seen)
                 (write! (update s :uncertain (partial filterv (fn [{:keys [post]}] (not-any? #{post} seen)))))
                 {:error :invalid}))))

(defn view
  "For one reader of the room. Whoever has not linked their account can say which of the authors they are,
   at the last message of each."
  [{:keys [links claims rows posts uncertain] :as s} person _now]
  (let [linked? (boolean (some #(= person (:person %)) (vals links)))]
    {:from-group (into [] (keep #(when (:by %) (:post %))) posts)
     ;; By post, the assistant that its author was not allowed to ask.
     :refused (into {} (keep #(when (:refused %) [(:post %) (:refused %)])) posts) :uncertain (mapv :post uncertain) :linked? linked?
     :unknown (if (known? s {:person person}) []
                (vec (vals (reduce (fn [m {:keys [sender id]}] (cond-> m (not (or (contains? links sender) (contains? claims sender))) (assoc sender id))) {} rows))))}))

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

(def ^:private file-link #"simmis:memory/[a-z0-9-]{1,64}/[0-9]+/[0-9a-f-]{36}/([^\s]+)")

(defn- plain
  "Telegram opens no link into a Memory, and shows at most 4096 characters."
  [text]
  (let [named (fn [[_ path]]
                (str "📎 " (last (str/split (try (java.net.URLDecoder/decode ^String (str/replace path "+" "%2B") "UTF-8") (catch IllegalArgumentException _ path)) #"/"))))
        text (-> text (str/replace #"\[([^\]\n]+)\]\(simmis:[^)\s]*\)" "$1") (str/replace file-link named))]
    (if (<= (count text) 3900) text (str (subs text 0 3900) "…\n\nThe rest is in Simmis."))))

(defn- called
  "What came of a call: {:result …}, {:wait ms} when Telegram asks to, {:refused? true} when it
   certainly did nothing, or nil when nobody knows."
  [f]
  (try {:result (f)}
       (catch InterruptedException e (throw e))
       (catch Exception e
         (let [{:keys [error_code retry_after]} (ex-data e)]
           (cond (= 429 error_code) {:wait (* 1000 (or retry_after 30))}
                 (and (int? error_code) (<= 400 error_code 499)) {:refused? true})))))

(defn- api! [token method params] (called #(bot/api-call token method params)))

(defn- remember [s post] (update s :posts #(vec (take-last remembered (conj (vec %) post)))))

(defn- without-id [k id] (fn [s] (update s k (partial filterv #(not= id (:id %))))))

(defn- uncertain [s post] (update s :uncertain (fnil #(if (some #{%2} %1) %1 (conj %1 %2)) []) {:post post}))

(defn- send!
  "Send one message at most once, after `claim` took it from what waits. `:keep` is what to
   remember of it, to correct it or to answer it later. A `:file` is one that a post brought along,
   which goes beside the messages. No claim means that there is nothing to send any more."
  [{:keys [external] :as host} {:keys [id chat text message thread keep file parcels] :as row} claim]
  (when-let [{:keys [token] group :chat}
             (locking (:fence host)
               (when (going? host)
                 (when-let [claimed (claim @(:state external))]
                   (act host (constantly (assoc claimed (if file :delivering :sending) {:id id :post (or (:post keep) (:post row))}))))))]
    (let [to (or chat group)
          params (cond-> {:chat_id to}
                   thread (assoc :message_thread_id thread)
                   message (assoc :reply_parameters {:message_id message :allow_sending_without_reply true}))
          {:keys [result wait refused?]}
          (if file
            (called #(with-open [in ^java.io.InputStream ((:open file))]
                       ((:send! (:telegram-files host)) token params (:name file) (:size file) in)))
            (api! token "sendMessage" (assoc params :text (plain text) :link_preview_options {:is_disabled true})))
          sent (when (= to (get-in result [:chat :id])) (:message_id result))]
      (change-state! host
        (fn [s]
          (let [s (dissoc s (if file :delivering :sending))]
            (cond
              ;; The numbers of a group that has moved meanwhile mean nothing any more.
              sent (cond-> (told-of s (:claim row))
                     keep (remember (cond-> keep (= group (:chat s)) (assoc :remote sent)))
                     (seq parcels) (update :parcels (fnil into []) (map #(assoc % :message sent :thread thread)) parcels)
                     (and file (= group (:chat s))) (update :posts (partial mapv #(cond-> % (= (:post row) (:post %)) (update :files (fnil conj []) {:remote sent :link (:link row)})))))
              ;; It was not sent, so it is said again as it is then.
              wait (cond-> (assoc s :wait-until (+ ((:now external)) wait))
                     keep (update :passed disj id)
                     file (update :parcels #(into [(dissoc row :file)] %))
                     (not (or keep file)) (update :notices (fnil conj []) row))
              (and file refused?) (tell s group (str (:name file) " could not be sent. It is in Simmis.") {:message message :thread thread})
              (or keep file) (uncertain s (or (:post keep) (:post row)))
              :else s)))))))

(def ^:private refusals
  {:no-credit "The owner of the room has no credit left, so nobody could answer."
   :room-spent "The room has spent its limit for this month, so nobody could answer."
   :denied "You cannot ask this assistant yet. The owner of the room sees your question there and can allow it."})

(defn- addressed
  "The assistant that a message is for, and what it is asked. One that names nobody goes to the
   assistant that answers such messages, as in the message box. `:nobody?` is a request that none can take."
  [host {:keys [posts] :as s} {:keys [text to link]}]
  (let [room (str (get-in s [:audience :room]))
        known (ops/assistants host (str (:person link)) room)
        [called said] (by-name known text)
        text (or said text)
        answered (some #(when (and to (= to (:remote %))) (:agent %)) posts)
        named (some (fn [{:keys [handle] :as a}]
                      (when (re-find (re-pattern (str "(?i)(^|[\\s(])" (java.util.regex.Pattern/quote handle) "(?![a-z0-9-])")) text) a)) known)
        bot? (re-find (mention s) text)
        asked (or named called (some #(when (= answered (:id %)) %) known) (when bot? (first (filter :ready? known))))
        agent (when (:ready? asked) asked)
        ;; A question stays one with a file below it.
        words (str/trim (str/replace text file-link ""))
        taker (when-not (or asked to (str/includes? words "@") (str/blank? words)) (session/takes (filter (every-pred :answering? :asks?) known) words))
        ;; One without a model takes it all the same, so that no other does.
        taker (when (:ready? taker) taker)]
    {:agent (or agent taker) :unaddressed? (boolean taker)
     :nobody? (boolean (and (not agent) (or asked bot?)))
     :text (if-not agent text
             (let [said (str/trim (str/replace text (mention s) (java.util.regex.Matcher/quoteReplacement (:handle agent))))]
               (if named said (cond->> said (not (str/includes? said (:handle agent))) (str (:handle agent) " ")))))}))

(defn- lines [& parts] (str/join "\n" (remove str/blank? parts)))

(defn- done [s {:keys [id sender message thread link rest refused]} post]
  (cond-> ((without-id :inbox id) s)
    post (remember (cond-> {:post post :remote message :by sender :person (:person link) :thread thread} rest (assoc :rest rest) refused (assoc :refused refused)))
    post (update :kept (partial mapv #(cond-> % (= id (:entry %)) (assoc :post post))))))

(defn- say!
  "One message from the group, as its author says it in the room."
  [{:keys [external organization] :as host} {:keys [id link edit at author message thread rest] :as entry}]
  (locking (:fence host)
    (let [;; A page can have been added since the edit came.
          rest (if edit (some #(when (= edit (:post %)) (:rest %)) (:posts @(:state external))) rest)
          text (lines (:text entry) rest) entry (assoc entry :text text)
          s @(:state external) room (str (get-in s [:audience :room])) person (str (:person link)) now ((:now external))]
      (when (and (going? host) (some #(= id (:id %)) (:inbox s)))
        (cond
          ;; Who left the room since says nothing in it.
          (not (valid? @organization s link)) (act host dropped #(= id (:id %)))
          edit (do (ops/invoke! host person :change-message {:room room :command id :message edit :text text})
                   (act host (without-id :inbox id)))
          :else
          (let [{:keys [agent text unaddressed? nobody?]} (addressed host s entry)
                post! (fn []
                        (let [{:keys [receipt]} (ops/invoke! host person :post {:room room :command (str (hasch/uuid [::post id])) :text text})]
                          (:message receipt)))
                late? (> (- now at) waits-for-room)
                {:keys [receipt error]} (when (and agent (not late?))
                                          (ops/invoke! host person :ask-model (cond-> {:room room :agent (:id agent) :command id :text text}
                                                                                unaddressed? (assoc :unaddressed true))))
                {:keys [run]} receipt]
            (cond
              run (act host #(-> (done % entry (:trigger (ops/run-of host person room run)))
                                 (update :asked (fnil conj []) {:run run :person person :message message :thread thread :unaddressed? unaddressed?})))
              ;; A room runs one assistant at a time.
              (and (= :busy error) (not unaddressed?)) nil
              :else
              (let [post (post!)]
                (act host (fn [s]
                            (cond-> (done s (cond-> entry (= :denied error) (assoc :refused (:id agent))) post)
                              ;; Nothing is lost if the room refuses it.
                              (nil? post) (update :rows (fnil conj []) {:id id :remote message :sender (:sender entry) :author author
                                                                        :text (:text entry) :time at :received now})
                              nobody? (tell (:chat s) "Nobody can answer this at the moment. The owner of the room can add an assistant, or turn on its model, in Room settings."
                                            {:message message :thread thread})
                              ;; Who asked nobody is owed no answer.
                              (and agent (not unaddressed?)) (tell (:chat s) (if late? "The room was busy for too long. Please ask again."
                                                      (refusals error "That did not work. Please ask in Simmis."))
                                          {:message message :thread thread}))))))))))))

(defn- named "The files that a message names." [words] (distinct (map first (re-seq file-link (or words "")))))
(defn- names? [words link] (boolean (some #{link} (named words))))
(defn- parcel [post by link] {:id (str (random-uuid)) :post post :person by :link link})

(defn- pass-on!
  "The next thing that was said aloud in the room, except for what came from the group."
  [{:keys [external] :as host}]
  (let [{:keys [audience position posts passed]} @(:state external)
        {found :posts next-position :position} (ops/said host (str (:owner audience)) (str (:room audience)) position)
        known (into (set passed) (map :post) posts)]
    (if-let [{:keys [id author by text reply agent]} (first (remove (comp known :id) found))]
      (let [asked (some #(when (= reply (:post %)) %) posts)
            ;; What an assistant names is where it knows something from, not a file that it brings.
            shared (when by (named text))]
        (send! host {:id id :text (str author ": " text) :message (:remote asked) :thread (:thread asked)
                     :parcels (map #(parcel id by %) shared)
                     :keep {:post id :agent agent :author author :text (hasch/uuid text) :thread (:thread asked) :shares by :shared (set shared)}}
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
        delete! #(api! token "deleteMessage" {:chat_id chat :message_id %})
        correct-one! (fn [{:keys [post remote author files]} words]
                       (let [{:keys [result refused? wait]}
                             ;; A file that the message does not name any more goes. What Telegram has deleted already
                             ;; it refuses, so an interruption does no harm.
                             (or (when (= post (:post (:delivering @(:state external)))) {})
                                 (some #(let [came (when-not (names? words (:link %)) (delete! (:remote %)))]
                                          (when-not (or (names? words (:link %)) (:result came) (:refused? came)) (or came {}))) files)
                                 (if words
                               (api! token "editMessageText" {:chat_id chat :message_id remote :text (plain (str author ": " words)) :link_preview_options {:is_disabled true}})
                                   (delete! remote)))]
                         (if (or result refused?)
                           (change-state! host
                             (fn [s]
                               (let [{:keys [shares shared thread]} (some #(when (= post (:post %)) %) (:posts s))
                                     links (named words) added (when shares (remove (set shared) links))]
                                 (-> s (update :posts (partial into [] (keep #(cond (not= post (:post %)) %
                                                                                    words (-> (assoc % :text (hasch/uuid words))
                                                                                              (cond-> shares (assoc :shared (set links)))
                                                                                              (update :files (partial filterv (comp (set links) :link))))))))
                                     (update :parcels (fnil into []) (map #(assoc (parcel post shares %) :message remote :thread thread)) added)))))
                           (do (change-state! host assoc :wait-until (+ ((:now external)) (or wait 10000))) nil))))
        stale (for [{:keys [post text] :as row} sent :let [words (get now post)]
                    :when (or (nil? words) (not= text (hasch/uuid words)))] [row words])]
    (when (every? (fn [[row words]] (correct-one! row words)) stale)
      (change-state! host assoc :change change))))

;; Files. Telegram and the speech program take their time, so this has workers of its own.

(def ^:private problems
  {:too-large "was not taken over, because Telegram gives a bot files of up to 20 MB only. Please attach it in Simmis"
   :limit "was not taken over, because it is too large for a document in Simmis"
   :denied "was not taken over, because the owner of this room cannot save files in its Memory"
   :space "was not taken over, because the disk of Simmis is full"
   :erased "was not taken over, because this file was erased for good before"})

(defn- file-name [{:keys [name label]} extension author at]
  (let [clean #(-> % (str/replace #"[\\\\/:\p{Cntrl}]+" " ") (str/replace #"^[.\s]+" "") str/trim)
        [_ base ending] (re-matches #"(?s)(.*?)(\.[^.]{1,8})?" (clean (or name "")))
        base (subs base 0 (min 100 (count base)))]
    (if (str/blank? base)
      (str (.format (java.time.format.DateTimeFormatter/ofPattern "HH.mm") at) " " label " " (clean author) (or ending extension))
      (str base (or ending extension)))))

(defn- written-down
  "What is said in these bytes, as stretches, or nil if nothing is."
  [{:keys [transcribe-file]} bytes]
  (try (let [{:keys [chunks error]} (transcribe-file bytes)]
         (if (= :busy error) (throw (ex-info "busy" {:reason :busy}))
           (not-empty (vec (remove (comp str/blank? :text) chunks)))))
       (catch InterruptedException e (throw e))
       (catch Exception e
         (case (:reason (ex-data e))
           :busy (throw e)
           :sound nil
           (throw (ex-info "A file from Telegram was not written down" {:reason :speech} e))))))

(defn- page-command [id] (str (hasch/uuid [::page id])))

(defn- owner-of "Who connected the group, so files are kept with their rights." [{:keys [external]}] (str (get-in @(:state external) [:audience :owner])))

(defn- again!
  "What may work the next time is tried again."
  [{:keys [error] :as came}]
  (when (#{:conflict :stale :unavailable :space} error) (throw (ex-info "A file was not saved" {:reason error})))
  came)

(defn- paused! "After a pause this goes on." [{:keys [external] :as host}]
  (when (and (:path @(:state external)) (not (going? host))) (throw (ex-info "The connection was paused" {:reason :paused}))))

(defn- save-page! [host person room memory id path chunks still?]
  (let [{:keys [link]} (again! (ops/keep-file! host (owner-of host) {:author person :room room :memory memory :still? still? :command (page-command id) :path (or (writing-down/page-path path) (str path " transcript.md"))
                                                          :bytes (.getBytes ^String (writing-down/page path chunks) "UTF-8")}))]
    link))

(defn- entry! [s id f] (update s :inbox (partial mapv #(if (= id (:id %)) (f %) %))))

(def ^:private inline "How much of a voice message a post has room for." 2400)

(defn- take-over!
  "The file of one waiting message, saved in the Memory of the room by its author. The message
   itself waits for that, and a voice message also for its words."
  [{:keys [external transcribe-file] :as host} {:keys [id link file at author sender saving wordless?]}]
  (let [{:keys [audience token]} @(:state external) room (str (:room audience)) person (str (:person link))
        when-sent (.atZone (java.time.Instant/ofEpochMilli at) (java.time.ZoneId/systemDefault))
        ready! (fn [rest & [kept]]
                 (change-state! host
                   (fn [s]
                     (if (some #(= id (:id %)) (:inbox s))
                       (cond-> (entry! s id #(-> % (dissoc :file :saving) (assoc :rest rest)))
                         kept (update :kept (fnil conj []) kept))
                       ;; Its author asked to be forgotten meanwhile.
                       (cond-> s kept (forget [kept])))))
                 ;; The connection was erased meanwhile, and with it the list of what is to go.
                 (when (and kept (nil? (:path @(:state external))))
                   (again! (ops/forget-file! host (str (:owner audience)) (assoc kept :room room)))))
        ;; Asked at the last moment, as all of this takes time.
        still? #(let [s @(:state external)]
                  (and (going? host) (some (comp #{id} :id) (:inbox s)) (valid? @(:organization host) s link)))
        failed! #(ready! (str "[" (or (:name file) (:label file)) " " %1 "]") %2)]
    (if (> (or (:size file) 0) media/max-fetched)
      (failed! (:too-large problems) nil)
      (let [{:keys [bytes extension]} ((:fetch (:telegram-files host)) token (:id file))]
        (if-not bytes
          (failed! (:too-large problems) nil)
          (let [spoken (when (and (:spoken? file) transcribe-file (not wordless?)) (written-down host bytes))
                path (str "Telegram/" (.format when-sent (java.time.format.DateTimeFormatter/ISO_LOCAL_DATE)) "/" (file-name file extension author when-sent))
                command (str (hasch/uuid [::file id]))
                place (or saving (ops/place-file host (owner-of host) {:room room :path path :bytes bytes}))
                ;; This is known before the file is there, so that /forget finds it after any interruption.
                saving (merge place {:entry id :by sender :person person :command command :page (page-command id)})
                _ (when-not (:error place) (change-state! host entry! id #(assoc % :saving saving)))
                ;; The same file is about to be erased, so this waits for that.
                _ (when (some (every-pred :new? (same-file saving)) (:forget @(:state external))) (throw (ex-info "busy" {:reason :busy})))
                {:keys [error path] named :link} (if (:error place) place
                                                   (ops/keep-file! host (owner-of host) (merge place {:author person :room room :command command :path path :bytes bytes :still? still?})))]
            (when error (paused! host))
            (when (not= :space error) (again! {:error error}))
            (if error
              ;; Its bytes can be there all the same.
              (failed! (get problems error "could not be taken over") (when-not (:error place) saving))
              (let [words (str/join " " (map :text spoken))
                    long? (> (count words) inline)
                    page (when long? (try (save-page! host person room (:memory place) id path spoken still?)
                                      ;; It is written later, as for other recordings.
                                      (catch clojure.lang.ExceptionInfo _ :later)))
                    named-page (when (string? page) page)]
                (ready! (lines (when spoken (if long? (str (subs words 0 inline) "…") words)) named named-page)
                        (cond-> (assoc saving :path path)
                          (or (= :later page) (and (:sound? file) (not (:spoken? file)) transcribe-file)) (assoc :unwritten true)))))))))))

(defn- write-down!
  "A page with what is said in a longer recording, named under the message that brought it."
  [{:keys [external] :as host} {:keys [entry person memory path post] :as row}]
  (let [room (str (get-in @(:state external) [:audience :room]))
        ;; Not somebody else's file that has its name by now.
        bytes (ops/kept-bytes host person (assoc row :room room))
        still? #(and (going? host) (some (comp #{entry} :entry) (:kept @(:state external)))
                     (some? (ops/kept-file host person (assoc row :room room))))
        spoken (when bytes (written-down host bytes))
        page (when spoken (save-page! host person room memory entry path spoken still?))]
    (when (and spoken (nil? page)) (paused! host))
    (when (and page post)
      (locking (:fence host)
        (when-let [now (get (ops/words host person room [post]) post)]
          (when-not (names? now page)
            (again! (ops/invoke! host person :change-message {:room room :command (str (hasch/uuid [::written entry])) :message post :text (lines now page)}))))))
    ;; Only now is it done.
    (change-state! host
      (fn [s]
        (if (some #(= entry (:entry %)) (:kept s))
          (-> s (update :kept (partial mapv #(cond-> % (= entry (:entry %)) (dissoc :unwritten))))
              (update :posts (partial mapv #(cond-> % (and page (= post (:post %)) (not (names? (:rest %) page))) (update :rest lines page)))))
          ;; Forgotten meanwhile, perhaps before the page was there.
          (cond-> s page (forget [(select-keys row [:memory :page])])))))))

(defn- forget! [{:keys [external] :as host} {:keys [id] :as row}]
  (let [{:keys [audience forget]} (or (change-state! host handed-on id) @(:state external))
        row (or (some #(when (= id (:id %)) %) forget) row)
        {:keys [error]} (ops/forget-file! host (str (:owner audience)) (assoc row :room (str (:room audience))))]
    (when error (throw (ex-info "A file was not taken away" {:reason error})))
    (change-state! host (without-id :forget id))))

(defn- work!
  "Let `f` do what `pick` finds in the state, one after the other in the background, unless the worker
   of this kind is at it still. What fails is tried again up to `limit` times, then `give-up!` gets
   it with the reason, if there is one."
  [{:keys [external ^java.util.concurrent.ExecutorService executor] :as host} kind pick f & [give-up! limit]]
  (let [{:keys [busy tries state now]} external
        ;; Only who has the slot looks, so nobody begins again with what was just done.
        next! (fn [] (when-let [{:keys [entry id] :as row} (pick @state)]
                       (let [k [kind (or id entry)]] (when (<= (:after (get @tries k) 0) (now)) [k row]))))
        run! (fn [[k row]]
               (try (f row) (swap! tries dissoc k) true
                    (catch InterruptedException _ nil)
                    (catch Exception e
                      (let [{:keys [reason error_code]} (ex-data e) n (:n (get @tries k) 0)]
                        (cond
                          (= :busy reason) nil
                          (and give-up! (or (<= (or limit 3) n) (= 400 error_code))) (do (swap! tries dissoc k) (give-up! row reason) nil)
                          :else (do (swap! tries assoc k {:n (inc n) :after (+ (now) (min 3600000 (* 5000 (bit-shift-left 1 (min n 12)))))})
                                    (log/warn ::file "A file of a Telegram group has to wait" {:kind kind :reason reason :code error_code :error (class e)})
                                    nil))))))]
    (when-not (contains? (first (swap-vals! busy conj kind)) kind)
      (if (next!)
        (.submit executor ^Runnable (fn [] (try (loop [] (when-let [found (when (locking (:fence host) (or (= :forget kind) (going? host))) (next!))]
                                                           (when (run! found) (recur))))
                                                (finally (swap! busy disj kind)))))
        (swap! busy disj kind)))))

(defn- files! [{:keys [external] :as host}]
  (work! host :take #(first (filter :file (:inbox %))) (partial take-over! host)
         (fn [{:keys [id file saving]} reason]
           (change-state! host
             (fn [s]
               (if (= :speech reason)
                 ;; Better without its words than not at all.
                 (entry! s id #(assoc % :wordless? true))
                 (cond-> (entry! s id #(-> (dissoc % :file :saving) (assoc :rest (str "[" (or (:name file) (:label file)) " could not be taken over]"))))
                   saving (forget [saving])))))))
  (work! host :write (fn [s] (first (filter #(and (:unwritten %) (:post %)) (:kept s)))) (partial write-down! host)
         (fn [{:keys [entry]} _] (change-state! host update :kept (partial mapv #(cond-> % (= entry (:entry %)) (dissoc :unwritten)))))
         ;; The speech program can be away for some hours.
         12)
  (work! host :forget (fn [s] (first (sort-by #(get-in @(:tries external) [[:forget (:id %)] :after] 0) (:forget s)))) (partial forget! host)))

(defn- deliver!
  "A file that somebody attached in the room, after the message that names it."
  [{:keys [external] :as host} {:keys [id post person link message thread] :as parcel}]
  (let [room (str (get-in @(:state external) [:audience :room]))
        taken (without-id :parcels id)
        ;; The message can have been changed since.
        named? #(names? (get (ops/words host person room [post]) post) link)
        {:keys [name size] :as file} (when (named?) (ops/linked-file host person room link))]
    (cond
      (nil? file) (change-state! host taken)
      (> size media/max-sent) (change-state! host #(tell (taken %) (:chat %) (str name " is too large for Telegram. It is in Simmis.") {:message message :thread thread}))
      :else (send! host (assoc parcel :file file) #(when (named?) (taken %))))))

(defn- follow!
  "A request from the group: show that it is worked on, and say if nothing comes of it."
  [{:keys [external] :as host} {:keys [run person message thread unaddressed?]}]
  (let [{:keys [audience chat token]} @(:state external)
        {:keys [status published? silent?]} (ops/run-of host person (str (:room audience)) run)
        over (fn [s] (update s :asked (partial filterv #(not= run (:run %)))))]
    (cond
      (#{:queued :running :stopping} status) (api! token "sendChatAction" {:chat_id chat :action "typing"})
      (or published? silent? (nil? status) (and unaddressed? (not (#{:queued :running :stopping} status)))) (change-state! host over)
      (not= :completed status) (change-state! host #(tell (over %) chat "That did not work. The room in Simmis shows what happened."
                                                          {:message message :thread thread})))))

(defn begun
  "What a connection starts with: nothing that was said before goes out, and the group is told."
  [{:keys [audience chat handle] :as s} host]
  (let [room (:room audience)
        {:keys [position change]} (ops/said host (str (:owner audience)) (str room) nil)]
    ;; What was sent before a pause can have been corrected or deleted since.
    (-> (assoc s :position position)
        (update :change #(if (seq (:posts s)) % change))
        (update :out #(or % #{}))
        (tell chat (str "This group is now connected to the room “" (org/title @(:organization host) room) "” in Simmis. What is written here also appears there and is kept, and what is said in the room appears here."
                        "\n\nWhoever links their Telegram account in Simmis writes there under their own name. Their files and voice messages are then kept, too, and "
                        (when (:transcribe-file host) "written down, and ") "the assistants of the room can read all of it."
                        "\n\nSend /forget" handle " to remove your messages from Simmis and to be left out.")))))

(defn drive!
  "One round over what waits in either direction. Only this worker sends."
  [{:keys [fence external organization] :as host}]
  (locking fence
    (when (:path @(:state external))
      ;; After a pause, too. Nobody expects that what was said meanwhile goes out.
      (when (and (going? host) (nil? (:position @(:state external)))) (act host begun host))
      (act host (fn [{:keys [sending delivering] :as s}]
                  (let [now ((:now external))]
                    (cond-> (-> (lasting-claims s) (update :links #(into {} (filter (fn [[_ link]] (valid? @organization s link))) %)))
                      ;; Nobody wrote down what became of it, so it is not sent again.
                      (and delivering (not (contains? @(:busy external) :send))) (-> (dissoc :delivering) (uncertain (:post delivering)))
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
    (files! host)
    ;; A file that is on its way holds up what comes after it, so that the order stays.
    (run! (partial say! host) (take-while (complement :file) inbox))
    (when (may-send?)
      (doseq [row notices :when (may-send?)] (send! host row (without-id :notices (:id row))))
      (run! (partial follow! host) asked)
      (loop [left 20]
        (when (and (pos? left) (may-send?) (pass-on! host)) (recur (dec left))))
      ;; A file can take minutes, and other rooms wait for this worker.
      (when (may-send?)
        (work! host :send #(when (>= ((:now external)) (or (:wait-until %) 0)) (first (:parcels %))) (partial deliver! host) (fn [{:keys [id]} _] (change-state! host (without-id :parcels id)))))
      (let [latest (:change (ops/said host (str (:owner audience)) (str (:room audience)) nil))]
        (when (and (not= change latest) (may-send?)) (correct! host latest))))))
