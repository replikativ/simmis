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

(defn- instructions [{:keys [handle code hours readers joined voice? assistant? keep?]}]
  (el/element :details {:class "telegram-help"}
    (el/element :summary {} (str "Invite participants · " joined " joined"))
    (el/p {} "Share this notice with everyone in the Telegram group before inviting them to opt in.")
    (el/div {:class "telegram-command"}
      (str "Simmis will show your new messages and edits to " (str/join ", " readers)
           " for group collaboration. "
           (if keep?
             "They stay there until you or the owner of the room erase them, also after the bot is disconnected. Whoever joins this room later can read them too. "
             (str "Up to 100 messages, kept for " hours " hours. "))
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
                               data (js/FormData. node)
                               hours (.get data "hours")]
                           (when (js/confirm "Start polling this dedicated bot? This consumes updates in ALL its chats, including ignored ones. No group is attached until you approve it.")
                             (.reset node)
                             (dispatch! [:room-connection (merge {:action :connect :room room
                                                           :token (str/trim (.get data "token"))
                                                           :voice? (.has data "voice") :assistant? (.has data "assistant")}
                                                          (if (= "keep" hours) {:keep? true} {:hours (js/Number hours)}))]))))}
    (el/p {} "Use a dedicated bot with Group Privacy disabled and no webhook. Add it to your group as an ordinary member. Each sender opts in separately.")
    (el/label {} "Messages in Simmis "
      (el/element :select {:name "hours" :aria-label "Telegram retention"}
        (el/element :option {:value "24"} "Last 100, for 1 day")
        (el/element :option {:value "1"} "Last 100, for 1 hour")
        (el/element :option {:value "168"} "Last 100, for 7 days")
        (el/element :option {:value "keep"} "Keep the history")))
    (el/p {:class "team-note"} "A kept history is for your own group. It can be searched, and stays until it is erased. Whoever joins this room later can read it. Without it, a person who joins or leaves this room ends the connection.")
    (when voice? (el/label {} (el/input {:type "checkbox" :name "voice"}) " Allow local voice transcription"))
    (when assistant? (el/label {} (el/input {:type "checkbox" :name "assistant"}) " Allow the local reply agent"))
    (el/input {:type "password" :name "token" :placeholder "BotFather token" :aria-label "Telegram bot token"
               :autocomplete "off" :maxlength 145 :required true})
    (el/button {:type "submit" :disabled (boolean pending)} (if pending "Checking bot…" "Connect Telegram"))
    (el/p {:class "team-note"} "One group for this room. The connection survives logout and restart. Messages are stored encrypted on the server.")))

(defn- kept-settings
  "The owner of a kept history. Stopping the bot and erasing what it received are two decisions."
  [{:keys [phase token? stale? reason stopping?]} pending request!]
  (let [busy? (boolean (or pending stopping?))]
    (el/div {}
      (el/p {} "The history is kept, and everybody in this room can read and search it.")
      (when (= phase :paused)
        (cond
          stale?
          (el/div {}
            (el/p {} "Whoever connected this group no longer owns this room or was suspended. Nobody sees the history until its owner takes it over.")
            (el/button {:class "desk-action" :disabled busy? :on-click #(request! {:action :take-over})} "Take over"))
          token?
          (el/div {}
            (el/p {} (if (= reason :removed) "The bot was removed from the group. Add it again, then reconnect."
                       "Check the bot settings and its membership of the group."))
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
            (el/input {:type "password" :name "token" :placeholder "BotFather token" :aria-label "Telegram bot token"
                       :autocomplete "off" :maxlength 145 :required true})
            (el/button {:type "submit" :disabled busy?} "Reconnect"))))
      (when (and (not stale?) (or token? (not= phase :paused)))
        (el/button {:class "thread-action" :disabled busy?
                    :on-click #(when (js/confirm "Disconnect the bot? The history stays in this room.")
                                 (request! {:action :disconnect}))} "Disconnect Telegram"))
      (el/button {:class "thread-action" :disabled busy?
                  :on-click #(when (js/confirm "Erase the whole Telegram history in Simmis for everyone, and disconnect the bot? This cannot be undone. Messages in Telegram stay.")
                               (request! {:action :erase}))} "Erase history"))))

(defn settings
  "Provider settings for this room. Only its owner changes them."
  [{:keys [connection connection-reply]} {:keys [id manage-room? personal?]} dispatch!]
  (let [{:keys [phase by room owner? handle version reason keep?]} connection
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
            (el/span {} (str (case phase :paused (if keep? " · Not connected · Set up" " · Paused") :bound " · Connected" (if keep? " · Connecting · Set up" " · Pairing")) " by " by))
            (when (and owner? keep?) (kept-settings connection pending send!))
            (when (and owner? (not keep?))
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
              :denied "Reload this page and try again."
              "Telegram is unavailable. Check the token, bot configuration and other pollers.")))))))

(defn- asking
  "The agent of this room can be asked from the group. Its owner decides that, and each person
   links their own Telegram account."
  [{:keys [external workspace pane editor]} dispatch!]
  (let [{:keys [answers link owner? room version handle asking unanswered online? keep?]} external
        {:keys [pending error]} (:source-status editor)
        agents (filterv #(and (:id %) (or (= answers (:id %)) (and (:active %) (:route %)))) (:agents workspace))
        chosen (some #(when (= answers (:id %)) %) agents)
        name (or (:name chosen) "The agent")
        shown (take 10 unanswered)
        more (- (count unanswered) (count shown))
        busy? (or (boolean pending) (and keep? (not online?)))
        request! #(dispatch! [:conversation-source pane (assoc % :path {:room room :version version})])]
    (when (or owner? answers unanswered)
      (el/element :details {:class "telegram-help telegram-ask" :key "ask"}
        (el/element :summary {} (str (if answers (str "Ask " name " from Telegram") "Ask an agent from Telegram")
                                     (when (pos? (or asking 0)) (str " · " asking " open"))))
        (when owner?
          (el/label {} "Answers in the group "
            (el/element :select {:key (str "answers" answers) :aria-label "Agent that answers in Telegram" :disabled busy?
                                 :on-change (fn [e]
                                              (let [node (.-target e) id (.-value node)]
                                                (set! (.-value node) (or answers ""))
                                                (when (or (= id "") (js/confirm "Let this agent answer in the Telegram group without your review? Everybody in the group reads its answers, also people who are not in this room. It works with the rights of whoever asks, and you pay."))
                                                  (request! (cond-> {:action :answers} (not= id "") (assoc :agent id))))))}
              (el/element :option {:value "" :selected (nil? answers)} "Nobody")
              (mapv (fn [{:keys [id name handle]}]
                      (el/element :option {:key id :value id :selected (= id answers)} (or name handle))) agents))))
        (when answers
          (el/div {}
            (el/p {} (str "Write " handle " and your question in the group, or reply to an answer. " name
                          " gets that one message and nothing else of the group. The question appears in this room under your name, and the answer goes to everybody in the group."))
            (when (= "owner" (:ask chosen))
              (el/p {} (if owner? "Only you can ask so far. Under Agents in Room settings you can let the others ask, too." "So far only the owner of this room can ask.")))
            (cond
              (:linked? link)
              (el/div {}
                (el/span {} "Your Telegram account is linked. ")
                (el/button {:class "thread-action" :disabled (boolean pending) :on-click #(request! {:action :unlink})} "Unlink"))
              (:command link)
              (el/div {}
                (el/p {} "Post this in the group within ten minutes. By that you agree that what you ask there goes to an AI model.")
                (el/element :code {:class "telegram-command"} (:command link)))
              :else
              (el/button {:class "desk-action" :disabled busy? :on-click #(request! {:action :link})} "Link my Telegram account"))))
        (when unanswered
          (el/div {}
            (el/p {:role "alert"} (str "It is uncertain whether the answers to these questions reached the group: "
                                       (str/join ", " (map #(.toLocaleString (js/Date. (:at %))) shown))
                                       (when (pos? more) (str " and " more " more, listed next")) ". Nothing is sent again. The answers are in this room."))
            (when owner?
              (el/button {:class "thread-action" :disabled (boolean pending) :on-click #(request! {:action :checked :seen (mapv :id shown)})} "I checked Telegram"))))
        (when error
          (el/p {:role "alert"} (if (= error :terminal) "You confirm what is sent in a terminal, so no agent can answer by itself." "That did not work. Check this attachment.")))))))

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
                         (cond managed? (str " · Group " (:chat external) " · Admin " (:admin external) (if (:keep? external) " · Readers now " " · Readers ")) live? " · Read only for " :else " · Simulation for ") (str/join ", " (:readers external))))
        (mode-select (if managed? :mirror :separate) (boolean pending) nil)
        (el/button {:type "submit" :class "thread-action" :disabled (boolean pending)} (if slack? "Attach channel" "Attach group"))
        (when live?
          (el/span {} (cond
                        slack? "Review in your terminal. Show up to 15 recent public posts for 30 minutes. No thread replies or sending."
                        managed?
                        (str "Connect until detached, including after logout. "
                             (if (:keep? external) "Keep the history until it is erased. Whoever joins this room later can read it."
                               (str "Keep up to 100 messages for " (:hours external) " hours."))
                             " Each sender must opt in. Only the owner can send after review in Mirror."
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
        (when managed? (asking state dispatch!))
        (when share-command
          (el/element :details {}
            (el/element :summary {} "How to share")
            (el/p {} (str "Readers until " (.toLocaleTimeString (js/Date. (:share-until external)))
                          " · " (str/join ", " (:readers external))))
            (el/p {} "Tell the group who can read messages and edits, why and until when. Then share this prefix.")
            (el/element :code {:class "telegram-command"} share-command)
            (el/p {} (str "Add a space and your text. To remove your messages, post /forget" handle "."))))
        ;; A kept history is disconnected or erased in Room settings.
        (when (and owner? (not (:keep? external)))
          (el/button {:class "thread-action"
                      :on-click #(when (js/confirm (str "Remove " title " from this room for everyone?"))
                                   (dispatch! (if managed? [:conversation-source pane {:action :disconnect :path {:room room :version version}}]
                                                         [:act {:op :link-memory :mode "detach" :destination room :memory memory}])))}
            "Detach"))
        (when error (el/span {:role "alert"} "The action did not complete. Check this attachment."))))))

(defn- message [source {:keys [author text time edited? simulated? reply id topic voice? sent? answer?]} reply!]
  (let [parent (when reply (some #(when (= reply (:id %)) %) (:messages source)))]
    (el/div {:key id :class "external-message"}
      (el/strong {} author)
      (el/span {:class "team-note"} (str " · " (:provider source) " · " (:title source)
                                         (when simulated? " · Simulated")
                                         (when voice? " · Voice transcript")
                                         (cond answer? " · Answered by an agent" sent? " · Sent from Simmis")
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

(defn- history-tools
  "Turn the pages of a kept history, or search all of it."
  [{:keys [pages history]} show!]
  (let [{:keys [page query]} history]
    (el/div {:class "external-controls"}
      (el/form {:class "external-search" :role "search"
                :on-submit (fn [e]
                             (.preventDefault e)
                             (let [text (str/trim (.get (js/FormData. (.-currentTarget e)) "query"))]
                               (show! (when (<= 2 (count text)) {:query text}))))}
        (el/input {:type "search" :name "query" :maxlength 100 :placeholder "Search this group" :aria-label "Search this group"}))
      (when (and (not query) (pos? pages) (not= 1 page))
        (el/button {:class "thread-action" :on-click #(show! {:page (dec (or page (inc pages)))})} "Earlier messages"))
      (when page
        (el/button {:class "thread-action" :on-click #(show! (when (< page pages) {:page (inc page)}))} "Later messages"))
      (when (or page query)
        (el/button {:class "thread-action" :on-click #(show! nil)} "Latest messages")))))

(defn- erase-author
  "For a person who can no longer ask the bot."
  [{:keys [room version]} {:keys [id author page]} erase!]
  (el/button {:class "thread-action erase-author"
              :on-click #(when (js/confirm (str "Erase everything from " author " in Simmis and stop showing their messages? This cannot be undone."))
                           (erase! {:action :erase-person :message id :page page :path {:room room :version version}}))}
    (str "Erase all from " author)))

(defn- history-view
  "What was kept, as its reader asked for it. Nothing here can be answered."
  [{:keys [history owner?] :as external} show! erase!]
  (let [{:keys [page query messages]} history]
    (el/div {:class "conversation-log"}
      (when query (el/p {:class "external-found" :role "status"}
                    (if (:searching? history) "Searching…" (case (count messages) 0 (str "Nothing found for “" query "”.") 50 (str "The newest 50 messages with “" query "”.") (str (count messages) " found for “" query "”.")))))
      (mapv (fn [row]
              (el/div {:key (str (:page row) (:id row))}
                (message (assoc external :messages messages) row nil)
                (when (and query (:page row))
                  (el/button {:class "thread-action" :on-click #(show! {:page (:page row)})} "Show in conversation"))
                (when (and owner? (not (:sent? row)))
                  (erase-author external (update row :page #(or % page)) erase!))))
            messages))))

(defn view [{:keys [external pane editor] :as state} dispatch!]
  (let [{:keys [provider title handle mode messages version full? live? managed? owner? draft]} external
        mirror? (and (or (not live?) (and managed? owner?)) (= mode :mirror))
        {:keys [pending simulated]} (:source-status editor)
        target (some #(when (= (:source-reply editor) [version (:id %)]) %) messages)
        reply! #(dispatch! [:editor pane (assoc editor :source-reply (when % [version %]))])
        keep? (:keep? external)
        history (when keep? (:history external))
        show! #(dispatch! [:editor pane (assoc editor :source-history %)])
        erase! #(dispatch! [:conversation-source pane %])]
    (el/div {:class "conversation" :key version}
      (el/div {:class "conversation-heading"}
        (el/div {}
          (el/h2 {} (str provider " · " title))
          (el/span {} (str (cond (and keep? (not (:online? external))) "Not connected" managed? "Connected" live? "Read only" :else "Simulation")
                           (if keep? " · History since each person joined · " " · Partial history · ") handle)))
        (controls state dispatch!)
        (when keep? (history-tools external show!)))
      (when history
        (el/div {:key (str "history" (:page history) (:query history)) :class "conversation-scroll" :aria-label "Kept messages"}
          (history-view external show! erase!)))
      (el/div {:class "conversation-scroll" :hidden (boolean history) :aria-label "Group messages" :role "log"
               :ref timeline/follow! :data-cursor "live"}
        (el/div {:class "conversation-log"}
          (if (seq messages)
            (mapv (fn [row]
                    (el/div {:key (:id row)}
                      (message external row (when (and mirror? (nil? (:id draft)) (not (:moved? row))) reply!))
                      (when (and keep? owner? (not (:sent? row))) (erase-author external row erase!))
                      (when (and mirror? (:suggest? row) (nil? (:id draft)))
                        (el/button {:class "thread-action" :disabled (boolean pending)
                                    :on-click #(when (js/confirm "Give this one message to the local reply agent to draft a response?")
                                                 (request! state dispatch! {:action :suggest :reply (:id row)}))}
                          "Suggest reply")))) messages)
            (el/p {} "No messages in this selection."))))
      (cond
        history nil
        (and keep? (not (:online? external))) (el/p {:class "room-notice"} "Read only · The bot is not connected.")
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
