(ns is.simm.desktop.chat.context
  (:require [is.simm.desktop.chat.activity :as activity-panel]
            [is.simm.desktop.chat.call :as call]
            [is.simm.desktop.chat.model-panel :as models]
            [is.simm.desktop.chat.room-settings :as room-settings]
            [is.simm.desktop.memory.block-panel :as block-panel]
            [is.simm.desktop.memory.library :as library]
            [is.simm.desktop.memory.notebook :as notebook]
            [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.ui.separator :as separator]
            [is.simm.desktop.ui.syntax :as syntax]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.workspace.navigation :as navigation]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- activity [{:keys [recent people]}]
  (when (seq recent)
    (el/div {:class "room-activity"}
      (el/strong {} "Recent activity")
      (mapv (fn [{:keys [position actor op decision enabled]}]
              (el/p {:key (str position)}
                (str (people actor) " · "
                     (case op
                       :install-checklist "updated the Guide checklist"
                       :ask-model "started a model Run"
                       :stop-model "requested a stop"
                       :steer-model "queued a Run instruction"
                       :refresh-workspace "refreshed an agent workspace"
                       :decide-workflow (if (= :approved decision)
                                          "installed a simulation worker"
                                          "rejected a simulation worker")
                       :add-agent "added an agent"
                       :set-room-model "changed the room model"
                       :set-agent "changed an agent assignment"
                       :wiki-note "proposed a wiki note"
                       :set-monitor "changed a room activity"
                       :set-call-default "changed whether calls are written down or recorded"
                       :set-guide (if enabled "enabled Guide" "paused Guide")
                       :propose-file "submitted a note for review"
                       :raise-issue "raised an issue"
                       :change-message "changed or deleted a message"
                       :change-issue "changed an issue"
                       :settle-issue "moved an issue forward"
                       :answer-request "decided about an action"
                       :withdraw-permission "asks again before an action"
                       "updated the room"))))
            (reverse recent)))))

(defn- budget [workspace]
  (let [model (:models workspace)]
    (when-let [left (:microdollars model)]
        (el/details {:class "room-allowance"}
          (el/summary {} (str "Agents here can spend " (models/usd left)))
          (when-let [{:keys [limit spent]} (:budget model)]
            (el/p {} (str (models/usd spent) (when limit (str " of " (models/usd limit))) " used in this room this month."
                          (when-not limit " You can set a limit in Room settings."))))
          (el/p {} "Agents in the rooms you own spend your monthly allowance first, then credit of your own. Personal settings show both.")
          (el/p {} "Each request reserves its largest possible cost before it is sent and returns what it did not use. Subscription models are charged at their list price. Local rehearsal is free.")
          (el/p {} "Direct replies include up to eight prior exchanges. Agents can query all room records, including earlier messages and internal Run traces.")))))

(defn- memory-use [{:keys [memory-use]}]
  (let [line (fn [name {:keys [held limit level]} advice]
               (when limit
                 (el/p {:class "room-memory"}
                   (str name ": " held " of " limit " MB"
                        (case level
                          :low " · running low"
                          :full (str " · full. Ask an agent to " advice ", or an admin to raise the limit.")
                          "")))))]
    (el/div {}
      (line "Server memory" (:heap memory-use) "let go of data it no longer needs")
      (line "Memory of programs" (:programs memory-use) "end programs it no longer needs")
      (line "Programs on disk" (:program-files memory-use) "end programs and delete files it no longer needs"))))

(defn view [{:keys [workspace pane context? directory] :as state} dispatch!]
  (let [memory? (= :memory (layout/kind pane))
        id (layout/room pane)
        source (or (:memory workspace) (:native (navigation/room-info directory id)))]
    (el/aside {:class "pane-context" :style {:--context-height (str (:height state) "cqh")}}
      (when context?
        (separator/control "Context height" false (:height state) 20 65
                           #(dispatch! [:layout :height pane %])))
      (el/button {:class "context-toggle" :aria-label (if memory? "Document context" "Room context")
                  :aria-expanded (str (boolean context?))
                  :on-click #(dispatch! [:layout :context pane])}
        (if memory? "Document context" "Room context"))
      (when context?
        (el/div {:class "context-body"}
          (el/button {:class "dock-choice" :on-click #(dispatch! [:layout :bottom pane])}
            (if (:bottom? state) "Dock at right" "Dock below"))
          (when memory? (el/strong {} (:title (navigation/room-info directory id))))
          (if memory?
            (el/div {:class "memory-links"}
              (block-panel/view state dispatch!)
              (when (and (ui/allowed? state :repl) (not= id "owned") (not (layout/document pane)))
                (notebook/controls state dispatch!))
              (library/references state dispatch!)
              (when-not (= id "owned") (ui/open-tab dispatch! "Open conversation" (layout/pane :room id)))
              (el/strong {} "Linked rooms")
              (mapv (fn [path]
                      (ui/open-tab dispatch! (:room-title path) (layout/pane :room (:room path))))
                    (filter #(= source (:id %)) (navigation/paths directory))))
            (el/div {:class "memory-links"}
              (when (:automations workspace)
                (el/div {:class "context-jumps"}
                  (mapv (fn [[label target]]
                          (el/button {:key target
                                      :on-click (fn [e]
                                                  (let [body (.closest (.-currentTarget e) ".context-body")
                                                        item (.querySelector body target)]
                                                    (when item
                                                      (when (= "DETAILS" (.-tagName item)) (set! (.-open item) true))
                                                      (.scrollIntoView item #js {:block "start" :inline "nearest"}))))}
                            label))
                        [["Activity" ".room-activity-panel"] ["People" ".roster-start"]
                         ["Memory" ".context-memory"]])))
              ;; Keep roster growth inside one slot so open disclosures retain their DOM.
              (el/div {:class "memory-links roster-start"}
                (el/strong {} "Participants")
                (mapv (fn [{:keys [name role active handle]}]
                        (el/div {:class "participant-row"}
                          (el/span {} (str name " · " handle))
                          (el/span {} (if active (if (= role :owner) "Owner" "Contributor") "Access withdrawn"))))
                      (:members workspace))
                (mapv (fn [{:keys [name handle active]}]
                        (el/div {:key handle :class "participant-row"}
                          (el/span {} (str (if (= handle "@guide") "Guide" name) " · " handle))
                          (el/span {} (cond (not active) "Paused"
                                           (= handle "@guide") "Local"
                                           (some #(and (= handle (:handle %)) (models/running? %))
                                                 (get-in workspace [:models :runs])) "Working"
                                           :else "Agent"))))
                      (:agents workspace)))
              (call/tools state dispatch!)
              (budget workspace)
              (memory-use workspace)
              (when (:automations workspace)
                (activity-panel/view state dispatch! room-settings/guide-controls))
              (when (and (:models workspace) (ui/allowed? state :repl)) (notebook/controls state dispatch!))
              (when (and (not (:models workspace)) (seq (:executions workspace)))
                (el/details {:class "room-source"}
                  (el/summary {} "Your recent evaluations")
                  (mapv (fn [{:keys [command path code status] :as receipt}]
                          (el/details {:key command}
                            (el/summary {} (str (or path "Scratch") " · " (name status)))
                            (el/button {:on-click #(js/prompt "Copy Markdown link"
                                                               (str "[Evaluation](simmis:execution/" (layout/room pane) "/" command ")"))}
                              "Copy link")
                            (syntax/block "clojure" code)
                            (notebook/output receipt)))
                        (:executions workspace))))
              (el/div {:class "context-memory"} (navigation/links state dispatch!))
              (activity workspace))))))))
