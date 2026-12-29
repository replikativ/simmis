(ns is.simm.desktop.chat.external
  "Display a conversation attachment. External text never enters the native
   formatter, composer, agent controls or room message actions."
  (:require [clojure.string :as str]
            [is.simm.desktop.chat.timeline :as timeline]
            [org.replikativ.spindel.dom.elements :as el]))

(defn showing? [{:keys [external editor window]}]
  (and external (not (:offer? external)) (empty? window)
       (if (= (:version external) (:source-version editor))
         (:show-source? editor)
         (= :mirror (:mode external)))))

(defn- request! [{:keys [external pane]} dispatch! data]
  (dispatch! [:conversation-source pane
              (assoc data :path (select-keys external [:room :memory :generation :version]))]))

(defn- mode-select [mode busy? on-change]
  (el/label {} "Display "
    (el/element :select {:name "mode" :aria-label "Display in this room" :disabled busy?
                         :on-change on-change}
      (mapv (fn [[id label]]
              (el/element :option {:key id :value (name id) :selected (= id mode)} label))
            [[:separate "Separate"] [:interleaved "Interleaved"] [:mirror "Mirror"]]))))

(defn- instructions [{:keys [handle code hours readers joined voice? assistant?]}]
  (el/element :details {:class "telegram-help"}
    (el/element :summary {} (str "Invite participants · " joined " joined"))
    (el/p {} "Share this notice with everyone in the Telegram group before inviting them to opt in.")
    (el/div {:class "telegram-command"}
      (str "Simmis will show your new messages and edits to " (str/join ", " readers)
           " for group collaboration. Up to 100 messages, kept for " hours " hours. "
           "To opt in, send /join" handle " " code ". "
           "To stop and erase your messages in Simmis, send /forget" handle ". Telegram deletions may not carry over. "
           (when voice? (str "After joining, opt in to local transcription of future voice notes with /voice" handle " " code ". "))
           (when assistant? (str "To allow the local reply agent to read one text, send /draft" handle " " code " followed by that text. "))))
    (el/element :code {:class "telegram-command"} (str "/join" handle " " code))))

(defn- composer [{:keys [external editor] :as state} dispatch! target reply!]
  (let [{:keys [handle title version outcome draft terminal? messages working?]} external
        {:keys [pending error]} (:source-status editor)
        editing? (:editing? draft)
        reviewed (when (:id draft) draft)
        replying (if reviewed (some #(when (= (:reply draft) (:id %)) %) messages) target)
        disabled? (boolean pending)
        submit! #(request! state dispatch! {:action % :draft (:id draft)})]
    (el/div {:class "external-composer" :key (str version (:id draft) editing?)}
      (el/strong {} (str "To everyone in " title " on Telegram via " handle))
      (when replying (el/p {:class "team-note"} (str "Reply to " (:author replying) " · " (apply str (take 100 (:text replying))))))
      (cond
        working? (el/p {:role "status"} "Sending to Telegram…")
        (= outcome :unknown)
        (el/div {}
          (el/p {:role "alert"} "Delivery uncertain. Check the group before sending anything else. No automatic retry.")
          (el/button {:class "desk-action" :disabled disabled? :on-click #(request! state dispatch! {:action :resolve :attempt (:attempt external)})}
            "I checked Telegram"))
        (and reviewed (not editing?))
        (el/div {}
          (when (:suggested? draft) (el/p {} "Suggested by the reply agent. Check before sending."))
          (el/div {:class "external-text"} (:text draft))
          (when terminal? (el/p {} "Start the paired reviewer before sending."))
          (el/button {:class "desk-action" :disabled disabled? :on-click #(submit! :send)} "Send to Telegram")
          (el/button {:class "thread-action" :disabled disabled?
                      :on-click #(submit! :edit)} "Edit draft")
          (el/button {:class "thread-action" :disabled disabled? :on-click #(submit! :discard)} "Discard draft"))
        :else
        (el/form {:autocomplete "off"
                  :on-submit (fn [e]
                               (.preventDefault e)
                               (request! state dispatch!
                                         {:action :review :draft (:id draft) :reply (:id replying)
                                          :text (.get (js/FormData. (.-currentTarget e)) "message")}))}
          (el/textarea {:name "message" :rows 2 :required true :maxlength 4096 :aria-label "Telegram message"
                        :ref (fn [^js node] (when (and node editing?) (set! (.-defaultValue node) (:text draft))))})
          (el/button {:class "desk-action" :type "submit" :disabled disabled?} "Review Telegram message")
          (when editing? (el/button {:type "button" :class "thread-action" :on-click #(submit! :discard)} "Discard draft"))
          (when (and replying (not reviewed))
            (el/button {:type "button" :class "thread-action" :on-click #(reply! nil)} "Cancel reply"))))
      (when error (el/p {:role "alert"} "Check the current group and draft. The request could not be confirmed.")))))

(defn- connect-form [{:keys [voice? assistant?]} room pending dispatch!]
  (el/form {:class "settings-password" :autocomplete "off"
            :on-submit (fn [e]
                         (.preventDefault e)
                         (let [node (.-currentTarget e)
                               data (js/FormData. node)]
                           (when (js/confirm "Start polling this dedicated bot? This consumes updates in ALL its chats, including ignored ones. No group is attached until you approve it.")
                             (.reset node)
                             (dispatch! [:room-connection {:action :connect :room room
                                                    :hours (js/Number (.get data "hours"))
                                                    :token (str/trim (.get data "token"))
                                                    :voice? (.has data "voice") :assistant? (.has data "assistant")}]))))}
    (el/p {} "Use a dedicated bot with Group Privacy disabled and no webhook. Add it to your group as an ordinary member. Each sender opts in separately. Whoever joins or leaves this room later ends the connection.")
    (el/label {} "Keep the last 100 messages for "
      (el/element :select {:name "hours" :aria-label "Telegram retention"}
        (el/element :option {:value "24"} "1 day")
        (el/element :option {:value "1"} "1 hour")
        (el/element :option {:value "168"} "7 days")))
    (when voice? (el/label {} (el/input {:type "checkbox" :name "voice"}) " Allow local voice transcription"))
    (when assistant? (el/label {} (el/input {:type "checkbox" :name "assistant"}) " Allow the local reply agent"))
    (el/input {:type "password" :name "token" :placeholder "BotFather token" :aria-label "Telegram bot token"
               :autocomplete "off" :maxlength 145 :required true})
    (el/button {:type "submit" :disabled (boolean pending)} (if pending "Checking bot…" "Connect Telegram"))
    (el/p {:class "team-note"} "One group for this room. The connection and encrypted history survive logout and restart until detached.")))

(defn settings
  "Provider settings for this room. Only its owner changes them."
  [{:keys [connection connection-reply]} {:keys [id manage-room? personal?]} dispatch!]
  (let [{:keys [phase by room owner? handle version reason]} connection
        {:keys [pending error]} connection-reply
        here? (and (some? room) (= room id))
        may? (and manage-room? (not personal?))
        request! #(dispatch! [:room-connection {:action % :path {:room room :version version}}])]
    (cond
      (= "Slack" (:provider connection))
      (el/section {:class "telegram-settings"}
        (el/h3 {} "Slack")
        (el/p {} (str handle " · Read only"))
        (case phase
          :ready (el/button {:class "desk-action" :disabled (boolean pending)
                             :on-click #(request! :pair)} "Connect Slack")
          :matched (el/p {} "Review the channel in Chat or cancel pairing.")
          :bound (el/p {} "Connected. Choose Detach in Chat to end access.")
          nil)
        (when (or error (= reason :failed)) (el/p {:role "alert"} "Check the Slack bot and channel membership.")))

      (and connection (or here? may?))
      (el/section {:class "telegram-settings"}
        (el/h3 {} "Telegram")
        (cond
          here?
          (el/div {}
            (el/strong {} handle)
            (el/span {} (str (case phase :paused " · Paused" :bound " · Connected" " · Pairing") " by " by))
            (when owner?
              (el/div {}
                (when (= phase :paused)
                  (el/p {} "Check the bot settings and its membership of the group."))
                (when (= phase :paused)
                  (el/button {:class "desk-action" :disabled (boolean pending) :on-click #(request! :resume)} "Reconnect"))
                (el/button {:class "thread-action" :on-click #(when (js/confirm "Disconnect Telegram and erase its local history for everyone?")
                                                               (request! :disconnect))} "Disconnect Telegram"))))
          (= phase :locked)
          (el/p {:role "alert"} "The saved Telegram connection could not be opened. Restore its original host key and restart Simmis.")
          :else (connect-form connection id pending dispatch!))
        (when (and may? (or error (= reason :failed)))
          (el/p {:role "alert"}
            (case error
              :privacy "Disable Group Privacy with BotFather and re-add the bot to the group."
              :webhook "Use a dedicated bot without a webhook."
              :invalid "Check the bot token and retention."
              :changed "Use a dedicated bot for this room and check that the room membership is current."
              "Telegram is unavailable. Check the token, bot configuration and other pollers.")))))))

(defn controls [{:keys [external editor pane] :as state} dispatch!]
  (let [{:keys [provider mode version title owner? memory room live? phase handle reason share-command managed?]} external
        {:keys [pending error]} (:source-status editor)
        open? (showing? state)
        slack? (= "Slack" provider)]
    (cond
      (and slack? (= :ready phase))
      (when reason (el/span {:role "status"} "Slack access ended. Reconnect in Room settings."))

      (and live? (= :ready phase))
      (el/div {:class "external-controls"}
        (el/button {:class "thread-action" :disabled (boolean pending)
                    :on-click #(when (js/confirm (str "Read and consume updates for the dedicated bot " handle
                                                     " for up to 30 minutes? Unrelated updates will be discarded. "
                                                     "Sharing needs a separate review."))
                                 (request! state dispatch! {:action :pair}))}
          "Pair Telegram")
        (when (or error (= reason :failed))
          (el/span {:role "alert"} "Telegram unavailable. Check the bot, privacy mode and polling access."))
        (when (= reason :ended) (el/span {:role "status"} "Telegram access ended.")))

      (and live? (#{:starting :waiting} phase))
      (el/div {:class "external-controls"}
        (if-let [command (:pair-command external)]
          (el/div {}
            (el/span {} "Ask a group admin to post this within two minutes ")
            (el/element :code {:class "telegram-command"} command))
          (el/span {:role "status"} "Checking the Telegram bot…"))
        (el/button {:class "thread-action" :disabled (boolean pending)
                    :on-click #(request! state dispatch! {:action :cancel})} "Cancel pairing"))

      (:offer? external)
      (el/form {:class "external-controls"
                :on-submit (fn [e]
                             (.preventDefault e)
                             (request! state dispatch!
                                       {:action :attach
                                        :mode (keyword (.get (js/FormData. (.-currentTarget e)) "mode"))}))}
        (el/span {} (str provider " · " title " via " (:handle external)
                         (cond managed? (str " · Group " (:chat external) " · Admin " (:admin external) " · Readers ") live? " · Read only for " :else " · Simulation for ") (str/join ", " (:readers external))))
        (mode-select (if managed? :mirror :separate) (boolean pending) nil)
        (el/button {:type "submit" :class "thread-action" :disabled (boolean pending)} (if slack? "Attach channel" "Attach group"))
        (when live?
          (el/span {} (cond
                        slack? "Review in your terminal. Show up to 15 recent public posts for 30 minutes. No thread replies or sending."
                        managed?
                        (str "Connect until detached, including after logout. Keep up to 100 messages for " (:hours external)
                             " hours. Each sender must opt in. Only the owner can send after review in Mirror."
                             (when (:terminal? external) " Start the paired reviewer before attaching."))
                        :else "Start the terminal reviewer before attaching. Only new /share text and edits appear.")))
        (when live?
          (el/button {:class "thread-action" :type "button" :disabled (boolean pending)
                      :on-click #(request! state dispatch! {:action :cancel})} "Cancel pairing"))
        (when error (el/span {:role "alert"} "Attachment cancelled.")))

      :else
      (el/div {:class "external-controls"}
        (el/button {:class "thread-action"
                    :on-click #(do (dispatch! [:window pane {}])
                                   (dispatch! [:editor pane (assoc editor :source-version version :show-source? (not open?))]))}
          (if open? (if (= mode :mirror) "Internal chat" "Room chat") (str provider " · " title)))
        (if owner?
          (mode-select mode (boolean pending)
                       #(request! state dispatch! {:action :display :mode (keyword (.. % -target -value))}))
          (el/span {} (case mode :separate "Separate" :interleaved "Interleaved" :mirror "Mirror")))
        (when (:code external) (instructions external))
        (when share-command
          (el/element :details {}
            (el/element :summary {} "How to share")
            (el/p {} (str "Readers until " (.toLocaleTimeString (js/Date. (:share-until external)))
                          " · " (str/join ", " (:readers external))))
            (el/p {} "Tell the group who can read messages and edits, why and until when. Then share this prefix.")
            (el/element :code {:class "telegram-command"} share-command)
            (el/p {} (str "Add a space and your text. To remove your messages, post /forget" handle "."))))
        (when owner?
          (el/button {:class "thread-action"
                      :on-click #(when (js/confirm (str "Remove " title " from this room for everyone?"))
                                   (dispatch! (if managed? [:conversation-source pane {:action :disconnect :path {:room room :version version}}]
                                                         [:act {:op :link-memory :mode "detach" :destination room :memory memory}])))}
            "Detach"))
        (when error (el/span {:role "alert"} "The action did not complete. Check this attachment."))))))

(defn- message [source {:keys [author text time edited? simulated? reply id topic voice? sent?]} reply!]
  (let [parent (when reply (some #(when (= reply (:id %)) %) (:messages source)))]
    (el/div {:key id :class "external-message"}
      (el/strong {} author)
      (el/span {:class "team-note"} (str " · " (:provider source) " · " (:title source)
                                         (when simulated? " · Simulated")
                                         (when voice? " · Voice transcript")
                                         (when sent? " · Sent from Simmis")
                                         " · " (.toLocaleString (js/Date. time))
                                         (when edited? " · Edited")
                                         (when topic " · Topic")))
      (when parent
        (el/p {:class "team-note"} (str "↳ " (:author parent) " · " (apply str (take 100 (:text parent))))))
      (el/div {:class "external-text"} text)
      (when reply! (el/button {:class "thread-action" :on-click #(reply! id)} (str "Reply in " (:provider source)))))))

(defn interleaved [state chat]
  ;; Keep the native order and cursors intact. Show the bounded external
  ;; window only on the live page. Never pass a source row to native controls.
  (let [{:keys [mode messages]} (:external state)]
    (if (and (= :interleaved mode) (empty? (:window state)))
      (loop [local (seq chat) remote (seq (sort-by :time messages)) out []]
        (cond
          (and remote (or (nil? local) (<= (:time (first remote)) (:time (first local)))))
          (recur local (next remote) (conj out {:external-row (first remote)}))
          local (recur (next local) remote (conj out (first local)))
          :else out))
      chat)))

(defn inline [source row] (message source row nil))

(defn view [{:keys [external pane editor] :as state} dispatch!]
  (let [{:keys [provider title handle mode messages version full? live? managed? owner? draft]} external
        mirror? (and (or (not live?) (and managed? owner?)) (= mode :mirror))
        {:keys [pending simulated]} (:source-status editor)
        target (some #(when (= (:source-reply editor) [version (:id %)]) %) messages)
        reply! #(dispatch! [:editor pane (assoc editor :source-reply (when % [version %]))])]
    (el/div {:class "conversation" :key version}
      (el/div {:class "conversation-heading"}
        (el/div {}
          (el/h2 {} (str provider " · " title))
          (el/span {} (str (cond managed? "Connected" live? "Read only" :else "Simulation") " · Partial history · " handle)))
        (controls state dispatch!))
      (el/div {:class "conversation-scroll" :aria-label "Group messages" :role "log"
               :ref timeline/follow! :data-cursor "live"}
        (el/div {:class "conversation-log"}
          (if (seq messages)
            (mapv (fn [row]
                    (el/div {:key (:id row)}
                      (message external row (when (and mirror? (nil? (:id draft))) reply!))
                      (when (and mirror? (:suggest? row) (nil? (:id draft)))
                        (el/button {:class "thread-action" :disabled (boolean pending)
                                    :on-click #(when (js/confirm "Give this one message to the local reply agent to draft a response?")
                                                 (request! state dispatch! {:action :suggest :reply (:id row)}))}
                          "Suggest reply")))) messages)
            (el/p {} "No messages in this selection."))))
      (cond
        (and managed? mirror?) (composer state dispatch! target reply!)
        managed? (el/p {:class "room-notice"} "Read only · The room owner can send in Mirror.")
        (= "Slack" provider) (el/p {:class "room-notice"} "Read only · Recent top-level posts from the last day. Updates about once a minute.")
        live? (el/p {:class "room-notice"} (if full? "Message limit reached. New messages are hidden."
                                             "Read only · Only explicitly shared text appears here."))
        full? (el/p {:role "status"} "This simulation is full.")
        (not mirror?) (el/p {:class "room-notice"} "Read only · Use Room chat for local posts.")
        :else
        (el/form {:class "external-composer" :key (str version simulated) :autocomplete "off"
                  :on-submit (fn [e]
                               (.preventDefault e)
                               (when-not pending
                                 (request! state dispatch!
                                           {:action :simulate :command (str (random-uuid)) :reply (:id target)
                                            :text (.get (js/FormData. (.-currentTarget e)) "message")})))}
          (el/strong {} (str "To " title " on " provider " via " handle))
          (el/p {:class "team-note"} "Simulation only. No messages leave Simmis.")
          (when target
            (el/div {}
              (el/span {} (str "Reply to " (:author target) " · " (apply str (take 80 (:text target)))))
              (el/button {:class "thread-action" :type "button" :on-click #(reply! nil)} "Cancel reply")))
          (el/textarea {:aria-label (str provider " message") :name "message" :rows 2 :required true :maxlength 4096})
          (el/button {:class "desk-action" :type "submit" :disabled (boolean pending)}
            (str "Simulate send to " title)))))))
