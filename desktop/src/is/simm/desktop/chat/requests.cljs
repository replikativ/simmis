(ns is.simm.desktop.chat.requests
  "Actions that an agent asked for, under its answer. The sentence and the name
   of the button come from the action itself, never from the agent. One card
   goes from the question to what was done."
  (:require [clojure.string :as str]
            [is.simm.desktop.sync.session :as session]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.workspace.settings :as settings]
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

(defn- field [label key type value required? limit]
  (el/label {}
    label
    (el/input {:type type :name key :required required? :maxlength limit
               :ref (fn [^js node] (when node (set! (.-defaultValue node) (or value ""))))})))

(defn- copy-form [dispatch! room request {:keys [title from until] :as entry}
                  {:keys [id revision address label password?]}]
  (let [submit! (fn [e]
                  (.preventDefault e)
                  (let [form (.-currentTarget e)
                        raw (str/trim (.get (js/FormData. form) "guests"))
                        guests (if (str/blank? raw) [] (mapv str/trim (str/split raw #",")))
                        data (settings/confirmation e {:action :copy-event :room room :request request
                                                       :account id :revision revision :event entry :guests guests})]
                    (when (js/confirm
                            (str "Create one event on the primary calendar of " address "?\n\n"
                                 title "\n" from " – " until "\n\n"
                                 (if (seq guests)
                                   (str "Send invitations to " (str/join ", " guests))
                                   "No invitations")
                                 "\nCalendar readers may see the event. Undo in Simmis leaves the copy in place."))
                      (.reset form)
                      (dispatch! [:room-calendar data]))))]
    (el/details {:key revision :class "event-copy"}
      (el/summary {} (str "Copy to " label " · " address))
      (el/form {:class "event-review" :on-submit submit!}
        (el/element :small {} "Create a separate event on your primary calendar. Only the title, times and email addresses below go to the provider.")
        (el/label {} "Invite by email (optional)"
          (el/input {:type "email" :name "guests" :multiple true :maxlength 2550 :autocomplete "off"
                     :placeholder "Up to 10 addresses, separated by commas"}))
        (if password?
          (settings/confirm-password)
          (el/element :small {} "Approve this copy on your paired terminal."))
        (el/button {:type "submit" :class "thread-action"} "Review calendar copy…")))))

(defn- copy-controls [{:keys [calendar-writers calendar-copies calendar-replies]} dispatch! room id event status]
  (let [{:keys [pending error] result :outcome :as receipt}
        (session/calendar-copy-status (get calendar-copies id) (get calendar-replies id))]
    (when (or receipt pending result (and (= status :done) (seq calendar-writers)))
      (el/div {:class "event-review"}
        (el/element :small {:role "status"}
          (cond
            pending "Creating a calendar copy…"
            (= result :created) (str "Copy created" (when-let [address (:address receipt)] (str " on " address))
                                     (when (pos? (:guests receipt)) (str " · Invitations requested for " (:guests receipt)))
                                     ". Undo only removes the room entry.")
            (= result :unknown) (str "Delivery uncertain. Check the primary calendar"
                                     (when-let [address (:address receipt)] (str " of " address))
                                     (when (pos? (:guests receipt)) (str " · Invitations requested for " (:guests receipt)))
                                     ". Simmis will not resend.")
            (= result :locked) "Cannot verify the previous attempt. Copying is blocked."
            error (case error
                    :login "Check your Simmis password."
                    :declined "Copy declined."
                    :invalid "Enter up to ten distinct email addresses."
                    :denied "Check the calendar connection and room entry."
                    "Could not confirm delivery. Check your calendar first.")
            (= result :rejected) "The provider declined the copy. Check the connection before trying again."
            (not-any? :revision calendar-writers) "To copy this event, connect a calendar for writing in Personal settings."))
        (when (and (= :done status) (not pending) (or (nil? result) (= :rejected result)))
          (mapv #(copy-form dispatch! room id (select-keys event [:title :from :until]) %)
                (filterv :revision calendar-writers)))))))

(defn- event-card [{:keys [pane directory waiting calendar-replies] :as state} dispatch! {:keys [id event mine? status by says]}]
  (let [room (layout/room pane)
        target (:title (navigation/room-info directory room))
        answer! (fn [answer entry]
                  (dispatch! [:act (cond-> {:op :answer-request :room room :request id :answer answer}
                                     entry (assoc :event entry))]))
        offset #(subs % 16)
        time-field (fn [label key value]
                     (field (str label " · UTC" (when-not (= "Z" (offset value)) (offset value)))
                            key "datetime-local" (subs value 0 16) true 16))
        submit! (fn [e]
                  (.preventDefault e)
                  (let [form (.-currentTarget e)
                        data (js/FormData. form)
                        title (str/trim (.get data "title"))
                        people (str/trim (.get data "people"))
                        from (str (.get data "from") (offset (:from event)))
                        until (str (.get data "until") (offset (:until event)))
                        duration (- (js/Date.parse until) (js/Date.parse from))
                        end (.namedItem (.-elements form) "until")]
                    (if (<= 1 duration 86400000)
                      (answer! "do" (cond-> {:title title :from from :until until}
                                      (seq people) (assoc :people people)))
                      (do (.setCustomValidity end "End must be after start and within 24 hours.")
                          (.reportValidity end)
                          (.setCustomValidity end "")))))]
    (el/div {:key id :class (str "action-card " (name status)) :role "group"
             :aria-label "Room calendar entry" :data-request id}
      (if (and mine? (= :open status))
        (el/form {:class "event-review" :on-submit submit!}
          (el/strong {} (str "Add to " target " · Room calendar"))
          (field "Event title" "title" "text" (:title event) true 160)
          (el/div {:class "event-times"}
            (time-field "Start" "from" (:from event))
            (time-field "End" "until" (:until event)))
          (field "Suggested participants (optional)" "people" "text" (:people event) false 200)
          (el/element :small {} "Everyone in this room can see the entry. No invitations or changes to connected calendars. Times use the offsets shown.")
          (el/div {:class "action-answers"}
            (el/button {:type "submit" :class "btn desk-action" :disabled (boolean waiting)} "Add to room calendar")
            (el/button {:type "button" :class "thread-action" :disabled (boolean waiting)
                        :on-click #(answer! "no" nil)} "Not now")))
        (el/div {:class "action-says"}
          (el/span {} says)
          (el/element :small {}
            (case status
              :open "Waiting for the person who asked"
              :done (str "Added to the room calendar by " by)
              :declined (str "Declined by " by)
              :undone (str "Removed from the room calendar by " by)))))
      (when (and mine? (= :done status))
        (el/button {:type "button" :class "thread-action" :disabled (boolean (or waiting (get-in calendar-replies [id :pending])))
                    :on-click #(answer! "undo" nil)} "Undo"))
      (when mine? (copy-controls state dispatch! room id event status)))))

(defn view [state dispatch! requests]
  (when (seq requests)
    (el/div {:class "action-cards"} (mapv #((if (:event %) event-card card) state dispatch! %) requests))))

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
