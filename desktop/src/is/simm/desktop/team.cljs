(ns is.simm.desktop.team
  "Shared room projections. All writes use the host's operation catalog."
  (:require [is.simm.desktop.layout :as layout]
            [is.simm.desktop.session :as session]
            [is.simm.desktop.library :as library]
            [is.simm.desktop.block-panel :as block-panel]
            [is.simm.desktop.timeline :as timeline]
            [is.simm.desktop.notebook :as notebook]
            [is.simm.desktop.model-panel :as models]
            [is.simm.desktop.markdown :as markdown]
            [is.simm.desktop.scorecard :as scorecard]
            [is.simm.desktop.separator :as separator]
            [is.simm.desktop.navigation :as navigation]
            [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(defn allowed? [state op]
  (some #{(str "simmis_" (name op))} (:actions state)))

(defn- button [dispatch! title event disabled]
  (el/button {:class "btn btn-primary" :disabled (boolean disabled)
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
        select! #(dispatch! [:editor pane (assoc editor :picker %)])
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
                                              (let [ref (library/reference directory
                                                          (layout/attachment room {:id (:memory base) :generation (:generation base)})
                                                          path (:revision files))]
                                                (focus-composer! e)
                                                (select! nil)
                                                (dispatch! [:cite pane ref]))))}
                      (str path (when folder? "/")))) (:files files)))
          (when (:next files)
            (el/button {:on-click #(select! (assoc selection :after-path (:next files)))} "More files")))))))

(defn- compose [{:keys [workspace drafts waiting pane] :as state} dispatch! op]
  (let [memory? (= op :propose)
        {:keys [basis page agents chat root]} workspace
        draft (or (get drafts pane) (when memory? {:basis basis :text page}))
        text (or (:text draft) "")
        replying (session/reply-to pane draft)
        parent (when (:reply draft) (some #(when (= replying (:id %)) %) (conj chat root)))
        stale? (and memory? (not= basis (:basis draft)))
        model? (and (not memory?) (:route draft))
        addressed (when-not memory? (session/direct-assistant workspace draft replying))
        routes (get-in workspace [:models :routes])
        direct? (and (:session addressed) (:route addressed) (some #{(:route addressed)} routes))
        paused? (and (not model?) (not memory?) (false? (:guide-enabled workspace))
                     (re-find #"^\s*@guide(?:[\s,:]|$)" (str/lower-case text)))
        run-busy? (or (get-in workspace [:models :blocked?])
                      (models/running? (first (get-in workspace [:models :runs])))
                      (not (pos? (get-in workspace [:models :remaining] 0))))
        disabled? (or (and direct? run-busy?) (and model? (or replying run-busy?
                                      (not (some #(and (:active %) (= (:id %) (:agent draft))) agents))
                                      (not (some #{(:route draft)} (get-in workspace [:models :routes])))))
                      waiting paused? (str/blank? text) (and memory? (= page text)))
        post [:act (cond-> (assoc (select-keys draft [:text :basis]) :op op :room (layout/room pane))
                     replying (assoc :reply replying)
                     model? (assoc :op :ask-model :agent (:agent draft) :route (:route draft))
                     model? (merge (select-keys draft [:continue-from :citation]))) pane]
        send (if direct?
               [:act {:op :ask-model :agent (:id addressed) :route (:route addressed) :direct (:session addressed)
                      :text text :room (layout/room pane)} pane]
               post)
        edit! #(dispatch! [:draft pane (assoc (cond-> (dissoc draft :dismissed?)
                                (and (:citation draft) (not (str/includes? % (:citation draft)))) (dissoc :citation)) :text %)])
        token (when-not (or model? memory? (:dismissed? draft))
                (second (re-find #"(?:^|\s)(@[A-Za-z0-9-]*)$" text)))
        suggestions (when token
                      (filterv #(and (:active %) (str/starts-with? (:handle %) (str/lower-case token)))
                               (concat agents (:members workspace))))
        complete-handle! (fn [handle]
                           (edit! (str (subs text 0 (- (count text) (count token))) handle " ")))
        shortcuts (when-not (or model? memory? (:dismissed? draft))
                    (filterv #(and (:value %) (<= (count (:value %)) 4000)) (timeline/suggestions workspace text)))
        complete! #(if (seq suggestions)
                     (complete-handle! (:handle (first suggestions)))
                     (edit! (:value (first shortcuts))))]
    (el/div {:class (if memory? "team-stack" "team-stack message-composer")}
      (when (and (not memory?) (:models workspace) (or model? (not replying)))
        (models/controls state dispatch! draft))
      (when (:reply draft)
        (el/button {:class "thread-action" :on-click #(dispatch! [:draft pane (dissoc draft :reply)])}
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
                            :else "Message the room or try @guide help…")
         :value text :rows (if memory? 4 2) :maxlength 4000
         ;; The command retains its submitted draft. A newer reply selection
         ;; or body must stay editable while the acknowledgement is in flight.
         :disabled (boolean (and waiting memory?))
         :on-input (fn [event]
                     (let [box (.-target event)]
                       (when-not memory?
                         (set! (.. box -style -height) "auto")
                         (set! (.. box -style -height) (str (.-scrollHeight box) "px")))
                       (edit! (.-value box))))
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
                                   (not disabled?) (models/submit! dispatch! send)))))))})
      (if stale?
        (button dispatch! "Checklist changed · reload latest" [:draft pane nil] waiting)
        (el/div {:class "file-toolbar" :style {:justify-content "space-between"}}
          (when-not memory? (picker state dispatch!))
          (when (and (not model?) (not memory?) (:guide-enabled workspace) (empty? text))
            (el/button {:class "thread-action" :title "Address the local Guide"
                        :on-click (fn [e] (focus-composer! e) (edit! "@guide "))}
              "@guide"))
          (when (and (not model?) (not memory?) (empty? text))
            (el/button {:class "thread-action" :aria-label "Composer commands"
                        :on-click (fn [e] (focus-composer! e) (edit! "/"))} "/"))
          (when-not memory?
            (el/element :small {:style {:color "var(--mono-text-secondary)"}}
              (cond
                paused? "Guide is paused. Remove @guide to post to the room."
                (and direct? run-busy?) "Room busy or out of dispatches"
                direct? (str (models/route-label (:route addressed)) " · "
                             (get-in workspace [:models :remaining]) " dispatches left")
                (and addressed (:route addressed)) "Assigned model unavailable · Room post only"
                (and addressed (not (:models workspace))) "No model is enabled in this room."
                (and addressed (some #(not= "rehearsal" %) routes)) "Choose a direct reply model in Room context"
                (or addressed (= "rehearsal" (:route draft))) "Rehearsal only · No live AI reply"
                :else "Enter to send · Shift+Enter for a new line")))
          (when direct?
            (button dispatch! "Post only" post waiting))
          (el/button {:class "btn btn-primary" :disabled (boolean disabled?)
                      :on-click #(models/submit! dispatch! send)}
            (cond memory? "Propose revision" direct? (str "Send to " (:name addressed))
                  model? "Run model" :else "Post message")))))))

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
      (when-not (layout/resource (:pane state)) (el/h2 {} (navigation/label (:names state) (:pane state))))
      (library/view state dispatch!)
      (when-not (or (:files-only? workspace) (layout/resource (:pane state)))
        (el/div {:class "team-stack"}
      (el/h3 {} (str (if (= "team" (or (:memory workspace) (layout/room (:pane state)))) "Consultation checklist" "Working notes")
                     " · revision " basis))
      (el/p {:class "team-note"} page)
      (if shared?
        (el/p {:class "read-only"} "Read only · shared from another room")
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
                       :add-agent "added an agent"
                       :set-agent "changed an agent assignment"
                       :set-guide (if enabled "enabled Guide" "paused Guide")
                       :resolve (name decision)
                       :access (if enabled "restored access" "withdrew access")
                       :experiment "saved a campaign"
                       :propose "proposed a revision"))))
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
                              (when-not context? (dispatch! [:layout :context pane]))
                              (dispatch! [:source pane {:op :program}]))}
        "Inspect program"))))

(defn- room [{:keys [workspace waiting pane window drafts] :as state} dispatch!]
  (let [{:keys [chat enabled generation units]} workspace
        id (layout/room (:pane state))
        info (navigation/room-info (:directory state) id)
        show! #(dispatch! [:window pane %])
        limit (or (:chat-limit workspace) 50)
        earlier! #(show! (if (< limit 200)
                           (cond-> (assoc window :limit (+ 50 limit))
                             (not (or (:before window) (:anchor window)))
                             (assoc :anchor (:id (last chat))))
                           {:before (:older workspace) :limit limit}))
        root (:root workspace)
        visible (into {} (map (juxt :id identity)) (cond-> chat root (conj root)))
        target (some #(when (:default? %) %) (:memories info))]
    (el/div {:class "conversation"}
      (el/div {:class "conversation-heading"}
        (el/div {}
          (el/h2 {} (:title info))
          (el/span {} (if units (str "Shared · " units " assessment units remaining")
                          "Private room")))
        (el/div {:class "conversation-tools"}
          (mapv (fn [{:keys [id name handle active]}]
                  (el/button {:key id :class "thread-action" :title (str handle " · Room context")
                              :on-click #(dispatch! [:layout :context pane])}
                    (str name (when-not active " · paused"))))
                (filterv :id (:agents workspace)))
          (when target (nav dispatch! (if (:files-only? target) "Open Memory" "Open checklist") (layout/attachment id target)))
          (when (and units (allowed? state :access))
            (button dispatch! (if enabled "Withdraw colleague access" "Restore colleague access")
                    [:act {:op :access :enabled (not enabled) :basis generation}] waiting))))
      (when (:execution (layout/resource pane))
        (if-let [receipt (:selected-execution workspace)]
          (el/div {:class "room-source"}
            (el/strong {} (str (or (:path receipt) "Scratch") " · " (name (:status receipt))))
            (when-let [mount (some #(when (and (= (:memory receipt) (:id %))
                                               (= (:generation receipt) (:generation %))) %) (:memories info))]
              (el/button {:on-click #(dispatch! [:follow (layout/attachment id mount)
                                                 {:path (:path receipt) :revision (:basis receipt)}])}
                "Open evaluated revision"))
            (el/pre {} (:code receipt))
            (notebook/output receipt))
          (when workspace (el/p {:role "alert"} "Execution unavailable."))))
      (el/div {:class "conversation-scroll" :aria-label "Room messages" :role "log"
               :ref timeline/follow! :data-loading (str (nil? workspace))
               :data-cursor (or (:before window) (:anchor window) "live")}
        (el/button {:class "jump-live"
                    :on-click (fn [e]
                                (set! (.-scrollTop (.closest (.-currentTarget e) ".conversation-scroll")) 0)
                                (show! {}))}
          "↓ Latest")
        (when (seq window)
          (el/div {:class "file-toolbar"}
            (when (:newer workspace)
              (el/button {:class "thread-action" :on-click #(show! {:anchor (:newer workspace) :limit limit})} "Newer messages"))
            (el/button {:class "thread-action" :on-click #(if (layout/thread pane)
                                                            (dispatch! [:layout :open (layout/base pane)])
                                                            (show! {}))} "Latest in room")))
        (if (or root (seq chat))
          (el/div {:class "conversation-log"}
            (when (:older workspace)
              (el/button {:class "thread-action earlier" :on-click earlier!} "Earlier messages"))
            (mapv (fn [{:keys [author assignment handle audience invitations model-run text id thread reply time parent work work-truncated?] evidence :guide-activity}]
                    (el/div {:key id :data-message id :class (str "message-row" (when evidence " assistant-message") (when (= id (:anchor workspace)) " anchored"))}
                      (el/span {:class "message-avatar" :aria-hidden "true"}
                        (some-> author first str/upper-case))
                      (el/div {}
                        (el/strong {} author)
                        (when assignment (el/element :small {:title assignment} (str " · Agent " handle)))
                        (timestamp time)
                        (when model-run
                          (el/element :small {:title (str "Run " (:run model-run))}
                            (str " · " (:model model-run) " · " (name (:status model-run)))))
                        (when (seq audience)
                          (el/element :small {:title (str/join ", " (map :actor audience))}
                            (str " → " (str/join ", " (map #(or (:handle %) (:author %)) audience)))))
                        (when reply
                          (let [parent (or parent (visible reply))]
                            (el/button {:class "parent-preview" :title "Go to parent message"
                                        :on-click (fn [e]
                                                    (if (= (:id root) reply)
                                                      (some-> (.-currentTarget e) (.closest ".conversation")
                                                              (.querySelector ".thread-root") (.focus))
                                                      (show! {:anchor reply})))}
                              (if parent (str "↳ " (:author parent) (when (:assignment parent) (str " " (:handle parent))) " · " (-> (js/Array.from (:text parent)) (.slice 0 96) (.join "")))
                                  "↳ Show parent"))))
                        (timeline/activity work)
                        (when work-truncated? (el/span {} "Showing the first 32 actions only"))
                        (markdown/view text)
                        (when (and (= "studio" (layout/room pane)) (allowed? state :scorecard))
                          (timeline/reference text dispatch!))
                        (library/citation info text dispatch!)
                        (models/invitation state dispatch! id invitations)
                        (models/stream state dispatch! id)
                        (when evidence (guide-activity state dispatch! evidence))
                        (el/div {:class "message-actions"}
                          (el/button {:class "thread-action"
                                      :on-click #(js/prompt "Copy Markdown link"
                                                           (str "[Message](simmis:message/" (layout/room pane) "/" id ")"))}
                            "Copy link")
                          (el/button {:class "thread-action"
                                      :on-click (fn [e]
                                                  (focus-composer! e)
                                                  (dispatch! [:draft pane (assoc (get drafts pane) :reply id)]))}
                            "Reply")
                          (when (and thread (not root))
                            (el/button {:class "thread-action" :on-click #(dispatch! [:layout :visit (layout/address pane {:thread thread})])}
                              (if reply "View thread" "Open thread")))))))
                  chat))
          (el/div {:class "conversation-empty"}
            (el/strong {} (if units "Start a conversation" "Start a private discussion"))
            (el/p {} (if target (str "Default memory · " (:title target))
                         "Choose a default memory in Room context."))))
        (when root
          (el/div {:class "thread-root" :tabindex -1}
            (el/strong {} (str "Thread · " (:author root) (when (:assignment root) (str " " (:handle root)))))
            (el/p {} (:text root))
            (library/citation info (:text root) dispatch!)
            (when (or (:before window) (:anchor window)) (el/button {:on-click #(show! {})} "Latest replies")))))
      (if (or (nil? workspace) (and (layout/thread pane) (not root)))
        (el/p {:role "status"} (if (:error workspace) "Thread unavailable" "Loading messages…"))
        (compose state dispatch! :post)))))

(defn- inbox [{:keys [workspace cases waiting pending] :as state} dispatch!]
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

(defn- money [n] (str (when (neg? n) "−") "€" (.toLocaleString (js/Math.round (js/Math.abs n)) "en-CA")))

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

(defn- research [{:keys [workspace waiting] :as state} dispatch!]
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

(defn- assignment-controls [{:keys [workspace pane waiting]} dispatch!]
  (let [base {:room (layout/room pane) :basis (:agent-version workspace)}
        manage? (:manage-agents? workspace)
        policies [["contextual" "Contextual"] ["mention" "Local · mention"]
                  ["always" "Local · every post"] ["manual" "Local · /ask"]]
        options (fn [choices current]
                  (mapv (fn [[v label]] (el/element :option {:key v :value v :selected (= current v)} label)) choices))]
    (el/div {:class "memory-links"}
      (when-let [remaining (get-in workspace [:models :remaining])]
        (el/details {:class "room-allowance"}
          (el/summary {} (str "Room budget · " remaining (if (= 1 remaining) " call" " calls") " left"
                              (when-let [usd (get-in workspace [:models :microdollars])]
                                (str " · $" (.toFixed (/ usd 1000000) 4)))))
          (el/p {} "All agents share this allowance. Each request can use one model call. Local rehearsal also uses a call.")
          (el/p {} "Direct replies include up to eight prior exchanges. Older messages stay in chat.")))
      (mapv (fn [{:keys [handle id name active policy persona route instructions template proposals preferred]}]
              (el/div {:key id :class "assignment"}
                (el/div {:class "assignment-name"} (el/strong {} name) (el/span {} (str handle " · " persona)))
                (when (and manage? active (= policy "contextual") (:models workspace))
                  (let [routes (get-in workspace [:models :routes])
                        value (or route "off")]
                    (el/element :label {:class "assignment-setting"}
                      (el/span {} "Direct replies")
                      (el/element :select
                        {:key (str "model-" id "-" value)
                         :aria-label (str "Direct reply model for " handle) :disabled (boolean waiting)
                         :on-change (fn [e]
                                      (let [choice (.. e -target -value)]
                                        (set! (.. e -target -value) value)
                                        (when (or (#{"off" "rehearsal"} choice)
                                                  (js/confirm (str "Send new direct requests to " handle " through "
                                                                   (models/route-label choice)
                                                                   " without asking each time? Starts fresh and shares up to eight previous direct exchanges per request.")))
                                          (dispatch! [:act (assoc base :op :set-agent :agent id
                                                                 :policy policy :route choice)]))))}
                        (options (into (cond-> [["off" "Suggest only"]]
                                         (and route (not (some #{route} routes)))
                                         (conj [route "Model unavailable"]))
                                       (mapv #(vector % (str (models/route-label %) (when (= % preferred) " · preferred"))) routes)) value)))))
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
        (el/details {:class "room-source"}
          (el/summary {} "Add an agent")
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
            (el/element :select {:name "policy" :aria-label "Response policy"} (options policies "mention"))
            (el/button {:type "submit" :disabled (boolean waiting)} "Add agent"))))
      (when-not (:models workspace)
        (el/element :small {} "Local scripts run without a model.")))))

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
          (el/strong {} (:title (navigation/room-info directory id)))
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
              (el/strong {} "Participants")
              (mapv (fn [{:keys [name role active handle]}]
                      (el/div {:class "participant-row"}
                        (el/span {} (str name " · " handle))
                        (el/span {} (if active (if (= role :owner) "Owner" "Contributor") "Access withdrawn"))))
                    (:members workspace))
              (mapv (fn [{:keys [name handle active policy]}]
                      (el/div {:key handle :class "memory-links"}
                        (el/strong {} name)
                        (el/span {} (if active "Enabled" "Paused"))
                        (when (= handle "@guide") (el/span {} "Runs locally · no model calls"))
                        (when (= policy :addressed)
                          (el/span {} (str "Address " handle " intake or " handle " research. Use / for commands.")))))
                    (remove :id (:agents workspace)))
              (assignment-controls state dispatch!)
              (models/one-off state dispatch!)
              (models/history state dispatch!)
              (when (and (:models workspace) (allowed? state :repl)) (notebook/controls state dispatch!))
              (checklist state dispatch!)
              (when (and (not (:models workspace)) (seq (:executions workspace)))
                (el/details {:class "room-source"}
                  (el/summary {} "Your recent evaluations")
                  (mapv (fn [{:keys [command path code status] :as receipt}]
                          (el/details {:key command}
                            (el/summary {} (str (or path "Scratch") " · " (name status)))
                            (el/button {:on-click #(js/prompt "Copy Markdown link"
                                                               (str "[Evaluation](simmis:execution/" (layout/room pane) "/" command ")"))}
                              "Copy link")
                            (el/pre {} code)
                            (notebook/output receipt)))
                        (:executions workspace))))
              (when (allowed? state :set-guide)
                (let [enabled (:guide-enabled workspace)]
                  (el/div {:class "file-toolbar"}
                    (button dispatch! (if enabled "Pause Guide" "Enable Guide")
                            [:act {:op :set-guide :room id :enabled (not enabled) :basis (:guide-version workspace)}]
                            (:waiting state))
                    (button dispatch! "Inspect Guide" [:source pane {:op :program}] false))))
              (when-let [{:keys [revision files commit]} (:source workspace)]
                (el/details {:class "room-source"}
                  (el/summary {} (str "Room source · " (count files) " files"))
                  (el/p {} (str "Imported starter · " commit " · inert"))
                  (mapv (fn [path]
                          (el/button {:key path :on-click #(dispatch! [:source pane {:path path :revision revision}])}
                                     path)) files)))
              (when-let [selected (:source-file state)]
                    (el/div {:class "room-source"} (el/strong {} (or (:name selected) (:path selected)))
                      (el/pre {} (or (:text selected) (:source selected) (when (:error selected) "Source unavailable") "Loading…"))))
              (navigation/links state dispatch!)
              (activity workspace))))))))

(defn view [{:keys [issue waiting working? recovered pane context?] :as state} dispatch! perspective]
  (el/div {:class (str "pane-frame" (when (:bottom? state) " dock-bottom") (when (and context? (layout/room pane)) " context-open"))
           :on-keydown (fn [event]
                         (when (and context? (= "Escape" (.-key event)))
                           (when-let [opener (.querySelector (.-currentTarget event) ".context-toggle")]
                             (dispatch! [:layout :context pane])
                             (.focus opener))))}
    (el/div {:class "team-view tasks-view"}
      (when (and waiting (not working?))
        (button dispatch! (if (#{:recover :receipt :file-receipt :benchmark-receipt} (:op waiting)) "Check interrupted command"
                              (str "Retry " (name (:op waiting)))) [:act :retry] false))
      (when recovered
        (el/p {:role "status"} (if (= :recorded recovered)
                                 "The interrupted command was recorded."
                                 "No receipt found. Review the latest state before submitting.")))
      (when issue
        (el/p {:role "alert"} (if waiting "Outcome unknown. Retry to check the original receipt."
                                (str "Action refused · " (name issue)))))
      ((case perspective :room room :memory memory :inbox inbox :campaigns campaigns :research research)
       state dispatch!))
    (when (and (:workspace state) (layout/room pane)) (context state dispatch!))))
