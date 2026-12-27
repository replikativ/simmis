(ns is.simm.desktop.chat.requests
  "Actions that an agent asked for, under its answer. The sentence and the name
   of the button come from the action itself, never from the agent. One card
   goes from the question to what was done."
  (:require [clojure.string :as str]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.workspace.navigation :as navigation]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- today [] (.toLocaleDateString (js/Date.) "en-CA"))

(defn- card [{:keys [pane directory workspace waiting]} dispatch! {:keys [id memory generation action title button says said status by allowed?]}]
  (let [room (layout/room pane)
        {:keys [permission] :as mount} (some #(when (= [memory generation] [(:id %) (:generation %)]) %)
                                             (:memories (navigation/room-info directory room)))
        edits? (= "write" permission)
        answer! #(dispatch! [:act {:op :answer-request :room room :request id :answer % :today (today)}])
        press (fn [label answer class] (el/button {:key answer :type "button" :class class :disabled (boolean waiting) :on-click #(answer! answer)} label))]
    (el/div {:key id :class (str "action-card " (name status)) :role "group" :aria-label title :data-request id}
      (el/div {:class "action-says"}
        (el/span {} (if (#{:done :undone} status) said says))
        (el/element :small {}
          (str/join " · "
            (remove nil? [(case status
                            :open (when-not edits? "Waiting for somebody who may edit this Memory")
                            :done (if allowed? (str "Done without asking, as " by " allowed") (str "Done by " by))
                            :declined (str "Declined by " by)
                            :undone (str "Undone by " by))
                          (:title mount)]))))
      (when edits?
        (case status
          :open (el/div {:class "action-answers"}
                  (press button "do" "btn desk-action")
                  (press "Not now" "no" "thread-action")
                  (when (:manage-agents? workspace)
                    (el/button {:key "always" :type "button" :class "thread-action" :disabled (boolean waiting)
                                :on-click #(when (js/confirm (str button " now, and don't ask again for “" title "” in this room?\n\n"
                                                                  "Agents here can then do it whenever somebody asks them. Each time stays in the history and can be undone. "
                                                                  "You are asked again when the action changes, and can end this in the settings of the room."))
                                              (answer! "always"))}
                      "Don't ask again…")))
          :done (press "Undo" "undo" "thread-action")
          nil)))))

(defn view [state dispatch! requests]
  (when (seq requests)
    (el/div {:class "action-cards"} (mapv #(card state dispatch! %) requests))))

(defn permissions
  "What agents of this room need not ask for, in its settings."
  [{:keys [pane directory workspace waiting]} dispatch!]
  (when-let [allowed (seq (:allowed workspace))]
    (let [room (layout/room pane) memories (:memories (navigation/room-info directory room))]
      (el/div {:class "allowed-actions"}
        (el/strong {} "Done without asking")
        (mapv (fn [{:keys [memory action title]}]
                (el/div {:key (str memory "/" action) :class "assignment-setting"}
                  (el/span {} (str/join " · " (remove nil? [title (:title (some #(when (= memory (:id %)) %) memories))])))
                  (el/button {:class "thread-action" :disabled (boolean waiting) :aria-label (str "Ask again before: " title)
                              :on-click #(dispatch! [:act {:op :withdraw-permission :room room :memory memory :action action}])}
                    "Ask again")))
              allowed)))))
