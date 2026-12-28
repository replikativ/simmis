(ns is.simm.desktop.workspace.mail
  "Read one private selection. The browser receives text, never remote HTML."
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.icons :as icons]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- stamp [millis] (if (pos? millis) (.toLocaleString (js/Date. millis)) "Date unknown"))
(defn- title [subject] (if (str/blank? subject) "(No subject)" subject))

(defn- letter [{:keys [id subject from to date text attachments partial?]}]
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
              (range) attachments)))))

(defn label [{:keys [address folder provider]}]
  (str address " · " folder " · " (if (= provider "gmail") "Gmail" "Briefkasten")))

(defn view [{:keys [request result source sources]} dispatch!]
  (let [{:keys [query thread]} request
        {:keys [rows messages error observed revision partial?]} result
        select! #(dispatch! [:editor :mail (merge (select-keys request [:selection :connection]) %)])
        search! #(select! (when (seq %) {:query %}))]
    (el/div {:class "tasks-view team-view"}
      (el/div {:class "activity-view mail-view"}
        (el/div {:class "mail-heading"}
          (el/h2 {} "Mail")
          (el/span {:class "team-note"} "Private · Read only"))
        (if (next sources)
          (el/element :select {:aria-label "Mail account and folder"
                               :key (:selection source)
                               :on-change #(dispatch! [:editor :mail {:selection (.. % -target -value)}])}
            (mapv (fn [{:keys [selection] :as option}]
                    (el/element :option {:key selection :value selection :selected (= selection (:selection source))}
                      (label option))) sources))
          (el/strong {} (label source)))
        (when observed
          (el/p {:class "team-note"} (str "Last copied " (stamp observed)
                                          (when partial? " · Only part of this folder is shown"))))
        (if thread
          (el/button {:class "thread-action" :on-click #(search! query)}
            (if (seq query) "← Back to results" "← Back to mail"))
          (el/form {:class "file-toolbar" :key (str "mail-" (:connection request) "-" query)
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
          error (el/p {:role "alert"} "Mail unavailable. Check the selected source in Settings.")
          thread (mapv letter messages)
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
