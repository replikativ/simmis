(ns is.simm.desktop.chat.room-settings
  (:require [is.simm.desktop.ui.icons :as icons]
            [is.simm.desktop.chat.activity :as activity-panel]
            [is.simm.desktop.chat.external :as external]
            [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.workspace.settings :as settings]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.chat.model-panel :as models]
            [is.simm.desktop.chat.requests :as requests]
            [is.simm.desktop.workspace.navigation :as navigation]
            [clojure.string :as str]
            [is.simm.desktop.ui.routes :as routes]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- checklist [{:keys [workspace waiting pane] :as state} dispatch!]
  (let [fields (str/join " " (get-in workspace [:checklist :fields]))
        version (:guide-version workspace)]
    (el/details {:class "room-source"}
      (el/summary {} "Guide checklist")
      (el/p {} (if (seq fields) (str "Try @guide check " fields) "No checklist installed."))
      (when (ui/allowed? state :install-checklist)
        (el/form {:key (str version)
                  :on-submit (fn [e]
                               (.preventDefault e)
                               (let [text (.get (js/FormData. (.-currentTarget e)) "fields")]
                                 (when (js/confirm (str "Use these fields for future @guide check messages in this room?\n" text))
                                   (dispatch! [:act {:op :install-checklist :room (layout/room pane)
                                                     :text text :basis version}]))))}
          (el/p {} "Enter up to 12 distinct lowercase keys separated by spaces. Guide checks reported keys only. No tools or model calls.")
          (el/input {:aria-label "Required checklist keys" :name "fields" :required true
                     :placeholder "contact summary consent" :maxlength 240
                     :pattern "[a-z][a-z0-9\\-]{0,31}( [a-z][a-z0-9\\-]{0,31}){0,11}"})
          (el/button {:type "submit" :disabled (boolean waiting)} "Review checklist"))))))

(defn- options [choices current]
  (mapv (fn [[v label]] (el/element :option {:key v :value v :selected (= current v)} label)) choices))

(defn- model-select [{:keys [routes route catalog]} label value choices waiting change! & [wiki-agent]]
  (el/element :label {:class "assignment-setting"}
    (el/span {} (if (= label "Room model") label "Model"))
    (el/element :select
      {:key (str label "-" value) :aria-label label :disabled (boolean waiting)
       :on-change (fn [e]
                    (let [choice (.. e -target -value)
                          target (if (= choice "inherit") route choice)]
                      (set! (.. e -target -value) value)
                      (when (or (nil? target) (= "off" target) (and (= "rehearsal" target) (not wiki-agent))
                                (js/confirm (str "Use " (routes/label catalog target)
                                                 " for future direct requests? This starts a fresh conversation. "
                                                 "Agents can query the entire room, including prior posts and internal Run traces. Results and authorized Memory content can be sent "
                                                 "to the provider and charged to the room."
                                                 (when wiki-agent
                                                   (str "\n\nAlso enable hourly wiki proposals by " (:handle wiki-agent)
                                                        " using new posts from everyone, including Post only and agent replies, and project Memory. Changes require review.")))))
                        (change! choice))))}
      (options (cond-> (into choices (mapv #(vector % (routes/option-label catalog %)) routes))
                 (not (some #{value} (concat (mapv first choices) routes))) (conj [value "Model unavailable"]))
               value))))

(defn- choice
  "One setting of an agent as a list. `:confirm` holds what to ask before some
   of the values."
  [{:keys [label agent value choices waiting] warnings :confirm} change!]
  (el/element :label {:class "assignment-setting"}
    (el/span {} label)
    (el/element :select
      {:key (str label "-" value) :aria-label (str label " · " agent) :disabled (boolean waiting)
       :on-change (fn [e]
                    (let [next (.. e -target -value)]
                      (set! (.. e -target -value) value)
                      (when (or (nil? (get warnings next)) (js/confirm (get warnings next)))
                        (change! next))))}
      (options choices value))))

(defn- assignment-controls [{:keys [workspace pane waiting]} dispatch!]
  (let [base {:room (layout/room pane) :basis (:agent-version workspace)}
        model (:models workspace)
        manage? (:manage-agents? workspace)
        policies [["contextual" "Contextual"] ["mention" "Local · mention"]
                  ["always" "Local · every post"] ["manual" "Local · /ask"]]]
    (el/div {:class "memory-links"}
      (mapv (fn [{:keys [handle id name active policy persona override instructions template ask answers] :as assignment}]
              (el/details {:key id :class "assignment"}
                (el/summary {:class "assignment-name"}
                  (el/strong {} name) (el/span {} (str handle " · " (if active persona "Paused"))))
                (when (and manage? active (= policy "contextual") (:models workspace))
                  (model-select model (str "Direct reply model for " handle) (or override "inherit")
                                [["inherit" (str "Room default · " (routes/label (:catalog model) (or (:route model) "Off")))]
                                 ["off" "Off"]] waiting
                                #(dispatch! [:act (assoc base :op :set-agent :agent id :policy policy :route %)])))
                (when (= id (get-in model [:active :agent]))
                  (let [{:keys [provider model adapter]} (get-in model [:active :model-spec])]
                    (el/element :small {} (str "Current Run · " provider " · " model " · " adapter))))
                (when (= id (get-in model [:pending :agent]))
                  (el/element :small {} (str "After this Run · " (routes/label (:catalog model) (get-in model [:pending :route])))))
                (if manage?
                  (el/element :label {:class "assignment-setting"}
                    (el/span {} "Participation")
                    (el/element :select
                      {:key (str id "-" (:agent-version workspace))
                       :aria-label (str "Response policy for " handle) :disabled (boolean waiting)
                       :on-change (fn [e]
                                    (let [choice (.. e -target -value)]
                                      (set! (.. e -target -value) (if active policy "pause"))
                                      (when (or (not= "remove" choice) (js/confirm (str "Remove " handle " from this room?")))
                                        (dispatch! [:act (assoc base :op :set-agent :agent id :policy choice)]))))}
                      (options (into policies [["pause" "Paused"] ["remove" "Remove…"]]) (if active policy "pause"))))
                  (el/span {} (if active (get (into {} policies) policy) "Paused")))
                (when (and manage? model active (= policy "contextual"))
                  (el/div {}
                    (mapv (fn [[setting label confirmation]]
                            (let [enabled? (get assignment setting true)]
                              (el/element :label {:key setting :class "assignment-setting"}
                                (el/span {} label)
                                (el/input {:type "checkbox" :checked enabled? :disabled (boolean waiting)
                                           :on-change (fn [e]
                                                        (set! (.. e -target -checked) enabled?)
                                                        (when (or enabled? (js/confirm confirmation))
                                                          (dispatch! [:act (assoc base :op :set-agent :agent id
                                                                                   :policy policy setting (not enabled?))])))}))))
                          [[:listen "Reads the conversation"
                                    (str "Give " handle " the latest of this room's conversation with each request? It goes to the provider of its model, up to about 20,000 tokens each time. This starts a fresh conversation.")]
                           [:compact "Summarize long Runs"
                            "Allow the same model to summarize earlier steps using the Run’s budget?"]])
                    (el/element :small {} (if (:compact assignment)
                                            "Near its context limit, the same model can summarize earlier steps using the Run’s budget."
                                            "The Run stops if its next step no longer fits the model’s context."))))
                (when (and manage? model active (= policy "contextual") (not (:personal? model)))
                  (el/div {}
                    (choice {:label "Who can ask" :agent handle :value (or ask "owner") :waiting waiting
                             :choices [["owner" "Only me"] ["room" "Everyone in the room"]]
                             :confirm {"room" (models/for-everyone handle)}}
                            #(dispatch! [:act (assoc base :op :set-agent :agent id :policy policy :ask %)]))
                    (choice {:label "Answers" :agent handle :value (or answers "mentions") :waiting waiting
                             :choices [["mentions" "When mentioned"] ["questions" "Also questions to nobody in particular"]
                                       ["decides" "Reads along and decides"]]
                             :confirm {"questions" (str "Send questions that end in ? and mention nobody to " handle ", with the last posts of the room?")
                                       "decides" (str "Let " handle " read every message that mentions nobody, with the last posts of the room?\n\n"
                                                      "Each message is one request to its model and costs credit, also when it says nothing.")}}
                            #(dispatch! [:act (assoc base :op :set-agent :agent id :policy policy :answers %)]))))
                (when-let [w (get-in model [:workspaces id])]
                  (el/button {:class "thread-action" :disabled (boolean waiting)
                              :on-click #(when (js/confirm (str "Refresh " name " from current Memories? "
                                                                "Discard private files and REPL state and start a fresh conversation. Submitted proposals remain available."))
                                           (dispatch! [:act {:op :refresh-workspace :agent id :workspace w
                                                             :room (:room base) :basis (:position model)}]))}
                    "Refresh workspace…"))
                (when (and manage? template active (:models workspace))
                  (el/details {:key (str id "-instructions-" (:agent-version workspace))}
                    (el/summary {} "Instructions")
                    (el/p {} template)
                    (el/form {:on-submit (fn [e]
                                           (.preventDefault e)
                                           (let [data (js/FormData. (.-currentTarget e))]
                                             (dispatch! [:act (assoc base :op :set-agent :agent id :policy policy
                                                                    :instructions (.get data "instructions"))])))}
                      (el/element :textarea {:name "instructions" :maxlength 1500 :rows 3
                                    :aria-label (str "Room instructions for " handle)
                                    :placeholder "Additional instructions in this room"
                                    :ref (fn [^js node] (when node (set! (.-defaultValue node) (or instructions ""))))})
                      (el/button {:type "submit" :disabled (boolean waiting)} "Save and start fresh"))))))
            (filterv :id (:agents workspace)))
      (when manage?
        (ui/add "Add an agent"
          (el/form {:class "file-toolbar" :key (str (:agent-version workspace))
                    :on-submit (fn [e]
                                 (.preventDefault e)
                                 (let [data (js/FormData. (.-currentTarget e))]
                                   (dispatch! [:act (assoc base :op :add-agent :name (.get data "name")
                                                          :handle (.get data "handle") :persona (.get data "persona")
                                                          :policy (.get data "policy"))])))}
            (el/input {:name "name" :placeholder "Display name" :aria-label "Agent name" :required true :maxlength 48})
            (el/input {:name "handle" :placeholder "Handle without @" :aria-label "Agent handle"
                       :pattern "[a-zA-Z][a-zA-Z0-9\\-]{0,30}" :required true :maxlength 31})
            (el/element :select {:name "persona" :aria-label "Agent persona"}
              (options [["secretary" "Secretary"] ["reviewer" "Reviewer"] ["researcher" "Researcher"]] "secretary"))
            (el/element :select {:name "policy" :aria-label "Response policy"} (options policies (if (:route model) "contextual" "mention")))
            (el/button {:type "submit" :disabled (boolean waiting)} "Add agent"))))
      (when-not (:models workspace)
        (el/element :small {} "Local scripts run without a model.")))))

(defn guide-controls [{:keys [pane workspace waiting] :as state} dispatch!]
  (let [id (layout/room pane)]
    (when (ui/allowed? state :set-guide)
      (let [enabled (:guide-enabled workspace)]
        (ui/row "guide"
          (el/strong {} "Guide")
          (el/span {} (if enabled "Local" "Paused"))
          (icons/tool (if enabled :pause :play) (if enabled "Pause Guide" "Enable Guide")
                      #(dispatch! [:act {:op :set-guide :room id :enabled (not enabled)
                                         :basis (:guide-version workspace)}]) waiting)
          (icons/tool :inspect "Inspect Guide"
                      #(let [tab (layout/settings-tab pane)]
                         (when (not= tab pane) (dispatch! [:layout :open tab]))
                         (dispatch! [:source tab {:op :program}]))))))))

(defn- room-mirrors [room {:keys [room-mirrors room-mirror-reply]} dispatch!]
  (when (seq room-mirrors)
    (el/div {:class "memory-links"}
      (el/h3 {} "Shared file mirrors")
      (el/p {} "Opening a version checks the source. Previews close after one minute.")
      (mapv
        (fn [{:keys [id owner? label]}]
          (let [title (str (or label "Shared mirror") " · " (subs id 0 8))
                reply (when (= id (:selection room-mirror-reply)) room-mirror-reply)
                send! #(dispatch! [:file-mirror (assoc % :room room :id id)])]
            (el/div {:key id}
              (el/button {:disabled (boolean (:pending room-mirror-reply))
                          :on-click #(send! {:action :room-read})}
                (str "Open " title))
              (when owner?
                (el/button {:on-click #(when (js/confirm (str "Withdraw “" title "” from the room?"))
                                         (send! {:action :withdraw}))}
                  "Withdraw access"))
              (when (:pending reply) (el/p {:role "status"} "Checking access…"))
              (when (:error reply) (el/p {:role "alert"} "This version is unavailable."))
              (when (:shared-view reply)
                (el/div {}
                  (el/strong {} (:label reply))
                  (when (:name reply)
                    (el/div {}
                      (el/p {} (str (:name reply) " · " (:size reply) " bytes"))
                      (el/pre {} (or (:text reply) "No plain text preview."))))
                  (mapv (fn [index {:keys [name folders]}]
                          (el/button {:key index :on-click #(send! {:action :room-read :index index})}
                            (str/join " / " (conj folders name)))) (range) (:files reply)))))))
        room-mirrors))))

(defn- group-availability [directory data sharing grants password? pending? dispatch!]
  (let [rooms (remove :personal? directory)
        titles (frequencies (map :title rooms))
        label (fn [{:keys [id title]}] (if (> (titles title) 1) (str title " · " id) title))
        offered (remove #(get grants (:id %)) rooms)]
    (when (seq rooms)
      (el/div {}
        (mapv (fn [{:keys [id] :as room}]
                (el/button {:key id :class "thread-action" :disabled pending?
                            :on-click #(dispatch! [:room-calendar (assoc data :target id :stop-gaps (get grants id))])}
                  (str "Stop sharing availability with " (label room))))
              (filter #(get grants (:id %)) rooms))
        (when (seq offered)
          (el/details {:class "room-source"}
            (el/summary {} "Share availability with a room")
            (el/p {:class "team-note"}
              "Current and future members can ask the room’s assistants for common gaps with you. They must include their own calendars. Gaps can reveal your schedule. Answers can stay in room history and reach linked chats. Event details stay private.")
            (el/form {:class "settings-rename"
                      :on-submit (fn [e]
                                   (.preventDefault e)
                                   (let [target (.get (js/FormData. (.-currentTarget e)) "target")]
                                     (dispatch! [:room-calendar
                                                 (settings/confirmation e (assoc data :target target :allow-gaps sharing))])))}
              (el/element :select {:name "target" :aria-label "Room for availability" :required true}
                (el/element :option {:value ""} "Choose a room…")
                (options (mapv (juxt :id label) offered) nil))
              (when password? (settings/confirm-password "Confirm password for room availability"))
              (el/button {:type "submit" :disabled pending?} "Share availability"))))))))

(defn- personal-calendar [room {:keys [account address revision password? sharing observed calendar-list? additional gap-grant gap-rooms directory]}
                           reply dispatch!]
  (let [target {:room room :account account}
        request (assoc target :revision revision)
        pending? (boolean (:pending reply))
        choices (when (= revision (:revision reply)) (:choices reply))
        shown (set (map :source-key additional))
        active (fn [data sharing observed grant grants text]
                 (el/div {:key sharing}
                   (el/p {:role "status"} (if observed (str "Last updated " (.toLocaleString (js/Date. observed)))
                                             "Waiting for a complete calendar update."))
                   (if grant
                     (el/div {}
                       (el/p {:class "team-note"} "Your assistants can check gaps on this calendar.")
                       (el/button {:class "thread-action" :disabled pending?
                                   :on-click #(dispatch! [:room-calendar (assoc data :stop-gaps grant)])}
                         "Stop checks in My assistants"))
                     (el/details {:class "room-source"}
                       (el/summary {} "Let my assistants check availability")
                       (el/p {:class "team-note"}
                         "When you ask in My assistants, the model can see gaps across calendars you allow. Event details stay private. Answers may remain in your history after you stop.")
                       (el/form {:class "settings-rename"
                                 :on-submit (fn [e]
                                              (.preventDefault e)
                                              (dispatch! [:room-calendar (settings/confirmation e (assoc data :allow-gaps sharing))]))}
                         (when password? (settings/confirm-password))
                         (el/button {:type "submit" :disabled pending?} "Allow availability checks"))))
                   (group-availability directory data sharing grants password? pending? dispatch!)
                   (el/button {:class "thread-action" :disabled pending?
                               :on-click #(dispatch! [:room-calendar (assoc data :stop sharing)])} text)))]
    (el/div {:class "memory-links connections" :key (str account revision)}
      (el/h3 {} (str "Personal calendar · " address))
      (el/p {:class "team-note"}
        (str "Only you see these events in My assistants and Timelines. Private and confidential events show as Busy. "
             "Refreshes every five minutes, even after sign-out, until you stop or the host restarts."))
      (el/strong {} "Primary calendar")
      (if sharing
        (active target sharing observed gap-grant gap-rooms "Stop personal calendar")
        (el/form {:class "settings-rename"
                  :on-submit (fn [e]
                               (.preventDefault e)
                               (dispatch! [:room-calendar (settings/confirmation e request)]))}
          (when password? (settings/confirm-password))
          (el/button {:type "submit" :disabled pending?} "Show my calendar")))
      (mapv (fn [{:keys [name choice sharing observed gap-grant gap-rooms]}]
              (el/div {:key choice}
                (el/strong {} name)
                (active (assoc target :choice choice) sharing observed gap-grant gap-rooms (str "Stop showing " name)))) additional)
      (when calendar-list?
        (el/div {}
          (el/button {:class "thread-action" :disabled pending?
                      :on-click #(dispatch! [:room-calendar (assoc request :discover? true)])}
            (if choices "Refresh calendar list" "Find other calendars"))
          (when choices
            (let [available (filterv #(not (shown (:source-key %))) choices)]
              (if (seq available)
                (el/form {:class "settings-rename"
                          :on-submit (fn [e]
                                       (.preventDefault e)
                                       (let [choice (.get (js/FormData. (.-currentTarget e)) "choice")]
                                         (dispatch! [:room-calendar (settings/confirmation e (assoc request :choice choice))])))}
                  (el/element :select {:name "choice" :aria-label "Additional calendar" :required true}
                    (el/element :option {:value ""} "Choose a calendar…")
                    (options (mapv (juxt :choice :name) available) nil))
                  (when password? (settings/confirm-password))
                  (el/button {:type "submit" :disabled pending?} "Show selected calendar"))
                (el/p {:role "status"} "No other readable calendars found."))))))
      (when pending?
        (el/p {:role "status"} (cond (:discover? reply) "Finding calendars…" password? "Updating…"
                                     :else "Confirm on your paired terminal if prompted.")))
      (when (:error reply)
        (el/p {:role "alert"} (cond (= :login (:error reply)) "Check your Simmis password."
                                   (:discover? reply) "Could not list calendars. Check the account in Personal settings."
                                   :else "Could not change your calendar. Check the account or refresh the calendar list."))))))

(defn- team-calendar [room calendar calendar-reply dispatch!]
  (when-let [{:keys [provider address calendar label titles? room-calls? revision sharing observed needs-terminal?]} calendar]
    (el/div {:class "memory-links" :key label}
      (el/h3 {} (str "Team calendar · " label))
      (el/p {} (str (name provider) " · " address " · " calendar))
      (el/p {:class "team-note"}
        (str "All current and future readers see "
             (if titles? "times and event titles" "busy times")
             (when room-calls? " and links to room calls")
             " in Timelines. Room assistants can find gaps in shared calendars. Private events show only busy times. Sharing continues after sign-out until stopped or this host restarts."))
      (when sharing
        (el/p {:role "status"} (if observed
                                 (str "Last updated " (.toLocaleString (js/Date. observed)))
                                 "Waiting for a complete calendar update.")))
      (cond
        (and needs-terminal? (not sharing))
        (el/p {:class "team-note"} "Pair a local terminal before sharing a calendar with this room.")
        revision
        (el/button {:class "thread-action" :disabled (boolean (:pending calendar-reply))
                    :on-click #(dispatch! [:room-calendar (if sharing {:room room :label label :stop sharing}
                                                             {:room room :label label :revision revision})])}
          (if sharing "Stop sharing calendar" "Share calendar in Timelines"))
        :else (el/p {:class "team-note"} "Connect calendar access in Personal settings first."))
      (when (:pending calendar-reply)
        (el/p {:role "status"} (if sharing "Stopping…" "Confirm on your paired terminal.")))
      (when (:error calendar-reply)
        (el/p {:role "alert"} "Could not change sharing. Check the account and room settings.")))))

(defn view [{:keys [workspace pane directory waiting] :as state} dispatch!]
  (let [id (layout/room pane)]
    (el/div {:class "room-preferences room-settings"}
      (ui/heading (str (:title (navigation/room-info directory id)) " · Settings")
                  (icons/tool :back "Back to conversation" #(dispatch! [:layout :open (layout/pane :room id)])))
      (settings/room state (navigation/room-info directory id) dispatch!)
      (navigation/links state dispatch!)
      (let [info (navigation/room-info directory id)]
        (when (and (or (:captions? info) (:records-calls? info)) (ui/allowed? state :set-call-default))
          (el/div {:class "memory-links"}
            (el/h3 {} "Calls")
            (mapv (fn [[kind here? on? label]]
                    (when here?
                      (el/element :label {:key kind}
                        (el/input {:type "checkbox" :disabled (boolean waiting) :checked (boolean on?)
                                   :on-change #(dispatch! [:act {:op :set-call-default :room id :kind kind
                                                                 :enabled (.. % -target -checked)
                                                                 :basis (:call-version info)}])})
                        (str " " label " · anyone in a call can turn it off"))))
                  [["transcript" (:captions? info) (:offer-captions? info) "Write down what is said"]
                   ["video" (:records-calls? info) (:offer-video? info) "Record video"]]))))
      (room-mirrors id state dispatch!)
      (mapv (fn [{:keys [account label] :as item}]
              ((if account personal-calendar team-calendar) id (assoc item :directory directory)
               (get-in state [:calendar-replies (or account label)]) dispatch!))
            (:calendars state))
      (external/settings state (navigation/room-info directory id) dispatch!)
      (when (:manage-agents? workspace)
        (el/div {:class "memory-links"}
          (el/h3 {} "Agents")
          (guide-controls state dispatch!)
          (checklist state dispatch!)
          (assignment-controls state dispatch!)
          (requests/permissions state dispatch!)
          (when-let [model (:models workspace)]
            (let [monitor (get-in workspace [:automations :monitor])
                  candidates (filter #(and (:active %) (= "contextual" (:policy %)) (not (:override %)))
                                     (:agents workspace))
                  default (when (and monitor (not (:personal? (navigation/room-info directory id)))
                                     (nil? (:route model)) (= 1 (count candidates))
                                     (not-any? #(= :wiki (get-in % [:plan :kind])) (:activities monitor)))
                            (first candidates))
                  wiki-agent (when (and default (not (:skip-wiki? (:editor state)))) default)]
              (el/div {}
                (model-select model "Room model" (or (:route model) "off") [["off" "Off"]] waiting
                              #(dispatch! [:act (cond-> {:op :set-room-model :room id :basis (:version model) :route %}
                                                  (and wiki-agent (not= "off" %))
                                                  (assoc :agent (:id wiki-agent) :coverage "room" :monitor-basis (:basis monitor)))])
                              wiki-agent)
                (when-let [note (routes/pricing (:catalog model) (:route model))] (el/p {} note))
                (when default
                  (el/element :label {:class "assignment-setting"}
                    (el/span {} (str "Hourly wiki proposals by " (:handle default)))
                    (el/input {:type "checkbox" :checked (boolean wiki-agent)
                               :on-change #(dispatch! [:editor pane (assoc (:editor state) :skip-wiki? (not (.. % -target -checked)))])})))
                (when (and monitor (not default) (not (:personal? (navigation/room-info directory id))))
                  (activity-panel/wiki-settings state dispatch! monitor)))))
          (el/details {:class "room-advanced"}
            (el/summary {} "Advanced")
            (when-let [{:keys [revision files commit]} (:source workspace)]
              (el/details {:class "room-source"}
                (el/summary {} (str "Installed template · " (count files) " files"))
                (el/p {} (str commit " · Initial revision. Browse the room’s own Memory for current files."))
                (mapv (fn [path]
                        (el/button {:key path :on-click #(dispatch! [:source pane {:path path :revision revision}])}
                                   path)) files))))
          (when-let [selected (:source-file state)]
                (el/div {:class "room-source"} (el/strong {} (or (:name selected) (:path selected)))
                  (el/pre {} (or (:text selected) (:source selected) (when (:error selected) "Source unavailable") "Loading…")))))))))
