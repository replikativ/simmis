(ns is.simm.desktop.telegram-connection
  "The dedicated bot of one room: pairing it with a group, its receiver, and the end of both."
  (:require [clojure.string :as str]
            [dvergr.channels.telegram :as tg]
            [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.telegram :as telegram]
            [is.simm.desktop.telegram-bridge :as bridge]
            [replikativ.logging :as log]))

(def ^:private pairing-lasts 600000)

(defn- manager? [db person]
  (org/can? db person :manage-people :organization))

(defn available [host]
  {:phase :empty :voice? (boolean (:transcribe-file host))})

(defn- valid-path? [db {:keys [path audience]}]
  (try
    (= (:generation path) (:generation (org/conversation-path db (:owner audience)
                                            (parse-uuid (:memory path)) audience {:standing? true})))
    (catch clojure.lang.ExceptionInfo _ false)))

(defn- heir
  "The basis on which this person can go on with a history that lost its owner, or nil.
   They have to own the room now and be an admin."
  [db person {:keys [audience path] :as s}]
  (when (and (not (valid-path? db s)) (manager? db person)
             ;; Detached means erased, not handed on.
             (org/conversation? db (:room audience) (parse-uuid (:memory path))))
    (try (org/room-audience db person (:room audience) :members)
         (catch clojure.lang.ExceptionInfo _ nil))))

(defn settings
  "Management for the room owner and connection status for its readers."
  [{:keys [organization external] :as host} actor directory]
  (let [db @organization
        person (parse-uuid actor)
        {:keys [phase audience handle version reason token path title] :as s} @(:state external)
        room (some-> (:room audience) str)
        manager (manager? db person)
        shared {:phase phase :by (org/person-name organization (str (:owner audience))) :room room :handle handle :title title}
        owned (assoc shared :owner? true :kept? (some? path) :version version :reason reason :token? (some? token)
                     ;; The receiver that was told to stop has not finished yet.
                     :stopping? (and (= :paused phase) (some? @(:worker external))))]
    (cond
      (nil? audience) (when (and manager (= phase :empty) (nil? @(:worker external)))
                        (assoc (available host) :reason reason))
      (and path (= :paused phase) (heir db person s)) (assoc owned :stale? true)
      (and (= person (:owner audience)) (org/can? db person :manage [:room (:room audience)])) owned
      (and (#{:bound :paused} phase) (some #(= room (:id %)) directory)) shared)))

(defn- authorized? [{:keys [external fence] :as host} lease]
  (locking fence
    (let [{:keys [path audience] :as s} @(:state external) db @(:organization host)]
      (and (= lease (:lease s)) (not @(:stopping external)) (manager? db (:owner audience))
           (if path (valid-path? db s) (source/current? host s))))))

(defn- refused!
  "Say in Simmis why the command in the group did not connect it."
  [{:keys [external fence notify!] :as host} lease problem]
  (locking fence
    (when (authorized? host lease)
      (swap! (:state external) assoc :problem problem)
      (notify!))))

(defn- verify-admin! [{:keys [external] :as host} lease token {:keys [message] :as update}]
  (let [chat (get-in message [:chat :id])
        title (get-in message [:chat :title])
        s @(:state external)]
    (when (and (telegram/pair-request? s update) (authorized? host lease))
      (cond
        (or (:sender_chat message) (not (false? (get-in message [:from :is_bot])))) (refused! host lease :anonymous)
        (not (and (string? title) (<= 1 (count title) 128))) nil
        (not (#{"member" "administrator"} (:status (tg/api-call token "getChatMember" {:chat_id chat :user_id (:bot s)})))) (refused! host lease :not-member)
        (not-any? #(and (#{"creator" "administrator"} (:status %)) (= (get-in message [:from :id]) (get-in % [:user :id])))
                  (tg/api-call token "getChatAdministrators" {:chat_id chat})) (refused! host lease :not-admin)
        :else (when (authorized? host lease) (telegram/confirm-group! host update))))))

(defn- verify-connection! [{:keys [state]} running?]
  (let [{:keys [chat path token bot handle]} @state
        me (when (and token (running?)) (tg/api-call token "getMe" {}))]
    (when-not (and (true? (:is_bot me)) (= bot (:id me)) (= handle (str "@" (:username me)))
                   (true? (:can_read_all_group_messages me))
                   (running?) (= "" (:url (tg/api-call token "getWebhookInfo" {})))
                   (or (not path)
                       (and (running?) (#{"member" "administrator"} (:status (tg/api-call token "getChatMember" {:chat_id chat :user_id bot}))))))
      (throw (ex-info "Bot configuration or membership changed" {})))))

(defn- listen! [{:keys [external fence notify!] :as host} lease]
  (let [{:keys [state]} external
        running? #(authorized? host lease)]
    (verify-connection! external running?)
    (locking fence
      (when (running?)
        (if (:path @state)
          (source/publish! external (assoc @state :phase :bound :online? true))
          (swap! state assoc :phase :waiting))
        (notify!)))
    (tg/receive-updates!
      (:token @state) {:allowed-updates ["message" "edited_message" "my_chat_member"]
                       :running? running?
                       :handle! (fn [u]
                                  (when (running?)
                                    (if (= :waiting (:phase @state))
                                      (verify-admin! host lease (:token @state) u)
                                      (telegram/receive! host u))
                                    ;; Consume only after publication or deliberate exclusion.
                                    :ack))})))

(defn- end! [{:keys [external fence] :as host} lease reason]
  (locking fence
    (let [{:keys [state worker]} external]
      (when (= lease (:lease @state))
        (try (if (:path @state) (source/pause! host) (source/withdraw! host reason))
             (finally (when-let [^Thread thread @worker] (.interrupt thread))))))))

(defn- why
  "Why a connection ended by itself. A pairing whose time ran out is the most frequent reason."
  [{:keys [now]} {:keys [until path]}]
  (if (and (not path) until (<= until (now))) :expired :ended))

(defn- run-bot! [{:keys [external fence notify!] :as host} lease]
  (let [{:keys [state worker stopping]} external
        result (try (listen! host lease) :ended
                    (catch InterruptedException _ :ended)
                    ;; Provider exceptions may include the bot token.
                    (catch Exception e
                      (log/warn ::stopped "The Telegram bot of a room stopped" {:error (class e) :code (:error_code (ex-data e))})
                      :failed))]
    (locking fence
      (try
        (when (and (= lease (:lease @state)) (not @stopping))
          (if (:path @state) (source/pause! host)
            (source/withdraw! host (if (= :ended result) (why external @state) result))))
        (finally
          (reset! (:polling external) nil)
          (reset! worker nil)
          (when-not (or @stopping (= :paused (:phase @state)))
            (reset! state {:phase :empty :reason (or (:reason @state) result)}))
          (notify!))))))

(defn- launch! [{:keys [external notify!] :as host} s]
  (let [lease (random-uuid)
        thread (.unstarted (Thread/ofVirtual) ^Runnable #(run-bot! host lease))]
    (reset! (:state external) (assoc (dissoc s :reason) :lease lease :version (str (random-uuid)) :phase :starting))
    (reset! (:polling external) (:bot s))
    (reset! (:worker external) thread)
    (.start thread)
    (notify!)
    {:changed true :room (str (get-in s [:audience :room]))}))

(defn- connect! [{:keys [external organization fence transcribe-file] :as host}
                 actor {:keys [room token voice?]} active?]
  (let [owner (parse-uuid actor)
        id (when (string? room) (parse-uuid room))
        {:keys [state now worker]} external
        available? #(and (active?) (manager? @organization owner) (nil? @worker) (= :empty (:phase @state)))
        audience (locking fence (when (and (available?) id)
                                  (try (org/room-audience @organization owner id :members)
                                       (catch clojure.lang.ExceptionInfo _ nil))))]
    (if-not (and audience (or (false? voice?) (and (true? voice?) transcribe-file))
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
              (if (and (available?)
                       (not-any? #(and (:managed? %) (= id (or (some-> % :polling deref) (:bot @(:state %)))))
                                 (vals @(:connections host)))
                       (= audience (org/room-audience @organization owner (:room audience) :members)))
                (launch! host {:bot id :handle (str "@" username) :token token :voice? voice?
                               :active? active? :audience audience :challenge (str (random-uuid))
                               :until (+ (now) pairing-lasts)})
                {:error :changed}))))
        (catch Exception e
          (log/warn ::unavailable "Telegram did not accept a bot" {:error (class e) :code (:error_code (ex-data e))})
          {:error (if (#{401 404} (:error_code (ex-data e))) :invalid :unavailable)})))))

(defn- erase! [{:keys [external notify!] :as host}]
  (when-let [^Thread thread @(:worker external)] (.interrupt thread))
  (source/withdraw! host)
  (reset! (:state external) {:phase :empty})
  (notify!)
  {:changed true})

(defn- take-over!
  "The owner of the room goes on with the history. The bot belonged to somebody else, so its token goes."
  [{:keys [external organization] :as host} person audience]
  (let [{:keys [path]} @(:state external)
        {:keys [room]} audience
        memory (random-uuid)
        detached (parse-uuid (:memory path))]
    (org/change! organization person {:op :attach-conversation :room room :command memory})
    (let [generation (:generation (org/conversation-path @organization person memory audience {:standing? true}))]
      ;; Nothing that waited for the previous owner goes out.
      (swap! (:state external) dissoc :links :codes :inbox :again :notices)
      (swap! (:state external) assoc :audience audience
             :path {:memory (str memory) :room (str room) :generation generation})
      (source/pause! host {:forget-token? true})
      (when (org/conversation? @organization room detached)
        (org/change! organization person {:op :detach :command (random-uuid) :room room :memory detached}))
      {:changed true})))

(defn change! [{:keys [external fence organization] :as host} actor {:keys [action path token message page] :as data} active?]
  (if (= :connect action)
    (connect! host actor data active?)
    (locking fence
      (let [{:keys [state worker]} external
            {:keys [phase lease version audience bot] :as s} @state
            room (:room audience) person (parse-uuid actor) db @organization
            ;; Not somebody who has handed the room on since.
            owner? (and (= person (:owner audience)) (org/can? db person :manage [:room room]))
            heir (when (and (:path s) (= :paused phase)) (heir db person s))
            again (or (some-> token str/trim) (:token s))]
        (cond
          (not (and (active?) (= path {:room (str room) :version version}))) {:error :denied}
          (and (= action :cancel) owner? lease (not (:path s))) (do (end! host lease :cancelled) {:changed true})
          (not (:path s)) {:error :denied}
          (#{:link :unlink} action) (if (source/admitted host person) (bridge/change! host actor data) {:error :denied})
          (not (or heir owner?)) {:error :denied}
          (= action :erase) (erase! host)
          (= action :take-over) (if heir (take-over! host person heir) {:error :denied})
          (not owner?) {:error :denied}
          (= action :checked) (bridge/change! host actor data)
          (= action :disconnect) (do (when lease (end! host lease :cancelled))
                                     (source/pause! host {:forget-token? true})
                                     {:changed true})
          (= action :erase-person) (if (valid-path? db s) (telegram/erase-person! host s {:message message :page page}) {:error :denied})
          (and (= action :resume) (= phase :paused) (nil? @worker) (manager? db person) (valid-path? db s))
          (if (and (string? again) (re-matches #"[0-9]{1,16}:[A-Za-z0-9_-]{12,128}" again) (str/starts-with? again (str bot ":")))
            (launch! host (assoc s :token again))
            {:error :invalid})
          :else {:error :denied})))))

(defn sweep! [{:keys [external fence organization] :as host}]
  (locking fence
    (let [{:keys [state stopping]} external
          {:keys [lease path] :as s} @state]
      (cond
        @stopping nil
        ;; Somebody detached the selection or deleted the room, and with it this history.
        (and path (not (org/conversation? @organization (get-in s [:audience :room]) (parse-uuid (:memory path))))) (erase! host)
        (and lease (not (authorized? host lease))) (end! host lease (why external s))))))

(defn start! [{:keys [fence] :as host} saved]
  (let [host (update host :external assoc :worker (atom nil) :stopping (atom false) :polling (atom nil))]
    (when saved
      (locking fence
        (if (and (valid-path? @(:organization host) saved) (:token saved)
                 (manager? @(:organization host) (get-in saved [:audience :owner])))
          (launch! host saved)
          (reset! (get-in host [:external :state]) (-> (dissoc saved :position) (assoc :phase :paused :version (str (random-uuid))))))))
    host))
