(ns is.simm.desktop.team
  "Shared room projections. All writes use the host's operation catalog."
  (:require [is.simm.desktop.syntax :as syntax]
            [is.simm.desktop.icons :as icons]
            [is.simm.desktop.preview :as preview]
            [is.simm.desktop.activity :as activity-panel]
            [is.simm.desktop.controls :as ui]
            [is.simm.desktop.command-status :as command-status]
            [is.simm.desktop.settings :as settings]
            [is.simm.desktop.layout :as layout]
            [is.simm.desktop.reviews :as reviews]
            [is.simm.desktop.session :as session]
            [is.simm.desktop.library :as library]
            [is.simm.desktop.block-panel :as block-panel]
            [is.simm.desktop.timeline :as timeline]
            [is.simm.desktop.notebook :as notebook]
            [is.simm.desktop.model-panel :as models]
            [is.simm.desktop.markdown :as markdown]
            [is.simm.desktop.simulations :refer [money]]
            [is.simm.desktop.shop :as shop]
            [is.simm.desktop.scorecard :as scorecard]
            [is.simm.desktop.separator :as separator]
            [is.simm.desktop.navigation :as navigation]
            [clojure.string :as str]
            [org.replikativ.spindel.incremental.interval :as iv]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.dom.elements :as el]))

(defn allowed? [state op]
  (some #{(str "simmis_" (name op))} (:actions state)))

(defn- button [dispatch! title event disabled]
  (el/button {:class "btn desk-action" :disabled (boolean disabled)
              :on-click (fn [_] (dispatch! event))} title))

(defn- nav [dispatch! label destination]
  (button dispatch! label [:layout :open destination] false))

(defn- focus-composer! [event]
  (when-let [box (some-> (.-currentTarget event) (.closest ".conversation") (.querySelector "textarea"))]
    (.focus box)))

(defn- picker [{:keys [pane directory editor files] :as state} dispatch!]
  (let [room (layout/room pane)
        attachments (:memories (navigation/room-info directory room))
        selection (:picker editor)
        request (:citation state)
        select! #(dispatch! [:editor pane (assoc editor :picker % :record-preview nil)])
        base (select-keys request [:memory :generation])
        open! #(select! {:memory (:id %) :generation (:generation %) :folder "/"})]
    (when (seq attachments)
      (if-not request
        (el/button {:class "thread-action" :on-click #(open! (or (some (fn [m] (when (:default? m) m)) attachments)
                                                                 (first attachments)))}
          "Cite file")
        (el/div {:class "revision-picker"}
          (el/div {:class "file-toolbar"}
            (mapv (fn [m]
                    (el/button {:key (:id m) :disabled (= (:memory request) (:id m))
                                :on-click #(open! m)} (:title m))) attachments)
            (el/button {:on-click #(select! nil)} "Close"))
          (el/input {:placeholder "Search paths and press Enter" :aria-label "Search files to cite"
                     :on-keydown (fn [e]
                                   (when (and (= "Enter" (.-key e)) (not (.-isComposing e)))
                                     (let [needle (str/trim (.. e -target -value))]
                                       (select! (merge base (if (seq needle) {:search needle} {:folder "/"}))))))})
          (when (not= "/" (:folder request))
            (el/button {:on-click #(select! (assoc base :folder "/"))} "Back to root"))
          (cond
            (nil? files) (el/span {} "Loading…")
            (:error files) (el/span {} "Files unavailable")
            (empty? (:files files)) (el/span {} "No files here")
            :else
            (mapv (fn [{:keys [path folder?]}]
                    (el/button {:key path
                                :on-click (fn [e]
                                            (if folder?
                                              (select! (assoc base :folder path))
                                              (let [ref (session/reference directory
                                                          (layout/attachment room {:id (:memory base) :generation (:generation base)})
                                                          path (:revision files))]
                                                (focus-composer! e)
                                                (select! nil)
                                                (dispatch! [:cite pane ref]))))}
                      (str path (when folder? "/")))) (:files files)))
          (when (:next files)
            (el/button {:on-click #(select! (assoc selection :after-path (:next files)))} "More files")))))))

(defn- chat-mode [workspace draft replying]
  (let [text (or (:text draft) "")
        token (when-not (:dismissed? draft)
                (second (re-find #"(?:^|\s)(@[A-Za-z0-9-]*)$" text)))
        shortcuts (when-not (:dismissed? draft)
                    (filterv #(and (:value %) (<= (count (:value %)) 4000)) (timeline/suggestions workspace text)))]
    {:addressed (session/direct-assistant workspace draft
                                         (when-not (and (:thread workspace)
                                                        (= replying (:thread workspace))
                                                        (not (get-in workspace [:thread-review :decision]))
                                                        (re-find #"^\s*(?:/ask\s+)?@" text)) replying))
     :share (when-not (or (:citation draft) (:route draft) (re-find #"^\s*/|@" text))
              (:sharing workspace))
     :blank? (str/blank? text)
     :paused? (and (false? (:guide-enabled workspace))
                   (boolean (re-find #"^\s*@guide(?:[\s,:]|$)" (str/lower-case text))))
     :shortcuts shortcuts
     :token token
     ;; A paste can change the prefix while keeping the same mention.
     :prefix (when token (subs text 0 (- (count text) (count token))))}))

(defn- compose [{:keys [workspace drafts waiting pane] :as state} dispatch! op]
  (let [memory? (= op :propose)
        {:keys [basis page agents chat root]} workspace
        draft (or (get drafts pane) (when memory? {:basis basis :text page}))
        text (or (:text draft) "")
        replying (session/reply-to pane draft)
        parent (when (:reply draft) (some #(when (= replying (:id %)) %) (conj chat root)))
        stale? (and memory? (not= basis (:basis draft)))
        {:keys [addressed paused? blank? token prefix shortcuts] :as mode} (when-not memory? (chat-mode workspace draft replying))
        routes (get-in workspace [:models :routes])
        direct? (and (:session addressed) (:route addressed) (some #{(:route addressed)} routes))
        sharing (when-not (or memory? direct? addressed) (:share mode))
        run-busy? (or (get-in workspace [:models :blocked?])
                      (models/running? (first (get-in workspace [:models :runs])))
                      (not (pos? (get-in workspace [:models :microdollars] 0))))
        disabled? (or (and direct? run-busy?)
                      waiting paused? (if memory? (or (str/blank? text) (= page text)) blank?))
        post [(if memory? :act :send-chat)
              (cond-> {:op op :room (layout/room pane)}
                memory? (merge (select-keys draft [:text :basis]))
                replying (assoc :reply replying)) pane]
        send (if direct?
               [:send-chat (merge {:op :ask-model :agent (:id addressed) :route (:route addressed)
                                   :room (layout/room pane)}
                                  (if-let [review (get-in workspace [:thread-review :review])]
                                    {:review review}
                                    (if-let [thread (:thread workspace)]
                                      {:thread thread} {:direct (:session addressed)}))) pane]
               (cond-> post sharing (assoc-in [1 :share] (:scope sharing))))
        changed #(assoc (dissoc draft :dismissed?) :text %)
        edit! #(dispatch! [:draft pane (changed %)])
        suggestions (when token
                      (filterv #(and (:active %) (str/starts-with? (:handle %) (str/lower-case token)))
                               (concat agents (:members workspace))))
        complete-handle! #(edit! (str prefix % " "))
        complete! #(if (seq suggestions)
                     (complete-handle! (:handle (first suggestions)))
                     (edit! (:value (first shortcuts))))]
    (el/div {:class (if memory? "team-stack" "team-stack message-composer")}
      (when (and (not memory?) (:models workspace) (not replying))
        (models/controls state dispatch!))
      (when (:reply draft)
        (el/button {:class "thread-action" :on-click #(dispatch! [:reply pane nil])}
          (str "Reply to " (or (:author parent) "earlier message") " · cancel")))
      (when (seq shortcuts)
        (el/div {:class "composer-menu"}
          (mapv (fn [{:keys [name label value]}]
                  (el/button {:key name :on-click (fn [e] (focus-composer! e) (edit! value))}
                    (el/strong {} name) (el/span {} label))) shortcuts)))
      (when (seq suggestions)
        (el/div {:class "composer-menu"}
          (mapv (fn [{:keys [handle name policy]}]
                  (el/button {:key handle :on-click (fn [e] (focus-composer! e) (complete-handle! handle))}
                    (el/strong {} handle)
                    (el/span {} (str name (when (= policy "manual") " · use /ask to wake")))))
                suggestions)))
      (el/element :textarea
        {:aria-label (if memory? "Checklist revision" "Team message")
         :placeholder (cond memory? "Write a revision…" replying "Reply in this thread…" (some #(and (:active %) (= "always" (:policy %))) agents)
                            (str "Message " (str/join ", " (map :name (filter #(and (:active %) (= "always" (:policy %))) agents))) "…")
                            :else "Message the room · @ to mention")
         ;; Chat is native between semantic changes. A controlled :value
         ;; would restore the last published string after every input.
         :on-commit (fn [^js box]
                      (when (not= text (.-value box)) (set! (.-value box) text))
                      nil)
         :rows (if memory? 4 2) :maxlength 4000
         ;; The command retains its submitted draft. A newer reply selection
         ;; or body must stay editable while the acknowledgement is in flight.
         :disabled (boolean (and waiting memory?))
         :on-input (fn [event]
                     (let [next (changed (.. event -target -value))
                           native? (and (not memory?) (= mode (chat-mode workspace next replying)))]
                       (dispatch! [(if native? :typing :draft) pane next])))
         :on-keydown (fn [e]
                       (when-not (or memory? (.-isComposing e) (= 229 (.-keyCode e)))
                         (cond
                           (and (or (seq suggestions) (seq shortcuts)) (= "Escape" (.-key e)))
                           (do (.stopPropagation e)
                               (dispatch! [:draft pane (assoc draft :dismissed? true)]))
                           (and (= "Enter" (.-key e)) (not (.-shiftKey e)))
                           (do (.preventDefault e)
                               (when-not (.-repeat e)
                                 (cond
                                   (or (seq suggestions) (seq shortcuts)) (complete!)
                                   (not disabled?) (dispatch! send)))))))})
      (if stale?
        (button dispatch! "Checklist changed · reload latest" [:draft pane nil] waiting)
        (el/div {:class "file-toolbar" :style {:justify-content "space-between"}}
          (when-not memory? (picker state dispatch!))
          (when-not memory?
            (el/element :small {:style {:color "var(--mono-text-secondary)"}}
              (cond
                paused? "Guide is paused. Remove @guide to post to the room."
                (and direct? run-busy?) "Room busy or out of budget"
                sharing (str "Include in the next prompt for " (str/join ", " (:handles sharing)))
                direct? "Enter to send · Shift+Enter for a new line"
                (and addressed (:route addressed)) "Assigned model unavailable · Room post only"
                (and addressed (not (:models workspace))) "No model is enabled in this room."
                (and addressed (= "off" (:override addressed))) "Direct replies off · Room post only"
                addressed "Choose a model in Room settings"
                :else "Enter to send · Shift+Enter for a new line")))
          (when (or direct? sharing)
            (el/button {:class "thread-action" :disabled (boolean (or waiting blank?))
                        :title "Skip direct dispatch. Later thread requests may quote this post. Room agents and wiki maintenance can still read it."
                        :on-click #(dispatch! post)} "Post only"))
          (el/button {:class "btn desk-action" :disabled (boolean disabled?)
                      :on-click #(dispatch! send)}
            (cond memory? "Propose revision" (and direct? (:thread-review workspace)) "Request changes" direct? (str "Send to " (:name addressed))
                  sharing "Share in room" :else "Post message")))))))

(defn- review [{:keys [waiting] :as state} dispatch! id stale?]
  (when (allowed? state :resolve)
    (let [act #(vector :act {:op :resolve :room (or (layout/room (:pane state)) "team") :proposal id :decision %})]
      (el/div {:class "intake-actions"}
        (button dispatch! "Approve proposal" (act :approved) (or waiting stale?))
        (button dispatch! "Reject proposal" (act :rejected) waiting)))))

(defn- memory [{:keys [workspace] :as state} dispatch!]
  (let [{:keys [page basis pending people]} workspace
        shared? (layout/document (:pane state))]
    (el/div {:class "team-stack"}
      (when-not (layout/resource (:pane state))
        (el/div {:class "settings-heading"}
          (el/h2 {} (navigation/label (:names state) (:pane state)))
          (icons/tool :settings "Memory settings" #(dispatch! [:layout :open (layout/settings-tab (:pane state))]))))
      (library/view state dispatch!)
      (when-not (or (:files-only? workspace) (layout/resource (:pane state)))
        (el/div {:class "team-stack"}
      (el/h3 {} (str (if (= "team" (or (:memory workspace) (layout/room (:pane state)))) "Consultation checklist" "Working notes")
                     " · revision " basis))
      (el/p {:class "team-note"} page)
      (if shared?
        (el/p {:class "read-only"} "Checklist is read only in this room")
        (compose state dispatch! :propose))
      (when-not shared? (el/h3 {} (str "Proposed revisions · " (count pending))))
      (mapv (fn [{:keys [command actor text] from :basis}]
              (el/div {:class "team-item" :key command}
                (el/strong {} (str (people actor) " · from " from (when (not= from basis) " · superseded")))
                (el/p {:class "team-note"} text)
                (review state dispatch! command (not= from basis))))
            pending))))))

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
                       :set-guide (if enabled "enabled Guide" "paused Guide")
                       :resolve (name decision)
                       :experiment "saved a campaign"
                       :propose-file "submitted a note for review"
                       :propose "proposed a revision"
                       "updated the room"))))
            (reverse recent)))))

(defn- timestamp [ms]
  (when ms
    (let [at (js/Date. ms)]
      (el/element :time {:dateTime (.toISOString at) :title (.toLocaleString at)
                         :style {:margin-left "8px" :font-size "12px" :color "var(--mono-text-secondary)"}}
        (.toLocaleTimeString at js/undefined #js {:hour "2-digit" :minute "2-digit"})))))

(defn- guide-activity [{:keys [pane context?] :as state} dispatch!
                       {:keys [source-id current? model-calls tool-calls checklist]}]
  (el/details {:class "room-source"}
    (el/summary {} "Guide activity")
    (el/p {} (str "Local SCI · " model-calls " model calls · " tool-calls " tool calls"))
    (el/p {} (if checklist
                (str "Checklist at the time of this turn · " (str/join ", " (:fields checklist)))
                "Guide read the addressed message without a checklist."))
    (when checklist (el/code {} (str "Checklist " (:command checklist))))
    (el/code {} (str "Program " source-id))
    (when (and current? (allowed? state :program))
      (el/button {:class "thread-action"
                  :on-click (fn [_]
                              (let [tab (layout/settings-tab pane)]
                                (dispatch! [:layout :open tab])
                                (dispatch! [:source tab {:op :program}])))}
        "Inspect program"))))

(defn- discussion-link [pane dispatch! thread {:keys [replies more? author time]}]
  (el/button {:class "thread-summary" :data-peek (pr-str {:room (layout/room pane) :message thread}) :on-click #(reviews/open-thread! dispatch! pane thread)}
    (icons/icon :thread)
    (el/strong {} (str replies (when more? "+") (if (= 1 replies) " reply" " replies")))
    (when author (el/span {} (str " · " author)))
    (timestamp time)))

(defn- room-tools [{:keys [workspace pane context?]} info proposals target dispatch!]
  (let [members (filter :active (:members workspace))
        agents (filter :active (:agents workspace))
        roster (concat (map :name members) (map :handle agents))]
    (el/div {:class "conversation-tools"}
      (when (seq proposals) (reviews/menu proposals dispatch!))
      (preview/control :calendar "Browse by date" "Find messages and activity on a particular day in this room."
                       #(do (dispatch! [:editor :history {:room (layout/room pane) :source :calendar}])
                            (dispatch! [:layout :open :history])))
      (preview/control :participants "Participants"
                       (str (when (seq roster) (str (str/join ", " (take 4 roster)) (when (> (count roster) 4) "…") ". "))
                            (if context? "Hide room context." "Open room context to see people, agent activity and budget."))
                       #(dispatch! [:layout :context pane]))
      (when target
        (preview/control :memory (str "Open " (:title target))
                         "Browse files, wiki pages and revisions in the room’s default Memory."
                         #(dispatch! [:layout :open (layout/attachment (:id info) target)])))
      (when (:manage-agents? workspace)
        (preview/control :settings "Room settings" "Manage access, attached Memories and how agents participate."
                         #(dispatch! [:layout :open (layout/settings-tab pane)]))))))

(defn- author-hint [workspace author kind handle]
  (let [agent (when handle (some #(when (= handle (:handle %)) %) (:agents workspace)))
        member (when-not kind (some #(when (and (:active %) (= author (:name %))) %) (:members workspace)))]
    (preview/tip author
      (cond
        (= kind :automation) "Room automation · Published by a workflow"
        (= handle "@guide") "Local guide · @guide · No model calls"
        agent (str handle " · " (or (:persona agent) "Agent")
                   (if (:active agent) (str "\nMention " handle " in a room message.") " · Paused"))
        member (str (:handle member) " · " (str/capitalize (name (:role member))))
        :else (or handle "Room participant")))))

(defn- room-content [{:keys [workspace waiting pane window] :as state} dispatch!]
  (let [{:keys [chat units]} workspace
        id (layout/room (:pane state))
        info (navigation/room-info (:directory state) id)
        proposals (filterv #(= id (:room %)) (:workspace-reviews state))
        wiki (activity-panel/wiki-plan workspace)
        ;; Resolve explicit room links. An unqualified wiki name has no
        ;; unique Memory scope in a room with several attachments.
        chat-links {:rooms (set (map :id (:directory state)))
                    :open! #(dispatch! [:follow (layout/pane :room (:room %)) (:resource %)])}
        raw-chat chat
        by-run (merge (into {} (map (juxt :run identity)) proposals)
                      (into {} (map (juxt :review identity)) proposals))
        show! #(dispatch! [:window pane %])
        limit (or (:chat-limit workspace) 50)
        earlier! #(show! (if (< limit 200)
                           (cond-> (assoc window :limit (+ 50 limit))
                             (not (or (:before window) (:anchor window)))
                             (assoc :anchor (:id (last chat))))
                           {:before (:older workspace) :limit limit}))
        root (:root workspace)
        card (:simulation-card workspace)
        visible (into {} (map (juxt :id identity)) (cond-> chat root (conj root)))
        chat (timeline/room-rows chat root (:anchor workspace))
        rows (set (map :id chat))
        ;; Attach the current card to the original answer, even after later
        ;; Runs replace its submission. A recording has only a thread root.
        card-row (fn [{:keys [introduced-by discussion-id response]}]
                   (if root response (some rows [introduced-by discussion-id response])))
        by-message (group-by card-row proposals)
        summary-row (into {} (keep (fn [{:keys [discussion-id introduced-by]}]
                                     (when (rows introduced-by) [discussion-id introduced-by]))) proposals)
        summaries (into {} (keep (fn [{:keys [id discussion]}]
                                    (when discussion [(get summary-row id id) [id discussion]]))) raw-chat)
        target (some #(when (:default? %) %) (:memories info))]
    [(el/div {:class "conversation-heading"}
        (el/div {}
          (el/h2 {} (if root "Thread" (:title info)))
          (el/span {} (cond root (:title info)
                            units (str "Shared · " units " assessment units remaining")
                            :else "Private room"))
          (models/active-run state dispatch!))
        (if root
          (el/div {:class "conversation-tools"}
            (preview/control :back "Open room" (str "Return to the conversation in " (:title info) ".")
                             #(dispatch! [:layout :open (layout/base pane)])))
          (room-tools state info proposals target dispatch!)))
      (when (:execution (layout/resource pane))
        (if-let [receipt (:selected-execution workspace)]
          (el/div {:class "room-source"}
            (el/strong {} (str (or (:path receipt) "Scratch") " · " (name (:status receipt))))
            (when-let [mount (some #(when (and (= (:memory receipt) (:id %))
                                               (= (:generation receipt) (:generation %))) %) (:memories info))]
              (el/button {:on-click #(dispatch! [:follow (layout/attachment id mount)
                                                 {:path (:path receipt) :revision (:basis receipt)}])}
                "Open evaluated revision"))
            (syntax/block "clojure" (:code receipt))
            (notebook/output receipt))
          (when workspace (el/p {:role "alert"} "Execution unavailable."))))
      (el/div {:class "conversation-scroll" :aria-label (if root "Thread replies" "Room messages") :role "log"
               :ref timeline/follow! :data-loading (str (nil? workspace))
               :data-cursor (or (:before window) (:anchor window) "live")}
        (timeline/navigation chat (:newer workspace) #(when (or (:anchor window) (:before window)) (show! {})))
        (when (or (:anchor window) (:before window))
          (el/div {:class "file-toolbar"}
            (when (:newer workspace)
              (el/button {:class "thread-action" :on-click #(show! {:anchor (:newer workspace) :limit limit})} "Newer messages"))
            (el/button {:class "thread-action" :on-click #(show! {})} (if root "Latest replies" "Latest in room"))))
        (if (or root (seq chat))
          (el/div {:class "conversation-log"}
            (when (:older workspace)
              (el/button {:class "thread-action earlier" :on-click earlier!} "Earlier messages"))
            (mapv (fn [{:keys [author author-kind own-post? wiki-review schedule-ref assignment handle audience text id thread reply time parent work work-truncated?] evidence :guide-activity}]
                    (let [study (when (= id (:message card)) card)
                          cards (by-message id)
                          [discussion-id summary] (summaries id)]
                    (el/div {:key id :data-message id :class (str "message-row" (when evidence " assistant-message") (when (= id (:anchor workspace)) " anchored"))}
                      (el/span {:class "message-avatar" :tabindex 0 :aria-label author
                                :data-peek (author-hint workspace author author-kind handle)}
                        (some-> author first str/upper-case))
                      (el/div {}
                        (el/strong {} (if study "Juniper House · Analyst" author))
                        (when assignment (el/element :small {:title assignment} (str " · Agent " handle)))
                        (timestamp time)
                        (when (seq audience)
                          (el/element :small {:title (str/join ", " (map :actor audience))}
                            (str " → " (str/join ", " (map #(or (:handle %) (:author %)) audience)))))
                        (when (and reply (not= reply (:id root)))
                          (let [parent (or parent (visible reply))]
                            (el/button {:class "parent-preview" :aria-label "Go to parent message"
                                        :data-peek (if (visible reply) (preview/tip (:author parent) (apply str (take 280 (:text parent))))
                                                       (pr-str {:room (layout/room pane) :message reply}))
                                        :on-click #(show! {:anchor reply})}
                              (if parent (str "↳ " (:author parent) (when (:assignment parent) (str " " (:handle parent))) " · " (-> (js/Array.from (:text parent)) (.slice 0 96) (.join "")))
                                  "↳ Show parent"))))
                        (timeline/activity work)
                        (when work-truncated? (el/span {} "Showing the first 32 actions only"))
                        (cond
                          study (shop/inline (layout/room pane) study dispatch!)
                          schedule-ref (activity-panel/inline state dispatch! schedule-ref text)
                          (and (seq cards) (= :automation author-kind) (str/starts-with? text "Proposal · ")) nil
                          (= :automation author-kind) (el/p {:class "schedule-post"} text)
                          :else (el/div {:class "message-body" :ref timeline/measure-body!} (markdown/view text chat-links)))
                        (mapv #(reviews/card dispatch! nil %) cards)
                        (when (and summary (not root))
                          (discussion-link pane dispatch! discussion-id summary))
                        (when-let [review (by-run wiki-review)] (reviews/card dispatch! nil review))
                        (when (and layout/examples? (= "studio" (layout/room pane)) (allowed? state :scorecard))
                          (timeline/reference text dispatch!))
                        (library/citation state info id text dispatch!)
                        (reviews/references by-run text dispatch!)
                        (models/stream state dispatch! id)
                        (when evidence (guide-activity state dispatch! evidence))
                        (el/div {:class "message-actions"}
                          (when (and own-post? (not wiki-review) (= :enabled (:state wiki)))
                            (activity-panel/propose-note state dispatch! wiki id true))
                          (el/button {:class "thread-action" :title "Copy link" :aria-label "Copy link"
                                      :on-click #(js/prompt "Copy Markdown link"
                                                           (str "[Message](simmis:message/" (layout/room pane) "/" id ")"))}
                            (icons/icon :link))
                          (el/button {:class "thread-action" :title "Reply" :aria-label "Reply"
                                      :on-click (fn [e]
                                                  (focus-composer! e)
                                                  (dispatch! [:reply pane id]))}
                            (icons/icon :reply))
                          (when (and thread (not root))
                            (el/button {:class "thread-action" :title "View thread" :aria-label (if reply "View thread" "Open thread")
                                        :on-click #(reviews/open-thread! dispatch! pane thread)}
                              (icons/icon :thread))))))))
                  chat))
          (el/div {:class "conversation-empty"}
            (el/strong {} (if units "Start a conversation" "Start a private discussion"))
            (el/p {} (if target (str "Default memory · " (:title target))
                         "Choose a default Memory in Room settings."))))
        (when root
          (el/div {:class "thread-root" :tabindex -1}
            (el/strong {} (str (:author root) (when (:assignment root) (str " " (:handle root)))))
            (el/p {} (if (and (:thread-review workspace) (= :automation (:author-kind root)))
                       (first (get-in workspace [:thread-review :paths]))
                       (:text root)))
            (when-let [review (:thread-review workspace)]
              (el/button {:class "thread-action" :on-click #(dispatch! [:layout :open (reviews/destination review)])}
                "Open proposal"))
            (library/citation state info (:id root) (:text root) dispatch!))))]))

(defn- room [{:keys [workspace pane composer] :as state} dispatch!]
  (el/component
    (el/div {:class "conversation"}
      (room-content state dispatch!)
      (if (or (nil? workspace) (and (layout/thread pane) (not (:root workspace))))
        (el/p {:role "status"} (if (:error workspace) "Thread unavailable" "Loading messages…"))
        (let [drafts (iv/get-new (sp/track composer))]
          (compose (assoc state :drafts drafts) dispatch! :post))))))

(defn- example-inbox [{:keys [workspace cases waiting pending] :as state} dispatch!]
  (let [{:keys [mail experiments]} workspace
        source (some #(when (= (:case mail) (:case %)) %) cases)
        {:keys [contact summary]} (:fields mail)]
    (el/div {:class "team-stack"}
      (el/h2 {} "Inbox")
      (el/h3 {} "Consultation request · fictional email")
      (el/p {} (str contact " · " (:source mail) " · version " (:revision mail)))
      (el/p {:class "team-note"} summary)
      (if source
        (button dispatch! "Open enquiry" [:inspect source] pending)
        (when (allowed? state :import)
          (button dispatch! "Assess email" [:act {:op :import}] waiting)))
      (el/h3 {} "Open work")
      (nav dispatch! (str "Checklist proposals · " (count (:pending workspace))) (layout/pane :memory "team"))
      (nav dispatch! (str "Campaign proposals · " (count (remove :review experiments))) :research)
      (mapv (fn [row]
              (button dispatch! (str (get-in row [:fields :name] "Enquiry") " · "
                                     (if (= :review (:status row)) "Review" "Needs details"))
                      [:inspect row] pending))
            (filter #(#{:review :clarify} (:status %)) cases)))))

(defn- campaigns [{:keys [study waiting drafts] :as state} dispatch!]
  (let [parent (:parent drafts)]
    (el/div {:class "team-stack"}
      (scorecard/view state dispatch!)
      (el/h2 {} "Kettle & Pine")
      (el/p {} (str "Recorded warehouse simulation · " (:draws study)
                    " demand draws. Profit covers four campaign weeks and five carryover weeks. Saving a plan commits no spend."))
      (nav dispatch! "Review experiments" :research)
      (when parent (button dispatch! (str "Branching from " parent " · cancel") [:draft :parent nil] waiting))
      (mapv
        (fn [{:keys [name plans reference-budget start-backlog reduced-weeks best-budget]}]
          (el/div {:key name :class "team-stack"}
            (el/h3 {} (str "Warehouse " name " · " start-backlog " orders waiting · " reduced-weeks " reduced weeks"))
            (el/p {} (str "Baseline " (money reference-budget) " / week · highest mean profit at " (money best-budget)))
            (el/div {:class "team-plan"}
              (el/strong {} "Weekly") (el/strong {} "Mean profit") (el/strong {} "Change") (el/strong {} "P05 – P95 profit"))
            (mapv (fn [{:keys [budget profit versus-reference]}]
                    (el/div {:key (str budget) :class "team-plan"}
                      (button dispatch! (str "Save " (money budget))
                              [:act (cond-> {:op :experiment :scenario name :budget budget :study-id (:sha256 study)}
                                      parent (assoc :parent parent))] waiting)
                      (el/span {} (money (:mean profit)))
                      (el/span {} (money (:mean versus-reference)))
                      (el/span {} (str (money (:p05 profit)) " – " (money (:p95 profit))))))
                  plans)))
        (:states study)))))

(defn- example-research [{:keys [workspace waiting] :as state} dispatch!]
  (el/div {:class "team-stack"}
    (el/h2 {} "Research")
    (el/p {} "Saved comparisons retain their original evidence. Review records a recommendation only.")
    (nav dispatch! "Compare campaigns" :campaigns)
    (mapv (fn [{:keys [command actor parent scenario budget evidence review study-id position] :as row}]
            (el/div {:key command :class "team-item"}
              (el/h3 {} (str "#" position " · " scenario " · " (money budget) " / week"))
              (el/p {} (str ((:people workspace) actor) " · " command))
              (when parent (el/p {} (str "Branched from " parent)))
              (el/p {} (str "Mean profit change " (money (get-in evidence [:versus-reference :mean]))
                            " vs " (money (:baseline evidence)) " / week · " (:draws evidence) " draws"))
              (el/details {} (el/summary {} "Recorded evidence")
                (el/p {} (str "SHA-256 " study-id))
                (el/p {} (pr-str (:evidence row))))
              (if review
                (el/strong {} (str (name (:decision review)) " by " ((:people workspace) (:actor review))))
                (is.simm.desktop.team/review state dispatch! command false))
              (el/div {} (button dispatch! "Branch comparison" [:branch command] waiting))))
          (:experiments workspace))))

(defn- briefing [{:keys [briefing names workspace-reviews pane offset]} dispatch!]
  (let [feed? (= pane :feed)
        rows (if feed? (:rows briefing) (filter :direct? (:rows briefing)))
        reviews (if feed? (filter :decision workspace-reviews) (remove :decision workspace-reviews))
        change-page #(dispatch! [:editor :feed {:offset %}])]
    (el/div {:class "activity-view"}
      (el/h2 {} (if feed? "Feed" "Inbox"))
      (if feed?
        (when (seq reviews)
          (el/details {}
            (el/summary {} "Recent decisions")
            (mapv #(reviews/card dispatch! names %) (take 8 reviews))))
        (el/div {:class "activity-links"}
          (nav dispatch! "Review proposals" :proposals)
          (when (seq reviews) (el/span {} (str (count reviews) " pending")))))
      (el/h3 {} (if feed? "Across rooms" "Mentions and replies"))
      (el/p {:class "team-note"} "From the five latest posts in each room.")
      (cond
        (:error briefing) (el/p {} "Recent posts unavailable.")
        (nil? briefing) (el/p {} "Loading…")
        (empty? rows) (el/p {} (if feed? "No recent posts." "No direct messages in this selection."))
        :else
        (mapv (fn [{:keys [room id summary time author]}]
                (let [tab (layout/pane :room room)]
                  (el/div {:key (str room id) :class "briefing-row"}
                    (el/element :small {} (str (get names tab room) " · " author " · " (.toLocaleString (js/Date. time))))
                    (ui/jump dispatch! (layout/address tab {:anchor id}) (or (not-empty summary) "Open post")))))
              rows))
      (el/div {:class "activity-links"}
        (when (pos? offset)
          (el/button {:class "thread-action" :on-click #(change-page (max 0 (- offset 12)))} "Previous rooms"))
        (when (:next briefing)
          (el/button {:class "thread-action" :on-click #(change-page (:next briefing))} "More rooms"))))))

(defn- checklist [{:keys [workspace waiting pane] :as state} dispatch!]
  (let [fields (str/join " " (get-in workspace [:checklist :fields]))
        version (:guide-version workspace)]
    (el/details {:class "room-source"}
      (el/summary {} "Guide checklist")
      (el/p {} (if (seq fields) (str "Try @guide check " fields) "No checklist installed."))
      (when (allowed? state :install-checklist)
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

(defn- model-select [{:keys [routes route]} label value choices waiting change! & [wiki-agent]]
  (el/element :label {:class "assignment-setting"}
    (el/span {} (if (= label "Room model") label "Model"))
    (el/element :select
      {:key (str label "-" value) :aria-label label :disabled (boolean waiting)
       :on-change (fn [e]
                    (let [choice (.. e -target -value)
                          target (if (= choice "inherit") route choice)]
                      (set! (.. e -target -value) value)
                      (when (or (nil? target) (= "off" target) (and (= "rehearsal" target) (not wiki-agent))
                                (js/confirm (str "Use " (models/route-label target)
                                                 " for future direct requests? This starts a fresh conversation. "
                                                 "Agents can query the entire room, including prior posts and internal Run traces. Results and authorized Memory content can be sent "
                                                 "to the provider and charged to the room."
                                                 (when wiki-agent
                                                   (str "\n\nAlso enable hourly wiki proposals by " (:handle wiki-agent)
                                                        " using new posts from everyone, including Post only and agent replies, and project Memory. Changes require review.")))))
                        (change! choice))))}
      (options (cond-> (into choices (mapv #(vector % (models/route-label %)) routes))
                 (not (some #{value} (concat (mapv first choices) routes))) (conj [value "Model unavailable"]))
               value))))

(defn- budget [workspace]
  (let [model (:models workspace)]
    (when-let [left (:microdollars model)]
        (el/details {:class "room-allowance"}
          (el/summary {} (str "Room budget · " (models/usd left) " left"))
          (el/p {} (str (models/usd (:funded model)) " funded by the supervisor."))
          (el/p {} "All agents share this budget. Each request reserves its largest possible cost before it is sent and returns what it did not use. Subscription models are charged at their list price. Local rehearsal is free.")
          (el/p {} "Direct replies include up to eight prior exchanges. Agents can query all room records, including earlier messages and internal Run traces.")))))

(defn- assignment-controls [{:keys [workspace pane waiting]} dispatch!]
  (let [base {:room (layout/room pane) :basis (:agent-version workspace)}
        model (:models workspace)
        manage? (:manage-agents? workspace)
        policies [["contextual" "Contextual"] ["mention" "Local · mention"]
                  ["always" "Local · every post"] ["manual" "Local · /ask"]]]
    (el/div {:class "memory-links"}
      (mapv (fn [{:keys [handle id name active policy persona override instructions template proposals questions] :as assignment}]
              (el/details {:key id :class "assignment"}
                (el/summary {:class "assignment-name"}
                  (el/strong {} name) (el/span {} (str handle " · " (if active persona "Paused"))))
                (when (and manage? active (= policy "contextual") (:models workspace))
                  (model-select model (str "Direct reply model for " handle) (or override "inherit")
                                [["inherit" (str "Room default · " (models/route-label (or (:route model) "Off")))]
                                 ["off" "Off"]] waiting
                                #(dispatch! [:act (assoc base :op :set-agent :agent id :policy policy :route %)])))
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
                            (let [enabled? (boolean (get assignment setting))]
                              (el/element :label {:key setting :class "assignment-setting"}
                                (el/span {} label)
                                (el/input {:type "checkbox" :checked enabled? :disabled (boolean waiting)
                                           :on-change (fn [e]
                                                        (set! (.. e -target -checked) enabled?)
                                                        (when (or enabled? (js/confirm confirmation))
                                                          (dispatch! [:act (assoc base :op :set-agent :agent id
                                                                                   :policy policy setting (not enabled?))])))}))))
                          (cond-> [[:listen "Include recent posts in prompts"
                                    (str "Include excerpts from up to six shared posts when asking " handle "? This starts a fresh conversation. Agents can query all room posts either way.")]
                                   [:compact "Compact long runs"
                                    "Allow additional calls to the same model to summarize long runs using the room budget? This starts a fresh conversation."]]
                            (not (:personal? model))
                            (conj [:questions "Answer unaddressed questions"
                                   (str "Route questions ending in ? to " handle " when no one else is addressed? The assigned model may receive them.")])))))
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
                                                                    :proposals (.has data "proposals")
                                                                    :instructions (.get data "instructions"))])))}
                      (el/element :textarea {:name "instructions" :maxlength 1500 :rows 3
                                    :aria-label (str "Room instructions for " handle)
                                    :placeholder "Additional instructions in this room"
                                    :ref (fn [^js node] (when node (set! (.-defaultValue node) (or instructions ""))))})
                      (el/element :label {}
                        (el/input {:type "checkbox" :name "proposals"
                                   :ref (fn [^js node] (when node (set! (.-defaultChecked node) (boolean proposals))))})
                        "Allow SCI proposals for review")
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

(defn- guide-controls [{:keys [pane workspace waiting] :as state} dispatch!]
  (let [id (layout/room pane)]
    (when (allowed? state :set-guide)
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

(defn- room-settings [{:keys [workspace pane directory memberships waiting] :as state} dispatch!]
  (let [id (layout/room pane)]
    (el/div {:class "room-preferences room-settings"}
      (ui/heading (str (:title (navigation/room-info directory id)) " · Settings")
                  (icons/tool :back "Back to conversation" #(dispatch! [:layout :open (layout/pane :room id)])))
      (when (= "team" id) (settings/access-list memberships true waiting dispatch!))
      (navigation/links state dispatch!)
      (when (:manage-agents? workspace)
        (el/div {:class "memory-links"}
          (el/h3 {} "Agents")
          (guide-controls state dispatch!)
          (checklist state dispatch!)
          (assignment-controls state dispatch!)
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

(defn- context [{:keys [workspace pane context? directory] :as state} dispatch!]
  (let [{:keys [basis pending]} workspace
        memory? (= :memory (layout/kind pane))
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
              (when (and (allowed? state :repl) (not= id "owned") (not (layout/document pane)))
                (notebook/controls state dispatch!))
              (library/references state dispatch!)
              (when basis (el/span {} (str "Revision " basis (when pending (str " · " (count pending) " proposals")))))
              (when-not (= id "owned") (nav dispatch! "Open conversation" (layout/pane :room id)))
              (el/strong {} "Linked rooms")
              (mapv (fn [path]
                      (nav dispatch! (:room-title path) (layout/pane :room (:room path))))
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
              (budget workspace)
              (when (:automations workspace)
                (activity-panel/view state dispatch! guide-controls))
              (when (and (:models workspace) (allowed? state :repl)) (notebook/controls state dispatch!))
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

(defn view [{:keys [pane context?] :as state} dispatch! perspective]
  (el/component
    (let [{:keys [settings review]} (layout/resource pane)
          context-pane? (and (layout/room pane) (not settings) (not review))]
      (el/div {:class (str "pane-frame" (when (:bottom? state) " dock-bottom")
                           (when (and context? context-pane?) " context-open"))
               :on-keydown (fn [event]
                             (when (and context? (= "Escape" (.-key event)))
                               (when-let [opener (.querySelector (.-currentTarget event) ".context-toggle")]
                                 (dispatch! [:layout :context pane])
                                 (.focus opener))))}
        (el/div {:class "team-view tasks-view"}
          (command-status/view state dispatch!)
          (cond
            review (reviews/workspace-review state (navigation/room-info (:directory state) (layout/room pane)) dispatch!)
            (and (= :room perspective) (not settings)) (sp/await (room state dispatch!))
            :else ((case perspective :room room-settings :memory memory
                   :feed briefing :inbox (if layout/examples? example-inbox briefing) :campaigns campaigns :research example-research)
             state dispatch!)))
        (when (and (:workspace state) context-pane?) (sp/await (el/component (context state dispatch!))))))))
