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

(defn controls [{:keys [external editor pane] :as state} dispatch!]
  (let [{:keys [provider mode version title owner? memory room live? phase handle reason share-command]} external
        {:keys [pending error]} (:source-status editor)
        open? (showing? state)]
    (cond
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
                         (if live? " · Read only for " " · Simulation for ") (str/join ", " (:readers external))))
        (mode-select :separate (boolean pending) nil)
        (el/button {:type "submit" :class "thread-action" :disabled (boolean pending)} "Attach group")
        (when live?
          (el/span {} "Start the terminal reviewer before attaching. Only new /share text and edits appear."))
        (when live?
          (el/button {:class "thread-action" :type "button" :disabled (boolean pending)
                      :on-click #(request! state dispatch! {:action :cancel})} "Cancel pairing"))
        (when error (el/span {:role "alert"} "Group attachment cancelled.")))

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
                                   (dispatch! [:act {:op :link-memory :mode "detach" :destination room :memory memory}]))}
            "Detach"))
        (when error (el/span {:role "alert"} "The action did not complete. Check this attachment."))))))

(defn- message [source {:keys [author text time edited? simulated? reply id topic]} reply!]
  (let [parent (when reply (some #(when (= reply (:id %)) %) (:messages source)))]
    (el/div {:key id :class "external-message"}
      (el/strong {} author)
      (el/span {:class "team-note"} (str " · " (:provider source) " · " (:title source)
                                         (when simulated? " · Simulated")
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
  (let [{:keys [provider title handle mode messages version full? live?]} external
        mirror? (and (not live?) (= mode :mirror))
        {:keys [pending simulated]} (:source-status editor)
        target (some #(when (= (:source-reply editor) [version (:id %)]) %) messages)
        reply! #(dispatch! [:editor pane (assoc editor :source-reply (when % [version %]))])]
    (el/div {:class "conversation" :key version}
      (el/div {:class "conversation-heading"}
        (el/div {}
          (el/h2 {} (str provider " · " title))
          (el/span {} (str (if live? "Read only" "Simulation") " · Partial history · " handle)))
        (controls state dispatch!))
      (el/div {:class "conversation-scroll" :aria-label "Group messages" :role "log"
               :ref timeline/follow! :data-cursor "live"}
        (el/div {:class "conversation-log"}
          (if (seq messages)
            (mapv #(message external % (when mirror? reply!)) messages)
            (el/p {} "No messages in this selection."))))
      (cond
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
