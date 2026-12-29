(ns is.simm.desktop.telegram-connection
  "One dedicated bot. The temporary receiver and the standing group use
   the same admin challenge, worker, room authority and withdrawal."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.channels.telegram :as tg]
            [is.simm.desktop.bot-token :as bot-token]
            [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.telegram :as telegram]
            [is.simm.desktop.telegram-ask :as ask])
  (:import [java.util.concurrent ExecutorService]))

(defn- ready [reason]
  {:phase :ready :reason reason :version (str (random-uuid))})

(defn configuration [reviewers {:keys [room bot handle token-file] :as config}]
  (when config
    (when-not (and (= 1 (count reviewers)) (= #{:room :bot :handle :token-file} (set (keys config)))
                   (string? room) (parse-uuid room) (pos-int? bot)
                   (string? handle) (re-matches #"(?i)@[a-z0-9_]{2,29}bot" handle)
                   (string? token-file) (.isAbsolute (io/file token-file)))
      (throw (ex-info "SIMMIS_TELEGRAM requires a paired owner, room UUID, numeric bot ID, @handle and absolute token-file" {})))
    {:room (parse-uuid room) :owner (parse-uuid (ffirst reviewers)) :bot bot :handle handle
     :token-file token-file :provider "Telegram" :live? true :state (atom (ready nil))
     :now #(System/currentTimeMillis)}))

(defn- credential [{:keys [token-file bot]}]
  (when-let [token (bot-token/read-token token-file)]
    (when (and (str/starts-with? token (str bot ":")) (re-matches #"[0-9]+:[A-Za-z0-9_-]{12,128}" token))
      token)))

(defn- manager? [db person]
  (org/can? db person :manage-people :organization))

(defn- valid-path? [db {:keys [path audience keep?]}]
  (try
    (= (:generation path) (:generation (org/conversation-path db (:owner audience)
                                            (parse-uuid (:memory path)) audience {:standing? keep?})))
    (catch clojure.lang.ExceptionInfo _ false)))

(defn- heir
  "The basis on which this person can go on with a kept history that lost its owner, or nil.
   They have to own the room now and be an admin."
  [db person {:keys [audience path] :as s}]
  (when (and (not (valid-path? db s)) (manager? db person)
             ;; Detached means erased, not handed on.
             (org/conversation? db (:room audience) (parse-uuid (:memory path))))
    (try (org/room-audience db person (:room audience) :members)
         (catch clojure.lang.ExceptionInfo _ nil))))

(defn settings
  "What a person sees of the one connection of this server. Its owner manages it. The readers of
   its room see it once it is attached. Other admins see that it is taken, but not by which room."
  [{:keys [organization external transcribe-file telegram-agent]} actor directory]
  (when (:managed? external)
    (let [db @organization
          person (parse-uuid actor)
          {:keys [phase audience handle version reason keep? token path]} @(:state external)
          room (some-> (:room audience) str)
          manager (manager? db person)
          by {:phase phase :by (org/person-name organization (str (:owner audience)))}
          kept (when keep? {:keep? true :token? (some? token) :reason reason
                              ;; The receiver that was told to stop has not finished yet.
                              :stopping? (and (= :paused phase) (some? @(:worker external)))})]
      (cond
        (= phase :locked) (when manager {:phase :locked})
        (nil? audience) (when (and manager (= phase :empty) (nil? @(:worker external)))
                          {:phase phase :reason reason :voice? (boolean transcribe-file) :assistant? (boolean telegram-agent)})
        (and keep? path (= :paused phase) (heir db person @(:state external)))
        (merge by kept {:owner? true :stale? true :room room :handle handle :version version})
        (and (= person (:owner audience)) (org/can? db person :manage [:room (:room audience)])) (merge by kept {:owner? true :room room :handle handle :version version})
        (and (#{:bound :paused} phase) (some #(= room (:id %)) directory)) (merge by (select-keys kept [:keep?]) {:room room :handle handle})
        manager by))))

(defn- authorized? [{:keys [external fence] :as host} lease]
  (locking fence
    (let [s @(:state external)]
      (and (= lease (:lease s)) (not @(:stopping external))
           (or (not (:managed? external))
               (manager? @(:organization host) (get-in s [:audience :owner])))
           (cond
             (not (:path s)) (source/current? host s)
             (:managed? external) (valid-path? @(:organization host) s)
             :else (some? (source/admitted host (:owner external))))))))

(defn- verify-admin! [{:keys [external fence] :as host} lease token {:keys [message] :as update}]
  (let [chat (get-in message [:chat :id])
        title (get-in message [:chat :title])
        admin (get-in message [:from :id])]
    (when (and (telegram/pair-request? @(:state external) update (:handle external))
               (string? title) (<= 1 (count title) 128)
               (authorized? host lease)
               (= "member" (:status (tg/api-call token "getChatMember" {:chat_id chat :user_id (:bot external)})))
               (authorized? host lease)
               (some #(and (#{"creator" "administrator"} (:status %))
                           (= admin (get-in % [:user :id])))
                     (tg/api-call token "getChatAdministrators" {:chat_id chat})))
      (locking fence
        (when (authorized? host lease)
          (telegram/confirm-group! (update-in host [:external] assoc :chat chat :admin admin)
                                   (:bot external) update))))))

(defn- verify-connection! [{:keys [managed? bot handle state]} token running?]
  (let [me (when (and token (running?)) (tg/api-call token "getMe" {}))
        {:keys [chat path]} @state]
    (when-not (and (true? (:is_bot me)) (= bot (:id me)) (= handle (str "@" (:username me)))
                   (= (boolean managed?) (true? (:can_read_all_group_messages me)))
                   (running?) (= "" (:url (tg/api-call token "getWebhookInfo" {})))
                   (or (not path)
                       (and (running?) (= "member" (:status (tg/api-call token "getChatMember"
                                                                 {:chat_id chat :user_id bot}))))))
      (throw (ex-info "Bot configuration or membership changed" {})))))

(defn- listen! [{:keys [external fence notify!] :as host} lease]
  (let [{:keys [bot state managed?]} external
        token (if managed? (:token @state) (credential external))
        running? #(authorized? host lease)]
    (verify-connection! external token running?)
    (locking fence
      (when (running?)
        (if (:path @state)
          (source/publish! external (-> (source/prune ((:now external)) @state)
                                        (assoc :phase :bound :online? true)))
          (swap! state assoc :phase :waiting))
        (notify!)))
    (tg/receive-updates!
      token {:allowed-updates ["message" "edited_message" "my_chat_member"]
             :running? running?
             :handle! (fn [u]
                        (when (running?)
                          (if (= :waiting (:phase @state))
                            (verify-admin! host lease token u)
                            (telegram/receive! host bot u))
                          ;; Consume only after publication or deliberate exclusion.
                          :ack))})))

(defn- end! [{:keys [external fence] :as host} lease reason]
  (locking fence
    (let [{:keys [state worker]} external]
      (when (= lease (:lease @state))
        (try (if (and (:keep? @state) (:path @state))
               (source/pause! host)
               (source/withdraw! host reason))
             (finally (when-let [^Thread thread @worker] (.interrupt thread))))))))

(defn- run-bot! [{:keys [external fence notify!] :as host} lease]
  (let [{:keys [state worker managed? stopping]} external
        result (try (listen! host lease) :ended
                    (catch InterruptedException _ :ended)
                    ;; Provider exceptions may include the bot token.
                    (catch Exception _ :failed))]
    (locking fence
      (try
        (when (and (= lease (:lease @state)) (not @stopping))
          (if (and managed? (:path @state) (or (:keep? @state) (and (= result :failed) (authorized? host lease))))
            (source/pause! host)
            (source/withdraw! host result)))
        (finally
          (reset! worker nil)
          (when-not (or @stopping (= :paused (:phase @state)))
            (let [reason (or (:reason @state) result)]
              (reset! state (if managed? {:phase :empty :reason reason} (ready reason)))))
          (notify!))))))

(defn- launch! [{:keys [external notify!] :as host} s]
  (let [lease (random-uuid)
        selection (merge external (select-keys s [:bot :handle]) (select-keys (:audience s) [:owner :room]))
        thread (.unstarted (Thread/ofVirtual) ^Runnable #(run-bot! (assoc host :external selection) lease))]
    (reset! (:state external) (assoc s :lease lease :version (str (random-uuid)) :phase :starting))
    (reset! (:worker external) thread)
    (.start thread)
    (notify!)
    {:changed true :room (str (get-in s [:audience :room]))}))

(defn- connect! [{:keys [external organization fence transcribe-file telegram-agent reviewers] :as host}
                 actor {:keys [room token hours keep? voice? assistant?]} active?]
  (let [owner (parse-uuid actor)
        id (when (string? room) (parse-uuid room))
        {:keys [state now worker]} external
        available? #(and (:managed? external) (active?) (manager? @organization owner)
                         (nil? @worker) (= :empty (:phase @state)))
        policy (if keep? :members :fixed)
        audience (locking fence (when (and (available?) id)
                                  (try (org/room-audience @organization owner id policy)
                                       (catch clojure.lang.ExceptionInfo _ nil))))]
    (if-not (and audience (if (true? keep?) (nil? hours) (and (not keep?) (#{1 24 168} hours)))
                 (or (false? voice?) (and (true? voice?) transcribe-file))
                 (or (false? assistant?) (and (true? assistant?) telegram-agent))
                 (string? token) (re-matches #"[0-9]{1,16}:[A-Za-z0-9_-]{12,128}" token))
      {:error :invalid}
      (try
        (let [{:keys [id username is_bot can_read_all_group_messages]} (tg/api-call token "getMe" {})]
          (cond
            (not (and (true? is_bot) (pos-int? id) (str/starts-with? token (str id ":"))
                      (string? username) (re-matches #"(?i)[a-z0-9_]{2,29}bot" username))) {:error :invalid}
            (not (true? can_read_all_group_messages)) {:error :privacy}
            (not= "" (:url (tg/api-call token "getWebhookInfo" {}))) {:error :webhook}
            :else
            (locking fence
              (if (and (available?) (= audience (org/room-audience @organization owner (:room audience) policy)))
                (launch! host {:bot id :handle (str "@" username) :token token :hours hours :keep? (boolean keep?)
                               :voice? voice? :assistant? assistant? :terminal? (contains? reviewers actor)
                               :active? active? :audience audience :challenge (str (random-uuid))
                               :until (+ (now) 120000)})
                {:error :changed}))))
        (catch Exception _ {:error :unavailable})))))

(defn- erase! [{:keys [external notify!] :as host}]
  (when-let [^Thread thread @(:worker external)] (.interrupt thread))
  (source/withdraw! host)
  (reset! (:state external) {:phase :empty})
  (notify!)
  {:changed true})

(defn- take-over!
  "The owner of the room goes on with the history. The bot belonged to somebody else, so its token goes."
  [{:keys [external organization reviewers] :as host} person audience]
  (let [{:keys [path]} @(:state external)
        {:keys [room]} audience
        memory (random-uuid)
        detached (parse-uuid (:memory path))]
    (org/change! organization person {:op :attach-conversation :room room :command memory})
    (let [generation (:generation (org/conversation-path @organization person memory audience {:standing? true}))]
      ;; Who may ask from the group is decided again, as in the room itself.
      (swap! (:state external) dissoc :answers :links :codes :unanswered)
      (swap! (:state external) assoc :audience audience :terminal? (contains? reviewers (str person))
             :path {:memory (str memory) :room (str room) :generation generation})
      (source/pause! host {:forget-token? true})
      (when (org/conversation? @organization room detached)
        (org/change! organization person {:op :detach :command (random-uuid) :room room :memory detached}))
      {:changed true})))

(defn- change-kept!
  "Stopping the bot and erasing what it received are two decisions."
  [{:keys [external organization] :as host} actor {:keys [action token message page]} active?]
  (let [{:keys [state worker]} external
        {:keys [phase lease bot audience] :as s} @state
        person (parse-uuid actor)
        db @organization
        ;; Not somebody who has handed the room on since.
        owner? (and (= person (:owner audience)) (org/can? db person :manage [:room (:room audience)]))
        heir (when (= :paused phase) (heir db person s))
        again (or (some-> token str/trim) (:token s))]
    (cond
      (not (or heir owner?)) {:error :denied}
      (= action :erase) (erase! host)
      (= action :take-over) (if heir (take-over! host person heir) {:error :denied})
      (not owner?) {:error :denied}
      (= action :disconnect)
      (do (when lease (end! host lease :cancelled))
          (source/pause! host {:forget-token? true})
          {:changed true})
      (= action :erase-person)
      (if (valid-path? db s) (telegram/erase-person! host s {:message message :page page}) {:error :denied})
      (and (= action :resume) (= phase :paused) (nil? @worker) (manager? db person) (valid-path? db s))
      (if (and (string? again) (re-matches #"[0-9]{1,16}:[A-Za-z0-9_-]{12,128}" again) (str/starts-with? again (str bot ":")))
        (launch! host (-> s (dissoc :reason) (assoc :token again)))
        {:error :invalid})
      :else {:error :denied})))

(defn change! [{:keys [external fence organization] :as host} actor {:keys [action path] :as data} active?]
  (if (= :connect action)
    (connect! host actor data active?)
    (locking fence
      (let [{:keys [room owner state worker now managed?]} external
            {:keys [phase lease version audience] :as s} (some-> state deref)
            owner (or (:owner audience) owner)
            room (or (:room audience) room)]
        (cond
          (and managed? (:path s) (#{:answers :link :unlink} action))
          (if (and (active?) (= path {:room (str room) :version version}) (source/admitted host (parse-uuid actor)))
            (ask/change! host actor data (and (= actor (str owner)) (org/can? @organization owner :manage [:room room]))
                         (contains? (:reviewers host) actor))
            {:error :denied})
          (and (:keep? s) (:path s))
          (if (and (active?) (= path {:room (str room) :version version}))
            (change-kept! host actor data active?)
            {:error :denied})
          (not (and (:live? external) (= actor (str owner)) (active?)
                    (= #{:action :path} (set (keys data)))
                    (= path {:room (str room) :version version})))
          {:error :denied}
          (and managed? (= action :disconnect))
          (do (if lease (end! host lease :cancelled)
                  (do (source/withdraw! host) (reset! state {:phase :empty}) ((:notify! host))))
              {:changed true})
          (and managed? (= action :resume) (= phase :paused) (nil? @worker)
               (manager? @organization owner) (valid-path? @organization s))
          (launch! host s)
          (and (= action :cancel) lease (not (:path s)) (#{:starting :waiting :matched} phase))
          (do (end! host lease :cancelled) {:changed true})
          (and (= action :pair) (= :ready phase) (nil? @worker))
          (if-let [audience (try (org/room-audience @organization owner room)
                                 (catch clojure.lang.ExceptionInfo _ nil))]
            (launch! host {:active? active? :audience audience :challenge (str (random-uuid))
                           :until (+ (now) 120000) :expires (+ (now) 1800000)})
            {:error :denied})
          :else {:error :denied})))))

(defn- sweep! [{:keys [external fence organization notify!] :as host}]
  (locking fence
    (let [{:keys [state now]} external
          {:keys [lease phase path] :as s} @state]
      (cond
        @(:stopping external) nil
        ;; Somebody detached the selection or deleted the room, and with it this history.
        (and (:keep? s) path (not (org/conversation? @organization (get-in s [:audience :room]) (parse-uuid (:memory path)))))
        (erase! host)
        (and lease (not (authorized? host lease))) (end! host lease :ended)
        (and (:keep? s) (= :paused phase)) nil
        (and (= :paused phase) (not (and (valid-path? @organization s)
                                         (manager? @organization (get-in s [:audience :owner])))))
        (do (source/withdraw! host) (reset! state {:phase :empty}) (notify!))
        (and path (:managed? external))
        (let [clean (source/prune (now) s)]
          (when (not= s clean)
            (source/publish! external clean)
            (notify!)))))))

(defn start! [{:keys [fence] :as host} ^ExecutorService executor]
  (if-not (get-in host [:external :live?])
    host
    (let [worker (atom nil) stopping (atom false)
          host (update host :external assoc :worker worker :stopping stopping)
          {:keys [read! write!]} (:external host)]
      (when-let [s (when read!
                     (try (read!)
                          (catch Exception _
                            ;; A missing original key must not take other rooms
                            ;; offline or allow overwriting their locked snapshot.
                            (reset! (get-in host [:external :state]) {:phase :locked})
                            nil)))]
        (locking fence
          (cond
            (and (valid-path? @(:organization host) s)
                 (:token s)
                 (manager? @(:organization host) (get-in s [:audience :owner])))
            (launch! host s)
            (:keep? s) (reset! (get-in host [:external :state]) (assoc s :phase :paused :version (str (random-uuid))))
            :else (write! nil))))
      (when (:managed? (:external host))
        ;; Apart from the sweep, since it waits for Telegram and for the room.
        (.submit executor
                 ^Runnable
                 (fn []
                   (try
                     (while (not @stopping)
                       (Thread/sleep 2000)
                       (ask/drive! host))
                     (catch InterruptedException _ nil)))))
      (.submit executor
               ^Runnable
               (fn []
                 (try
                   (loop []
                     (Thread/sleep 2000)
                     (sweep! host)
                     (recur))
                   (catch InterruptedException _ nil)
                   (finally
                     (reset! stopping true)
                     (when-let [^Thread thread @worker]
                       (.interrupt thread)
                       (.join thread))))))
      host)))
