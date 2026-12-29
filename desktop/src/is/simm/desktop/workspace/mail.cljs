(ns is.simm.desktop.workspace.mail
  "Read one private selection. The browser receives text, never remote HTML."
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.icons :as icons]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- stamp [millis] (if (pos? millis) (.toLocaleString (js/Date. millis)) "Date unknown"))
(defn- title [subject] (if (str/blank? subject) "(No subject)" subject))

(defn- letter [{:keys [id subject from to date text attachments partial?]} preview!]
  (el/element :article {:class "mail-letter" :key id}
    (el/h3 {} (title subject))
    (el/strong {} (if (seq from) from "Unknown sender"))
    (el/p {:class "team-note"} (str (stamp date) (when (seq to) (str " · To " to))))
    (el/div {:class "mail-body"} text)
    (when partial? (el/p {:class "team-note"} "This copy is incomplete. Open the original for the full message."))
    (when (seq attachments)
      (el/div {:class "activity-links"}
        (mapv (fn [i {:keys [name data]}]
                (if data
                  (el/a {:key i :download name :href (str "data:application/octet-stream;base64," data)}
                    (icons/icon :download) (str " " name))
                  (el/span {:key i} (str name " · Available in the original"))))
              (range) attachments)))
    (when preview!
      (el/button {:class "thread-action" :on-click #(preview! {:message id})}
        "Preview this message for a room"))))

(defn- review [destinations {:keys [room] :as preview} {:keys [readers messages]} preview!]
  (let [target (some #(when (= room (:id %)) %) destinations)]
    (el/div {:class "mail-review"}
      (el/h3 {} "Private preview")
      (el/p {} "Only you can see this preview. Sharing is not enabled.")
      (if (and target (seq readers))
        (el/div {:class "mail-audience"}
          (el/strong {} (str "Who would see this in " (:title target) " today"))
          (el/ul {}
            (mapv (fn [i {:keys [name handle owner?]}]
                    (el/li {:key i} (str name (when (seq handle) (str " · @" handle))
                                         (when owner? " (owner)")))) (range) readers))
          (el/button {:class "thread-action" :on-click #(preview! (dissoc preview :room))}
            "Choose another room"))
        (if (seq destinations)
          (el/div {:class "mail-audience"}
            (el/strong {} "Choose a room to see its current readers")
            (el/div {:class "activity-links"}
              (mapv (fn [{:keys [id title]}]
                      (el/button {:key id :class "thread-action" :on-click #(preview! (assoc preview :room id))}
                        title))
                    destinations)))
          (el/p {} "You need a shared room you own to preview its readers.")))
      (el/p {} (str (count messages) (if (= 1 (count messages)) " message" " messages")
                    " from this copy. Earlier correspondence quoted in the text is included."))
      (el/p {:class "team-note"}
        "No attachments, later replies, edits or future members. Nothing is saved in the room.")
      (mapv (fn [i message] (letter (assoc message :id i) nil)) (range) messages))))

(defn label [{:keys [address folder provider]}]
  (str address " · " folder " · " (if (= provider "gmail") "Gmail" "Briefkasten")))

(defn view [{:keys [request result pane conversation-memory destinations]} dispatch!]
  (let [{:keys [query thread preview]} request
        {:keys [rows messages error observed revision partial?]} result
        select! #(dispatch! [:editor pane %])
        detail (select-keys request [:query :thread :revision])
        preview! #(select! (assoc detail :preview %))
        search! #(select! (when (seq %) {:query %}))]
    (el/div {:class "tasks-view team-view"}
      (el/div {:class "activity-view mail-view"}
        (el/div {:class "mail-heading"}
          (el/h2 {} (:title conversation-memory))
          (el/span {:class "team-note"} "Private · Read only"))
        (el/span {:class "team-note"} (if (= "gmail" (:provider conversation-memory)) "Gmail" "Briefkasten"))
        (when observed
          (el/p {:class "team-note"} (str "Last copied " (stamp observed)
                                          (when partial? " · Only part of this folder is shown"))))
        (if thread
          (if (and preview (not= :changed error))
            (el/button {:class "thread-action" :on-click #(select! detail)} "← Back to thread")
            (el/button {:class "thread-action" :on-click #(search! query)}
              (if (seq query) "← Back to results" "← Back to conversations")))
          (el/form {:class "file-toolbar" :key (str "mail-" (:generation request) "-" query)
                    :on-submit (fn [e]
                                 (.preventDefault e)
                                 (search! (str/trim (.get (js/FormData. (.-currentTarget e)) "query"))))}
            (el/input {:type "search" :name "query" :placeholder "Search this copy" :maxlength 128
                       :aria-label "Search mail" :autocomplete "off"
                       :ref (fn [^js node] (when node (set! (.-defaultValue node) (or query ""))))})
            (el/button {:class "desk-action" :type "submit"} "Search")
            (when (seq query)
              (el/button {:type "button" :class "thread-action" :on-click #(search! nil)} "Clear"))))
        (cond
          (or (nil? result) (= error :loading)) (el/p {:role "status"} "Loading mail…")
          (= :changed error) (el/p {:role "status"} "The mailbox changed. Return to the list and reopen the conversation.")
          (and preview error) (el/p {:role "alert"} "Preview unavailable. Return to the thread and review your selection.")
          error (el/p {:role "alert"} "Mail unavailable. Check the selected source in Settings.")
          preview (review destinations preview result preview!)
          thread (el/div {}
                   (when (> (count messages) 1)
                     (el/button {:class "thread-action" :on-click #(preview! {:whole-thread? true})}
                       (str "Preview thread for a room (" (count messages) ")")))
                   (mapv #(letter % preview!) messages))
          (empty? rows) (el/p {} (if (seq query) "No conversations match this search." "No messages in this copy."))
          :else
          (mapv (fn [{:keys [thread subject from date excerpt attached? count]}]
                  (el/button {:key thread :class "mail-row"
                              :on-click #(select! {:query query :thread thread :revision revision})}
                    (el/span {:class "mail-heading"}
                      (el/strong {} (if (seq from) from "Unknown sender"))
                      (el/span {:class "team-note"} (stamp date)))
                    (el/span {} (when attached? (icons/icon :attach)) (title subject)
                      (when (> count 1) (el/strong {} (str " · " count))))
                    (el/span {:class "mail-excerpt"} excerpt)))
                rows))))))
