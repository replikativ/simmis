(ns is.simm.desktop.chat.external
  "Another conversation that is shown in a room: its Telegram group, which is one with the main
   conversation, or a Slack channel, which can only be read. External text never enters the native
   formatter, composer, agent controls or room message actions."
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.icons :as icons]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- request! [{:keys [external pane]} dispatch! data]
  (dispatch! [:conversation-source pane
              (assoc data :path (select-keys external [:room :version]))]))

(defn origin
  "Where a message was written, when that was not here."
  [{:keys [provider title]}]
  (let [label (str "Written in " provider " · " title)]
    (el/span {:class "external-origin" :role "img" :title label :aria-label label} (icons/icon :sent))))

;; Settings

(defn- token-field []
  (el/input {:type "password" :name "token" :placeholder "BotFather token" :aria-label "Telegram bot token"
             :autocomplete "off" :maxlength 145 :required true}))

(defn- connect-form [{:keys [voice?]} room pending dispatch!]
  (el/div {:class "telegram-about"}
    (el/p {} "The main chat of this room and a Telegram group become one conversation. You need a bot of its own for this room:")
    (el/element :ol {}
      (el/li {} "In Telegram, write /newbot to @BotFather and choose a name.")
      (el/li {} "Write /setprivacy to @BotFather, choose the bot and then Disable, so that it hears the group.")
      (el/li {} "Paste here the token that @BotFather gave you."))
    (el/form {:class "settings-password" :autocomplete "off"
              :on-submit (fn [e]
                           (.preventDefault e)
                           (let [node (.-currentTarget e)
                                 data (js/FormData. node)]
                             (.reset node)
                             (dispatch! [:room-connection {:action :connect :room room
                                                           :token (str/trim (.get data "token"))
                                                           :voice? (.has data "voice")}])))}
      (token-field)
      (el/button {:type "submit" :disabled (boolean pending)} (if pending "Checking the bot…" "Connect Telegram"))
      (when voice? (el/label {} (el/input {:type "checkbox" :name "voice"}) " Write down voice messages, on this server")))))

(defn- kept-settings
  "Stopping the bot and erasing what it received are two decisions."
  [{:keys [phase token? stale? reason stopping?]} pending request!]
  (let [busy? (boolean (or pending stopping?))]
    (el/div {}
      (when (= phase :paused)
        (cond
          stale?
          (el/div {}
            (el/p {} "Whoever connected this group no longer owns this room or was suspended. Nobody sees the messages of the group until its owner takes the connection over.")
            (el/button {:class "desk-action" :disabled busy? :on-click #(request! {:action :take-over})} "Take over"))
          token?
          (el/div {}
            (el/p {} (if (= reason :removed) "The bot was removed from the group. Add it again, then reconnect."
                       "The connection was lost. Check that the bot is still in the group, then reconnect."))
            (el/button {:class "desk-action" :disabled busy? :on-click #(request! {:action :resume})} "Reconnect"))
          :else
          (el/form {:class "settings-password" :autocomplete "off"
                    :on-submit (fn [e]
                                 (.preventDefault e)
                                 (let [node (.-currentTarget e)
                                       token (str/trim (.get (js/FormData. node) "token"))]
                                   (.reset node)
                                   (request! {:action :resume :token token})))}
            (el/p {} "The bot is disconnected. Enter its token to go on with the same group.")
            (token-field)
            (el/button {:type "submit" :disabled busy?} "Reconnect"))))
      (when (and (not stale?) (or token? (not= phase :paused)))
        (el/button {:class "thread-action" :disabled busy?
                    :on-click #(when (js/confirm "Disconnect Telegram? What was said so far stays in this room.")
                                 (request! {:action :disconnect}))} "Disconnect Telegram"))
      (el/button {:class "thread-action" :disabled busy?
                  :on-click #(when (js/confirm "Disconnect Telegram and erase the messages that came from the group, for everyone? This cannot be undone. Messages of people who linked their account are their own and stay, and so does everything in Telegram.")
                               (request! {:action :erase}))} "Disconnect and erase"))))

(def ^:private ended
  {:expired "The time to add the bot to a group ran out. Connect it again."
   :failed "Telegram did not answer as expected. Check that nothing else uses this bot, then connect it again."
   :ended "The connection was ended because the room or your rights in it changed. Connect it again."})

(defn settings
  "Provider settings for this room. Only its owner changes them."
  [{:keys [connection connection-reply]} {:keys [id manage-room? personal?]} dispatch!]
  (let [{:keys [phase by room owner? handle title version reason kept?]} connection
        {:keys [pending error]} connection-reply
        here? (and (some? room) (= room id))
        may? (and manage-room? (not personal?))
        send! #(dispatch! [:room-connection (assoc % :path {:room room :version version})])
        request! #(send! {:action %})]
    (cond
      (= "Slack" (:provider connection))
      (el/section {:class "telegram-settings"}
        (el/h3 {} "Slack")
        (el/p {} (str handle " · Read only"))
        (case phase
          :ready (el/button {:class "desk-action" :disabled (boolean pending)
                             :on-click #(request! :pair)} "Connect Slack")
          :matched (el/p {} "Review the channel in Chat or cancel there.")
          :bound (el/p {} "Connected. Choose Detach in Chat to end access.")
          nil)
        (when (or error (= reason :failed)) (el/p {:role "alert"} "Check the Slack bot and channel membership.")))

      (and connection (or here? may?))
      (el/section {:class "telegram-settings"}
        (el/h3 {} "Telegram")
        (cond
          here?
          (el/div {}
            (el/strong {} (if kept? title handle))
            (el/span {} (str (case phase :paused " · Not connected" :bound " · Connected" " · Connecting")
                             " · Set up by " by (when kept? (str " · " handle))))
            (cond
              (and owner? kept?) (kept-settings connection pending send!)
              owner? (el/p {} "Go on in the chat of this room.")))
          (= phase :locked)
          (el/p {:role "alert"} "The saved Telegram connection could not be opened. Restore its original host key and restart Simmis.")
          :else (connect-form connection id pending dispatch!))
        (when may?
          (cond
            error
            (el/p {:role "alert"}
              (case error
                :privacy "This bot does not hear the group yet. Write /setprivacy to @BotFather, choose the bot and Disable, then try again."
                :webhook "Another program receives the messages of this bot. Use a bot of its own for this room."
                :invalid "Telegram does not know this token. Copy it again from @BotFather."
                :changed "This bot is already used for another room, or the room has just changed. Use a bot of its own for this room."
                :denied "Reload this page and try again."
                "Telegram cannot be reached now. Try again in a moment."))
            (not kept?) (when-let [text (ended reason)] (el/p {:role "alert"} text))))))))

;; In the room

(def ^:private pairing-problems
  {:not-admin "Only an admin of the group can connect it. Ask one of them to post the command below."
   :anonymous "Telegram did not say who posted that. Turn off “Remain anonymous” for yourself in the group, then try again."
   :not-member "The bot is not in that group, or its rights there are restricted. Remove it, then add it again."})

(defn- pairing [{:keys [external] :as state} pending dispatch!]
  (let [{:keys [phase pair-link pair-command problem title handle readers]} external
        cancel (el/button {:class "thread-action" :type "button" :disabled pending
                           :on-click #(request! state dispatch! {:action :cancel})} "Cancel")]
    (el/div {:class "telegram-about"}
      (case phase
        :waiting
        (el/div {:class "telegram-about"}
          (el/p {} "Add the bot to your group. If it is already there, remove it first, because Telegram applies its settings only when it is added.")
          (el/a {:class "desk-action" :href pair-link :target "_blank" :rel "noopener noreferrer"} "Choose the group in Telegram")
          (when problem (el/p {:role "alert"} (pairing-problems problem)))
          (el/element :details {:class "telegram-help"}
            (el/element :summary {} "Without the link")
            (el/p {} "Add the bot by hand and post this in the group, as one of its admins, within ten minutes.")
            (el/element :code {:class "telegram-command"} pair-command)))
        :matched
        (el/div {:class "telegram-about"}
          (el/strong {} (str "Connect this room with “" title "”?"))
          (el/p {} (str "Everything that is written in the main chat of this room from now on will be visible to everyone in this group. "
                        "What the group writes appears here, for " (str/join ", " readers)
                        " and whoever joins this room later. Threads and files stay in Simmis. The bot tells the group."))
          (el/button {:class "desk-action" :disabled pending :on-click #(request! state dispatch! {:action :attach})} "Connect"))
        (el/span {:role "status"} (str "Checking " handle "…")))
      cancel)))

(defn- linking
  "Whoever links their account writes in the group as themselves."
  [{:keys [external] :as state} pending dispatch!]
  (let [{:keys [link]} external]
    (cond
      (:linked? link)
      (el/p {} "Your Telegram account is linked: what you write there is yours here, and you can ask the assistants from there. "
        (el/button {:class "thread-action" :disabled pending :on-click #(request! state dispatch! {:action :unlink})} "Unlink"))
      (:url link)
      (el/p {} (el/a {:class "desk-action" :href (:url link) :target "_blank" :rel "noopener noreferrer"} "Open Telegram and press Start")
        " The link is yours alone and works for ten minutes.")
      :else
      (el/div {:class "telegram-about"}
        (el/p {} "Link your Telegram account, so that what you write there appears here under your name and you can ask the assistants from there. What you write there is then read by them, like everything in this room.")
        (el/button {:class "desk-action" :disabled pending :on-click #(request! state dispatch! {:action :link})} "Link my Telegram")))))

(defn- search-form [show!]
  (el/form {:class "external-search" :role "search"
            :on-submit (fn [e]
                         (.preventDefault e)
                         (let [text (str/trim (.get (js/FormData. (.-currentTarget e)) "query"))]
                           (when (<= 2 (count text)) (show! {:query text}))))}
    (el/input {:type "search" :name "query" :maxlength 100 :placeholder "Search messages from Telegram" :aria-label "Search messages from Telegram"})))

(defn- show-history! [{:keys [pane editor]} dispatch!]
  #(dispatch! [:editor pane (assoc editor :source-history %)]))

(defn- about
  "A small label in the heading. Everything about the group is behind it."
  [{:keys [external workspace pane] :as state} pending error dispatch!]
  (let [{:keys [title online? uncertain owner? pages]} external
        show! (show-history! state dispatch!)]
    (el/element :details {:class "telegram-help" :key "telegram"}
      (el/element :summary {}
        (el/span {:class "external-origin"} (icons/icon :sent))
        (str "Telegram · " title (cond (not online?) " · Not connected" (seq uncertain) " · Check")))
      (el/div {:class "telegram-about"}
        (el/p {} (if online? "The main chat is one conversation with this Telegram group. Everyone in the group reads what is written here. Threads stay in Simmis."
                   "The bot is not connected, so nothing goes to the group or comes from it. The owner of the room can reconnect it in Room settings."))
        (when (seq uncertain)
          (el/div {}
            (el/p {:role "alert"} (str (count uncertain) (if (= 1 (count uncertain)) " message" " messages")
                                       " may not have reached the group. Nothing is sent twice, so look in Telegram."))
            (mapv (fn [id]
                    (let [text (some #(when (= id (:id %)) (:text %)) (:chat workspace))]
                      (el/button {:key id :class "parent-preview" :on-click #(dispatch! [:window pane {:anchor id}])}
                        (if text (apply str (take 96 text)) "Show the message"))))
                  uncertain)
            (when owner?
              (el/button {:class "thread-action" :disabled pending
                          :on-click #(request! state dispatch! {:action :checked :seen (vec uncertain)})} "I checked Telegram"))))
        (when online? (linking state pending dispatch!))
        (search-form show!)
        (when (pos? pages)
          (el/button {:class "thread-action" :on-click #(show! {:page pages})} "Older messages from Telegram"))
        (when error (el/p {:role "alert"} "That did not work. Please try again."))))))

(defn controls [{:keys [external editor] :as state} dispatch!]
  (let [{:keys [provider title owner? memory room phase reason managed?]} external
        {:keys [pending error]} (:source-status editor)
        pending (boolean pending)]
    (cond
      (and managed? (:offer? external)) (pairing state pending dispatch!)
      managed? (about state pending error dispatch!)
      (= :ready phase) (when reason (el/span {:role "status"} "Slack access ended. Reconnect in Room settings."))
      (:offer? external)
      (el/div {:class "external-controls"}
        (el/span {} (str provider " · " title " via " (:handle external) " · Read only for " (str/join ", " (:readers external))))
        (el/button {:class "desk-action" :disabled pending :on-click #(request! state dispatch! {:action :attach})} "Attach channel")
        (el/span {} "Review in your terminal. Shows up to 15 recent public posts for 30 minutes. No thread replies or sending.")
        (el/button {:class "thread-action" :disabled pending :on-click #(request! state dispatch! {:action :cancel})} "Cancel")
        (when error (el/span {:role "alert"} "Attachment cancelled.")))
      :else
      (el/div {:class "external-controls"}
        (el/span {} (str provider " · " title " · Read only"))
        (when owner?
          (el/button {:class "thread-action"
                      :on-click #(when (js/confirm (str "Remove " title " from this room for everyone?"))
                                   (dispatch! [:act {:op :link-memory :mode "detach" :destination room :memory memory}]))}
            "Detach"))))))

(defn- message [source messages {:keys [author text time edited? id reply voice?]} & actions]
  (let [parent (when reply (some #(when (= reply (:id %)) %) messages))]
    (el/div {:key id :class "message-row external-message"}
      (el/span {:class "message-avatar" :aria-hidden "true"} (some-> author first str/upper-case))
      (el/div {}
        (el/strong {} author)
        (origin source)
        (el/element :time {:title (.toLocaleString (js/Date. time))}
          (.toLocaleTimeString (js/Date. time) js/undefined #js {:hour "2-digit" :minute "2-digit"}))
        (when edited? (el/element :small {} " · edited"))
        (when voice? (el/element :small {} " · voice message"))
        (when parent (el/p {:class "parent-preview"} (str "↳ " (:author parent) " · " (apply str (take 96 (:text parent))))))
        (el/div {:class "external-text"} text)
        (into [] (remove nil?) actions)))))

(defn- erase-author
  "For a person who can no longer ask the bot."
  [{:keys [external] :as state} {:keys [id author page]} dispatch!]
  (when (and (:managed? external) (:owner? external))
    (el/button {:class "thread-action erase-author"
                :on-click #(when (js/confirm (str "Erase everything from " author " in Simmis and stop showing their messages? This cannot be undone."))
                             (request! state dispatch! {:action :erase-person :message id :page page}))}
      (str "Erase all from " author))))

(defn interleaved
  "The room's own rows in their order, with those of the other conversation between them by time.
   Only on the live page, and none from before the first row that is loaded."
  [{:keys [external window]} chat older?]
  (let [from (if older? (:time (first chat) 0) 0)]
    (if (and (seq (:messages external)) (empty? window))
      (loop [local (seq chat) remote (seq (sort-by :time (filter #(<= from (:time %)) (:messages external)))) out []]
        (cond
          (and remote (or (nil? local) (< (:time (first remote)) (:time (first local)))))
          (recur local (next remote) (conj out {:external-row (first remote)}))
          local (recur (next local) remote (conj out (first local)))
          :else out))
      chat)))

(defn inline [{:keys [external] :as state} row dispatch!]
  (message external (:messages external) row (erase-author state row dispatch!)))

(defn searching? [{:keys [external editor]}]
  (and (:managed? external) (not (:offer? external)) (seq (:source-history editor))))

(defn history
  "What came from the group, older than what the room shows, as its reader asked for it."
  [{:keys [external] :as state} dispatch!]
  (let [{:keys [title history pages]} external
        {:keys [page query messages searching?]} history
        show! (show-history! state dispatch!)]
    (el/div {:class "conversation" :key "telegram-history"}
      (el/div {:class "conversation-heading"}
        (el/div {} (el/h2 {} (str "From Telegram · " title)))
        (el/div {:class "external-controls"}
          (search-form show!)
          (when (and page (> page 1)) (el/button {:class "thread-action" :on-click #(show! {:page (dec page)})} "Earlier messages"))
          (when (and page (< page pages)) (el/button {:class "thread-action" :on-click #(show! {:page (inc page)})} "Later messages"))
          (el/button {:class "thread-action" :on-click #(show! nil)} "Back to the room")))
      (el/div {:key (str "history" page query) :class "conversation-scroll" :aria-label "Messages from Telegram"}
        (el/div {:class "conversation-log"}
          (when query
            (el/p {:class "external-found" :role "status"}
              (cond searching? "Searching…"
                    (empty? messages) (str "Nothing found for “" query "”.")
                    (= 50 (count messages)) (str "The newest 50 messages with “" query "”.")
                    :else (str (count messages) " found for “" query "”."))))
          (mapv (fn [{from :page :as row}]
                  (el/div {:key (str from (:id row))}
                    (message external messages row
                             (when (and query from)
                               (el/button {:class "thread-action" :on-click #(show! {:page from})} "Show in conversation"))
                             (erase-author state (assoc row :page (or from page)) dispatch!))))
                messages))))))
