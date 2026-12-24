(ns is.simm.desktop.chat.activity
  "Execution, standing programs and independent review obligations in one room."
  (:require [clojure.string :as str]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.ui.icons :as icons]
            [is.simm.desktop.ui.routes :as routes]
            [is.simm.desktop.chat.model-panel :as models]
            [is.simm.desktop.review.reviews :as reviews]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- instant [ms] (.toLocaleString (js/Date. ms)))

(defn- check-result [{:keys [id intended coalesced status output]}]
  (el/div {:key id :class "schedule-result"}
    (el/element :small {} (str (instant intended)
                              (when (pos? coalesced) (str " · skipped " coalesced))))
    (el/p {} (case status
               :completed (:summary output)
               :claimed "Request recorded · result unconfirmed"
               :blocked "Permission or source changed"
               "Could not read this source"))))

(defn propose-note [{:keys [pane waiting]} dispatch! plan id icon?]
  (el/button {:class "thread-action" :title "Propose wiki note" :aria-label "Propose wiki note"
              :disabled (boolean waiting)
              :on-click #(dispatch! [:act {:op :wiki-note :room (layout/room pane)
                                           :activation (:id plan) :message id} pane])}
    (if icon? (icons/icon :memory) "Propose wiki note")))

(defn- synthesize! [dispatch! catalog pane plan {:keys [id handle route]} event]
  (let [body (.closest (.-currentTarget event) "details")
        ids (mapv #(.-value %) (array-seq (.querySelectorAll body "input:checked")))]
    (if-not (<= 1 (count ids) 6)
      (js/alert "Select one to six posts.")
      (when (js/confirm (str "Send " (count ids) " selected posts to " handle " via " (routes/label catalog route)
                             "? This uses the room budget and permits reading this room’s project Memory. "
                             "The room sees the result. Changes need review before other rooms sharing the Memory see them."))
        (dispatch! [:act {:op :ask-model :room (layout/room pane) :activation (:id plan)
                          :agent id :route route :messages (str/join " " ids)} pane])))))

(defn- follow! [dispatch! catalog pane basis plan {:keys [id route handle]}]
  (when (js/confirm (str "Let " handle " via " (routes/label catalog route) " review new conversation posts from everyone in this room hourly? This includes agent replies and Post only messages. "
                         "This can send those posts and project Memory to the provider and spend the room budget until paused or stopped. "
                         "Journal and wiki changes require review."))
    (dispatch! [:act (cond-> {:op :set-monitor :room (layout/room pane) :basis basis
                              :coverage "room" :action (if plan "follow" "wiki") :agent id :route route}
                       plan (assoc :activation (:id plan))) pane])))

(defn- available-agents [workspace]
  (let [routes (set (get-in workspace [:models :routes]))]
    (filter #(and (:active %) (:route %) (routes (:route %))) (:agents workspace))))

(defn- start-following [{:keys [workspace pane waiting]} dispatch! plan basis]
  (if-let [listeners (seq (available-agents workspace))]
    (el/div {:class "schedule-actions"}
      (mapv (fn [{:keys [id handle] :as a}]
              (el/button {:key id :class "thread-action" :disabled (boolean waiting)
                          :on-click #(follow! dispatch! (get-in workspace [:models :catalog]) pane basis plan a)}
                (icons/icon :play) (str "Follow room with " handle)))
            listeners))
    (el/p {} "To start, choose a model for an agent in Room settings.")))

(defn- wiki-inputs [{:keys [workspace waiting pane] :as app} dispatch! plan basis progress]
  (let [posts (filter #(and (:own-post? %) (not (:wiki-review %))) (:chat workspace))
        agents (available-agents workspace)]
    (el/div {}
      (if-let [follow (:follow plan)]
        (el/p {} (str (some #(when (= (:id %) (:agent follow)) (:handle %)) agents) " · " (:route follow)
                      " · " (case progress
                               :configuration "Settings changed. Stop and enable again to confirm."
                               :review "Waiting for proposal review"
                               :deferred "Run needs attention. Inspect Activity before restarting."
                               :running "Processing room posts"
                               :busy "Waiting for room"
                               :room-spent "This room has used its monthly limit. It continues when there is some left."
                               :no-credit "No credit left. It continues when there is some."
                               :limit "Check the input size"
                               (:fault :stale :denied :unavailable) "Check access and activity"
                               "Watching new room posts")))
        (start-following app dispatch! plan basis))
      (if (seq posts)
        (el/details {:key (:id plan)}
          (el/summary {} (str "Revisit earlier posts · " (count posts) " available in this view"))
          (if (seq agents)
            (el/div {:class "schedule-actions"}
              (mapv (fn [{:keys [id handle] :as agent}]
                      (el/button {:key id :class "thread-action" :disabled (boolean waiting)
                                  :on-click #(synthesize! dispatch! (get-in workspace [:models :catalog]) pane plan agent %)}
                        (str "Propose update with " handle)))
                    agents))
            (el/p {} "For synthesis, enable a direct reply model in Room settings."))
          (mapv (fn [{:keys [id text]}]
                  (el/div {:key id :class "schedule-result"}
                    (el/element :label {}
                      (when (seq agents) (el/input {:type "checkbox" :value id}))
                      text)
                    (propose-note app dispatch! plan id false)))
                (reverse posts)))
        (el/p {} "No earlier posts in this view.")))))

(defn- card [{:keys [pane waiting] :as app} dispatch! {:keys [basis plan checks fault? progress last-batch inline-text]} offer]
  (let [{:keys [state spec remaining next-fire]} plan
        {:keys [title label run url provider available? limit interval]} (or offer spec)
        wiki? (= :wiki (:kind plan))
        active? (#{:enabled :paused :held} state)
        button (fn [action icon label disabled?]
                 (el/button {:class "thread-action" :disabled (boolean (or waiting disabled?))
                             :on-click #(dispatch! [:act (cond-> {:op :set-monitor :room (layout/room pane)
                                                                 :action action :basis basis}
                                                          offer (assoc :run run)
                                                          plan (assoc :activation (:id plan))) pane])}
                   (icons/icon icon) label))]
    (el/section {:class "schedule" :key (or run (:id plan))
                 :aria-label (if wiki? "Wiki maintenance" (str "Schedule · " title))}
      (el/div {:class "schedule-heading"}
        (icons/icon :history)
        (el/strong {} (if wiki? "Wiki maintenance" (or title "Local Run diagnostics")))
        (el/element :small {} (if offer "Proposed"
                                (case state :enabled (cond
                                                        (not wiki?) "Running"
                                                        (not (:follow plan)) "Manual only"
                                                        (= progress :running) "Working"
                                                        (= progress :review) "Awaiting review"
                                                        (#{:configuration :deferred :fault :denied :limit :no-credit :room-spent :stale :unavailable} progress) "Needs attention"
                                                        :else "Hourly") :exhausted "Finished"
                                      :held "On hold" :paused "Paused" "Stopped"))))
      (if offer
        (el/div {}
          (el/p {} (str label " total. Start now and post each result in this thread."))
          (el/element :small {} (str "Public data from " provider " · No model calls or room data sent"))
          (el/details {} (el/summary {} "Source URL") (el/code {} url))
          (when-not available? (el/p {} "Source changed. Dismiss and request a new suggestion."))
          (el/div {:class "schedule-actions"}
            (button "approve" :play "Approve and start" (not available?))
            (button "reject" :close "Dismiss" false)))
        (el/div {}
          (when (and spec (not inline-text))
            (el/p {} (str (- limit remaining) " of " limit " checks used · " provider)))
          (when inline-text (el/div {} inline-text))
          (when (and wiki? (not inline-text) (= :enabled state))
            (wiki-inputs app dispatch! plan basis progress))
          (when (and last-batch (not inline-text))
            (el/element :small {}
              (str "Latest batch · " (:posts last-batch) " posts · " (:hints last-batch)
                   " graph hints · " (name (:status last-batch)) " · "
                   (:reviews last-batch) " proposals")))
          (when (and next-fire (not inline-text) (= :enabled state)
                     (or (not wiki?) (#{nil :waiting :caught-up} progress)))
            (el/p {} (str "Next " (instant next-fire)
                          (when (and interval remaining (> remaining 1))
                            (str " · Last planned " (instant (+ next-fire (* interval (dec remaining)))))))))
          (when (= :held state) (el/p {} "Held after a permission or program change."))
          (when fault? (el/p {:role "alert"} "Check interrupted. Inspect the room before resuming."))
          (when active?
            (el/div {:class "schedule-actions"}
              (when (and wiki? (:follow plan) (= :enabled state)
                         (not inline-text) (#{nil :waiting :caught-up} progress))
                (button "now" :play "Run now" false))
              (case state
                :enabled (when (or (not wiki?) (:follow plan))
                           (button "pause" :pause "Pause" false))
                :paused (button "resume" :play "Resume" false)
                nil)
              (button "stop" :close (if (and wiki? (not (:follow plan))) "Close" "Stop") false)
              (when (and inline-text wiki?)
                (el/button {:class "thread-action"
                            :on-click #(dispatch! [:layout :open (layout/settings-tab pane)])}
                  (icons/icon :settings) "Settings"))))
          (when (and spec (not inline-text) (seq checks))
            (el/div {}
              (check-result (first checks))
              (when (next checks)
                (el/details {} (el/summary {} "Earlier checks") (mapv check-result (rest checks)))))))))))

(defn inline [state dispatch! {:keys [run schedule-state activation]} text]
  ;; Only a server-projected response can own a card. Never parse actions
  ;; from Markdown or guess from the last few entries in the Run log.
  (when run
    (let [monitor (get-in state [:workspace :automations :monitor])
          entry (some (fn [{:keys [plan] :as row}]
                        (when (if activation (= activation (:id plan)) (= run (:run plan))) row))
                      (:activities monitor))
          offer (some #(when (= run (:run %)) %) (:suggestions monitor))]
      (cond
        offer (card state dispatch! (select-keys monitor [:basis]) offer)
        entry (card state dispatch! (cond-> (assoc entry :basis (:basis monitor))
                                      activation (assoc :inline-text text)) nil)
        activation (el/p {} text)
        :else (el/div {} (el/p {} text) (el/element :small {} (case schedule-state
                                     :dismissed "Schedule dismissed"
                                     :stopped "Schedule stopped"
                                     :exhausted "Schedule finished"
                                     :enabled "Schedule running"
                                     :paused "Schedule paused"
                                     :held "Schedule on hold"
                                     "Awaiting room administrator review")))))))

(defn wiki-plan [workspace]
  (some (fn [{:keys [plan]}]
          (when (and (= :wiki (:kind plan)) (#{:enabled :held :paused} (:state plan))) plan))
        (get-in workspace [:automations :monitor :activities])))

(defn wiki-settings [{:keys [workspace] :as app} dispatch! {:keys [basis activities]}]
  (if-let [plan (wiki-plan workspace)]
    (card app dispatch! (assoc (some #(when (= plan (:plan %)) %) activities) :basis basis) nil)
    (el/div {}
      (el/strong {} "Hourly wiki maintenance")
      (start-following app dispatch! nil basis))))

(defn- schedule-view [{:keys [workspace pane directory waiting] :as state} dispatch!
                      {:keys [basis activities suggestions]}]
  (el/div {:class "schedule-list"}
    (mapv #(card state dispatch! {:basis basis} %) suggestions)
    (mapv #(card state dispatch! (assoc % :basis basis) nil) activities)
    (when (and (not (wiki-plan workspace))
               (not (some #(and (= (:id %) (layout/room pane)) (:personal? %)) directory)))
      (el/section {:class "schedule"}
        (el/strong {} "Wiki maintenance")
        (el/p {} "Check new messages from everyone in this room hourly. The agent proposes linked journal entries and wiki updates in the project Memory. You review changes before publication.")
        (start-following state dispatch! nil basis)
        (el/button {:class "thread-action" :disabled (boolean waiting)
                    :on-click #(dispatch! [:act {:op :set-monitor :room (layout/room pane)
                                                 :action "wiki" :basis basis} pane])}
          (icons/icon :history) "Review earlier posts")))
    (when (and (empty? suggestions) (not-any? #(get-in % [:plan :spec]) activities))
      (el/div {}
        (el/strong {} "Recurring research")
        (el/p {} "Ask a room agent to suggest a schedule. Review the source and timing directly in chat.")
        (el/p {} "Try “Check Vancouver weather hourly” or “Track Hacker News headlines daily”.")))))

(defn- automations [{:keys [workspace pane] :as state} dispatch! guide-controls]
  (let [{:keys [monitor guide plans outstanding]} (:automations workspace)]
    (el/div {:class "memory-links"}
      (schedule-view state dispatch! monitor)
      (el/details {:class "run-entry"}
        (el/summary {} "Local Guide")
        (guide-controls state dispatch!)
        (el/span {:title (:source-id guide)}
          (str "Responds to @guide · " (:position guide) " steps since startup")))
      (when (or (seq plans) (seq outstanding)) (el/strong {} "Room timers"))
      (mapv (fn [{:keys [id agent-id state intended definition schedule]}]
              (el/details {:key id :class "run-entry"}
                (el/summary {} (str agent-id " · " (case (name state)
                                                     "claimed" "Claimed · outcome unknown"
                                                     "ready" "Awaiting publication")))
                (el/p {} (str "Intended " (instant intended)))
                (el/p {} (str "Timer " schedule " · revision " definition))
                (el/p {} (str "Occurrence " id))))
            outstanding)
      (mapv (fn [{:keys [id agent-id kind next-fire last-run]}]
              (el/details {:key id :class "run-entry"}
                (el/summary {} (str agent-id " · " (name kind) " · planned " (instant next-fire)))
                (el/p {} (str "Timer " id))
                (when last-run (el/p {} (str "Last advance " (instant last-run))))))
            plans)
      (when (:manage-agents? workspace)
        (el/button {:class "thread-action" :on-click #(dispatch! [:layout :open (layout/settings-tab pane)])}
          "Agent participation settings")))))

(defn view [{:keys [pane editor workspace workspace-reviews names] :as state} dispatch! guide-controls]
  (let [room (layout/room pane)
        selected (:activity-tab editor :runs)
        pending (filterv #(and (= room (:room %)) (nil? (:decision %))) workspace-reviews)
        scripts (filterv #(and (:proposal %) (:published? %) (nil? (:review %)))
                         (get-in workspace [:models :runs]))
        suggestions (get-in workspace [:automations :monitor :suggestions])
        n (+ (count pending) (count scripts) (count suggestions))
        open-history (fn []
                       (dispatch! [:editor :history {:room room :source (if (= selected :waiting) :changes :runs)}])
                       (dispatch! [:layout :open :history]))]
    (el/details {:class "room-activity-panel"}
      (el/summary {}
        (str "Activity" (when (some models/running? (get-in workspace [:models :runs])) " · working")
             (when (pos? n) (str " · " n " waiting"))))
      (el/div {:class "activity-filters" :role "group" :aria-label "Room activity"}
        (mapv (fn [[tab label]]
                (el/button {:key tab :aria-pressed (str (= selected tab))
                            :on-click #(dispatch! [:editor pane (assoc editor :activity-tab tab)])}
                  label))
              [[:runs "Runs"] [:automations "Automations"] [:waiting "Waiting"]]))
      (case selected
        :automations (automations state dispatch! guide-controls)
        :waiting
        (el/div {:class "memory-links"}
          (if (zero? n)
            (el/span {:class "team-note"} "No pending Memory proposals or recent SCI requests.")
            (el/div {:class "proposal-list"}
              (el/strong {} "For your review")
              (when (seq suggestions)
                (el/button {:on-click #(dispatch! [:editor pane (assoc editor :activity-tab :automations)])}
                  (str "Review automation suggestions · " (count suggestions))))
              (mapv (fn [{:keys [basis] :as row}]
                      (el/div {:key (:review row)}
                        (reviews/card dispatch! names row)
                        (el/element :small {:title basis} (str "Base " (subs basis 0 (min 7 (count basis)))))))
                    pending)
              (mapv #(models/review state dispatch! %) scripts))))
        (if (and (:models workspace) (:manage-agents? workspace))
          (models/history state dispatch!)
          (el/span {:class "team-note"} (if (:manage-agents? workspace) "Model Runs are unavailable in this room." "The owner of the room sees its Runs."))))
      (when (not= selected :automations)
        (el/button {:class "thread-action" :on-click open-history}
          (if (= selected :waiting) "Review history" "Run history"))))))
