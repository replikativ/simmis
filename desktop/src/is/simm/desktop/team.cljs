(ns is.simm.desktop.team
  "Shared room projections. All writes use the host's operation catalog."
  (:require [is.simm.desktop.layout :as layout]
            [is.simm.desktop.session :as session]
            [is.simm.desktop.library :as library]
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

(defn- compose [{:keys [workspace drafts waiting pane]} dispatch! op]
  (let [memory? (= op :propose)
        {:keys [basis page agents chat root]} workspace
        draft (or (get drafts pane) (when memory? {:basis basis :text page}))
        text (or (:text draft) "")
        replying (session/reply-to pane draft)
        parent (when (:reply draft) (some #(when (= replying (:id %)) %) (conj chat root)))
        stale? (and memory? (not= basis (:basis draft)))
        paused? (and (not memory?) (false? (:guide-enabled workspace))
                     (re-find #"^\s*@guide(?:[\s,:]|$)" (str/lower-case text)))
        disabled? (or waiting paused? (str/blank? text) (and memory? (= page text)))
        send [:act (cond-> (assoc (select-keys draft [:text :basis]) :op op :room (layout/room pane))
                     replying (assoc :reply replying)) pane]
        edit! #(dispatch! [:draft pane (assoc (dissoc draft :dismissed?) :text %)])
        ;; Only an initial address has routing semantics. Never suggest a
        ;; recipient for an email address or a mention in ordinary prose.
        suggestion (when (and (not memory?) (not (:dismissed? draft))
                              (re-matches #"\s*@[A-Za-z]*" text))
                     (some (fn [{:keys [handle active]}]
                             (when (and active (str/starts-with? handle (str/lower-case (str/trim text))))
                               handle)) agents))
        complete! #(edit! (str suggestion " "))]
    (el/div {:class (if memory? "team-stack" "team-stack message-composer")}
      (when (:reply draft)
        (el/button {:class "thread-action" :on-click #(dispatch! [:draft pane (dissoc draft :reply)])}
          (str "Reply to " (or (:author parent) "earlier message") " · cancel")))
      (when suggestion
        (el/button {:class "thread-action"
                    :on-click (fn [e] (focus-composer! e) (complete!))}
          (str suggestion " · complete with Enter")))
      (el/element :textarea
        {:aria-label (if memory? "Checklist revision" "Team message")
         :placeholder (cond memory? "Write a revision…" replying "Reply in this thread…" :else "Message the room or try @guide help…")
         :value text :rows (if memory? 4 2) :maxlength 4000
         ;; The command retains its submitted draft. A newer reply selection
         ;; or body must stay editable while the acknowledgement is in flight.
         :disabled (boolean (and waiting memory?))
         :on-input #(edit! (.. % -target -value))
         :on-keydown (fn [e]
                       (when-not (or memory? (.-isComposing e) (= 229 (.-keyCode e)))
                         (cond
                           (and suggestion (= "Escape" (.-key e)))
                           (do (.stopPropagation e)
                               (dispatch! [:draft pane (assoc draft :dismissed? true)]))
                           (and (= "Enter" (.-key e)) (not (.-shiftKey e)))
                           (do (.preventDefault e)
                               (when-not (.-repeat e)
                                 (cond
                                   suggestion (complete!)
                                   (not disabled?) (dispatch! send)))))))})
      (if stale?
        (button dispatch! "Checklist changed · reload latest" [:draft pane nil] waiting)
        (el/div {:class "file-toolbar" :style {:justify-content "space-between"}}
          (when (and (not memory?) (:guide-enabled workspace) (empty? text))
            (el/button {:class "thread-action" :title "Address the local Guide"
                        :on-click (fn [e] (focus-composer! e) (edit! "@guide "))}
              "@guide"))
          (when-not memory?
            (el/element :small {:style {:color "var(--mono-text-secondary)"}}
              (if paused? "Guide is paused. Remove @guide to post to the room." "Enter to send · Shift+Enter for a new line")))
          (button dispatch! (if memory? "Propose revision" "Post message") send disabled?))))))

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
      (el/h2 {} (navigation/label (:names state) (:pane state)))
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
                       {:keys [source-id current? model-calls tool-calls]}]
  (el/details {:class "room-source"}
    (el/summary {} "Guide activity")
    (el/p {} (str "Local SCI · " model-calls " model calls · " tool-calls " tool calls"))
    (el/p {} "Input was the addressed message only.")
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
          (when target (nav dispatch! (if (:files-only? target) "Open Memory" "Open checklist") (layout/attachment id target)))
          (when (and units (allowed? state :access))
            (button dispatch! (if enabled "Withdraw colleague access" "Restore colleague access")
                    [:act {:op :access :enabled (not enabled) :basis generation}] waiting))))
      (el/div {:class "conversation-scroll" :aria-label "Room messages" :role "log"}
        (el/div {:class "file-toolbar"}
          (el/span {} (if (:guide-enabled workspace) "Guide · local · no model cost" "Guide paused"))
          (when (:older workspace)
            (el/button {:class "thread-action" :on-click #(show! {:before (:older workspace)})} "Earlier messages"))
          (when (:newer workspace)
            (el/button {:class "thread-action" :on-click #(show! {:anchor (:newer workspace)})} "Newer messages"))
          (when (seq window)
            (el/button {:class "thread-action" :on-click #(if (layout/thread pane)
                                                            (dispatch! [:layout :open (layout/base pane)])
                                                            (show! {}))} "Latest in room")))
        (if (or root (seq chat))
          (el/div {:class "conversation-log"}
            (mapv (fn [{:keys [author text id thread reply time parent] evidence :guide-activity}]
                    (el/div {:key id :class (str "message-row" (when (= id (:anchor workspace)) " anchored"))}
                      (el/span {:class "message-avatar" :aria-hidden "true"}
                        (some-> author first str/upper-case))
                      (el/div {}
                        (el/strong {} author)
                        (timestamp time)
                        (when reply
                          (let [parent (or parent (visible reply))]
                            (el/button {:class "parent-preview" :title "Go to parent message"
                                        :on-click (fn [e]
                                                    (if (= (:id root) reply)
                                                      (some-> (.-currentTarget e) (.closest ".conversation")
                                                              (.querySelector ".thread-root") (.focus))
                                                      (show! {:anchor reply})))}
                              (if parent (str "↳ " (:author parent) " · " (-> (js/Array.from (:text parent)) (.slice 0 96) (.join "")))
                                  "↳ Show parent"))))
                        (el/p {:style {:white-space "pre-wrap"}} text)
                        (library/citation info text dispatch!)
                        (when evidence (guide-activity state dispatch! evidence))
                        (el/button {:class "thread-action"
                                    :on-click (fn [e]
                                                (focus-composer! e)
                                                (dispatch! [:draft pane (assoc (get drafts pane) :reply id)]))}
                          "Reply")
                        (when (and thread (not root))
                          (el/button {:class "thread-action" :on-click #(dispatch! [:layout :visit (layout/address pane {:thread thread})])}
                            (if reply "View thread" "Open thread"))))))
                  chat))
          (el/div {:class "conversation-empty"}
            (el/strong {} (if units "Start a conversation" "Start a private discussion"))
            (el/p {} (if target (str "Default memory · " (:title target))
                         "Choose a default memory in Room context."))))
        (when root
          (el/div {:class "thread-root" :tabindex -1}
            (el/strong {} (str "Thread · " (:author root)))
            (el/p {} (:text root))
            (library/citation info (:text root) dispatch!)
            (when (or (:before window) (:anchor window)) (el/button {:on-click #(show! {})} "Latest replies")))))
      (if (and (layout/thread pane) (not root))
        (el/p {:role "status"} (if (:error workspace) "Thread unavailable" "Loading thread…"))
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
              (library/references state dispatch!)
              (when basis (el/span {} (str "Revision " basis (when pending (str " · " (count pending) " proposals")))))
              (when-not (= id "owned") (nav dispatch! "Open conversation" (layout/pane :room id)))
              (el/strong {} "Linked rooms")
              (mapv (fn [path]
                      (nav dispatch! (:room-title path) (layout/pane :room (:room path))))
                    (filter #(= source (:id %)) (navigation/paths directory))))
            (el/div {:class "memory-links"}
              (el/strong {} "Participants")
              (mapv (fn [{:keys [name role active]}]
                      (el/div {:class "participant-row"}
                        (el/span {} name)
                        (el/span {} (if active (if (= role :owner) "Owner" "Contributor") "Access withdrawn"))))
                    (:members workspace))
              (mapv (fn [{:keys [name handle active policy]}]
                      (el/div {:key handle :class "memory-links"}
                        (el/strong {} name)
                        (el/span {} (if active "Enabled" "Paused"))
                        (when (= policy :addressed)
                          (el/span {} (str "Address " handle " intake or " handle " research. Only the addressed message is read.")))))
                    (:agents workspace))
              (checklist state dispatch!)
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
    (when (layout/room pane) (context state dispatch!))))
