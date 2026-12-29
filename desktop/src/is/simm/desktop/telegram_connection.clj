(ns is.simm.desktop.telegram-connection
  "A dedicated bot for one room. Its token is opened only on the polling
   thread. The user grants a short-lived view, never a mailbox or an archive."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.channels.telegram :as tg]
            [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.telegram :as telegram])
  (:import [java.nio.file Files LinkOption OpenOption]
           [java.nio.file.attribute PosixFilePermissions]
           [java.util.concurrent ExecutorService]))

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
  (let [path (.toPath (io/file token-file))
        links (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])]
    (when (and (Files/isRegularFile path links)
               (= (Files/getOwner (.toPath (io/file "/proc/self")) (make-array LinkOption 0))
                  (Files/getOwner path links))
               (#{"rw-------" "r--------"} (PosixFilePermissions/toString (Files/getPosixFilePermissions path links))))
      (with-open [in (Files/newInputStream path (into-array OpenOption [LinkOption/NOFOLLOW_LINKS]))]
        (let [token (str/trim (String. (.readNBytes in 256) "US-ASCII"))]
          (when (and (str/starts-with? token (str bot ":")) (re-matches #"[0-9]+:[A-Za-z0-9_-]{12,128}" token))
            token))))))

(defn- authorized? [{:keys [external fence] :as host} lease]
  (locking fence
    (let [s @(:state external)]
      (and (= lease (:lease s))
           (if (= :bound (:phase s))
             (some? (source/admitted host (:owner external)))
             (source/current? host s))))))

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

(defn- listen! [{:keys [external fence notify!] :as host} lease]
  (let [{:keys [bot handle state]} external
        token (credential external)
        running? #(authorized? host lease)]
    (when-not (and token (running?)
                   (let [me (tg/api-call token "getMe" {})]
                     (and (true? (:is_bot me)) (= bot (:id me)) (= handle (str "@" (:username me)))
                          (not (:can_read_all_group_messages me))))
                   (running?) (= "" (:url (tg/api-call token "getWebhookInfo" {}))))
      (throw (ex-info "Dedicated privacy-enabled polling bot required" {})))
    (locking fence
      (when (running?)
        (swap! state assoc :phase :waiting)
        (notify!)))
    (tg/receive-updates!
      token {:allowed-updates ["message" "edited_message" "my_chat_member"]
             :running? running?
             :handle! (fn [u]
                        (when (running?)
                          (if (= :waiting (:phase @state))
                            (verify-admin! host lease token u)
                            (locking fence
                              (when (running?)
                                (telegram/receive! host bot u))))
                          ;; This is a temporary live view. Consume the event
                          ;; only after synchronous publication or exclusion.
                          :ack))})))

(defn- end! [{:keys [external fence] :as host} lease reason]
  (locking fence
    (let [{:keys [state worker]} external]
      (when (= lease (:lease @state))
        (try (source/withdraw! host reason)
             (finally (when-let [^Thread thread @worker] (.interrupt thread))))))))

(defn- run-bot! [{:keys [external fence notify!] :as host} lease]
  (let [{:keys [state worker]} external
        result (try (listen! host lease) :ended
                    (catch InterruptedException _ :ended)
                    ;; API exceptions can contain the token in a URL.
                    (catch Exception _ :failed))]
    (locking fence
      (try
        (when (= lease (:lease @state)) (source/withdraw! host result))
        (finally
          (reset! worker nil)
          (reset! state (ready (or (:reason @state) result)))
          (notify!))))))

(defn change! [{:keys [external fence notify!] :as host} actor {:keys [action path] :as data} active?]
  (locking fence
    (let [{:keys [room owner state worker now]} external
          {:keys [phase lease version]} (some-> state deref)]
      (cond
        (not (and (:live? external) (= actor (str owner)) (active?)
                  (= #{:action :path} (set (keys data)))
                  (= path {:room (str room) :version version})))
        {:error :denied}
        (and (= action :cancel) lease (#{:starting :waiting :matched} phase))
        (do (end! host lease :cancelled) {:changed true})
        (and (= action :pair) (= :ready phase) (nil? @worker))
        (if-let [audience (try (org/room-audience @(:organization host) owner room)
                               (catch clojure.lang.ExceptionInfo _ nil))]
          (let [id (random-uuid)
                thread (.unstarted (Thread/ofVirtual) ^Runnable #(run-bot! host id))]
            (reset! state {:phase :starting :version (str (random-uuid)) :lease id :active? active?
                           :audience audience :challenge (str (random-uuid))
                           :until (+ (now) 120000) :expires (+ (now) 1800000)})
            (reset! worker thread)
            (.start thread)
            (notify!)
            {:changed true})
          {:error :denied})
        :else {:error :denied}))))

(defn start! [host ^ExecutorService executor]
  (if-not (get-in host [:external :live?])
    host
    (let [worker (atom nil)
          host (assoc-in host [:external :worker] worker)
          state (get-in host [:external :state])]
      (.submit executor
               ^Runnable
               (fn []
                 (try
                   (loop []
                     (Thread/sleep 2000)
                     (when-let [lease (:lease @state)]
                       (when-not (authorized? host lease) (end! host lease :ended)))
                     (recur))
                   (catch InterruptedException _ nil)
                   (finally
                     (when-let [lease (:lease @state)] (end! host lease :ended))
                     (when-let [^Thread thread @worker] (.join thread))))))
      host)))
