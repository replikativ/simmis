(ns is.simm.desktop.chat.team
  (:require [clojure.string :as str]
            [is.simm.desktop.chat.activity :as activity-panel]
            [is.simm.desktop.chat.composer :as composer]
            [is.simm.desktop.chat.external :as external]
            [is.simm.desktop.chat.link-card :as link-card]
            [is.simm.desktop.chat.model-panel :as models]
            [is.simm.desktop.chat.requests :as requests]
            [is.simm.desktop.chat.share :as share]
            [is.simm.desktop.chat.steps :as steps]
            [is.simm.desktop.chat.tried :as tried]
            [is.simm.desktop.chat.timeline :as timeline]
            [is.simm.desktop.issues.board :as issues]
            [is.simm.desktop.memory.library :as library]
            [is.simm.desktop.memory.media :as media]
            [is.simm.desktop.memory.notebook :as notebook]
            [is.simm.desktop.review.reviews :as reviews]
            [is.simm.desktop.sync.session :as session]
            [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.ui.icons :as icons]
            [is.simm.desktop.ui.markdown :as markdown]
            [is.simm.desktop.ui.syntax :as syntax]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.workspace.mail :as mail]
            [is.simm.desktop.workspace.navigation :as navigation]
            [is.simm.desktop.workspace.preview :as preview]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [is.simm.desktop.ui.routes :as routes]
            [org.replikativ.spindel.dom.elements :as el]
            [org.replikativ.spindel.incremental.interval :as iv]))

(defn- message-editor [text save! close!]
  (let [save! (fn [^js e] (let [now (str/trim (.-value (.querySelector (.closest (.-target e) ".message-editor") "textarea")))]
                            (cond (str/blank? now) nil (= now (str/trim text)) (close!) :else (save! now)))
                nil)]
    (el/div {:class "message-editor"}
      (el/textarea {:aria-label "Edit message" :rows (min 12 (max 2 (count (str/split-lines text)))) :maxlength 4000
                    :ref (fn [^js box] (when box (set! (.-value box) text) (.focus box)) nil)
                    :on-keydown (fn [^js e]
                                  (when-not (.-isComposing e)
                                    (cond (= "Escape" (.-key e)) (do (.stopPropagation e) (close!))
                                          (and (= "Enter" (.-key e)) (not (.-shiftKey e))) (do (.preventDefault e) (save! e))))
                                  nil)})
      (el/div {:class "file-toolbar"}
        (el/button {:class "btn desk-action" :on-click save!} "Save")
        (el/button {:class "thread-action" :on-click #(close!)} "Cancel")))))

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
    (when (and current? (ui/allowed? state :program))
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

(defn- room-tools [{:keys [workspace pane context?] :as state} info proposals target dispatch!]
  (let [members (filter :active (:members workspace))
        agents (filter :active (:agents workspace))
        roster (concat (map :name members) (map :handle agents))]
    (el/div {:class "conversation-tools"}
      (when (seq proposals) (reviews/menu proposals dispatch!))
      (when (:meeting? info)
        (preview/control :video "Join room call" "Open Jitsi. You can minimize the call while working in other tabs."
                         #(dispatch! [:meeting (:id info)])))
      (when (and (share/supported?) (ui/allowed? state :post))
        (preview/control :screen "Share screen" "Show this room what is on your screen. Its assistants can look at pictures of it."
                         #(dispatch! [:ask-share info])))
      (preview/control :calendar "Open room calendar" "Find messages and activity on a particular day in this room."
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
      (when (or (:manage-agents? workspace) (not (:personal? info)))
        (preview/control :settings "Room settings" "See who is here, attached Memories and how agents participate."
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

(defn- heard-line [[at text]]
  (el/p {:key (str at text)} (el/element :small {} (.toLocaleTimeString (js/Date. at))) (str " " text)))

(defn- heard-view
  "What is said in a call, as it comes in. The newest is always in sight."
  [{:keys [lines more?]} end]
  (el/div {:class "call-speech"}
    (el/div {:role "log" :aria-label "Said in this call"} (mapv heard-line (take-last 3 lines)))
    (when (< 3 (count lines))
      (el/details {}
        (el/summary {} (if more? (str "The last " (count lines) " sentences") "All that was said so far"))
        (el/div {:class "call-speech-all"} (mapv heard-line lines))))
    (el/element :small {} (if end "Written down live, with mistakes. The transcript takes its place when it arrives."
                              "Written down live, with mistakes. Everyone in this room sees it."))))

(defn- call-card [pane dispatch! open-file! id {:keys [participants start end captioned? transcript heard off recordings video? video-off video-busy?]}]
  (el/div {:class "meeting-card"}
    (el/strong {} (if end (str "Call ended · " (max 1 (js/Math.ceil (/ (- end start) 60000))) " min")
                      "Call in progress"))
    (el/span {} (str " · " (str/join ", " (sort participants))))
    (when-not end
      (el/button {:class "thread-action" :on-click #(dispatch! [:meeting (layout/room pane)])} "Join call"))
    (if transcript
      (el/button {:class "thread-action" :on-click #(reviews/open-thread! dispatch! pane id)} "View transcript")
      (el/element :small {} (cond
                              (and off (not captioned?)) (str " · Not written down, " off " turned it off")
                              (and end captioned?) " · No transcript received yet"
                              end " · No transcript"
                              off (str " · " off " turned off the transcript")
                              captioned? " · Written down"
                              :else "")))
    (if (seq recordings)
      (el/span {}
        (mapv (fn [n {:keys [path]}]
                (el/button {:key path :class "thread-action" :on-click #(open-file! path)}
                  (if (next recordings) (str "Watch part " (inc n)) "Watch recording")))
              (range) recordings))
      (when-let [note (cond (and video? end) "The recording comes into the Memory of this room when it is ready"
                            (and video? video-off) (str "Recorded until " video-off " stopped it")
                            video? "Recorded"
                            video-off (str "Not recorded, " video-off " turned it off")
                            video-busy? "Not recorded, the recorder was busy or not running")]
        (el/element :small {} (str " · " note))))
    (when heard (heard-view heard end))))

(defn- meeting-card [dispatch! text review wiki-run]
  (let [[title body] (str/split text #"\n" 2)
        [_ start end part] (re-matches #"Meeting · (\S+) – (\S+)(.*)" title)
        [participants speech] (if (and start (str/starts-with? body "Participants · "))
                                (str/split body #"\n" 2) [nil body])]
    (el/div {:class "meeting-card"}
      (el/details {}
        (el/summary {:title title}
          (if start
            (str "Meeting · " (.toLocaleString (js/Date. start)) " · "
                 (js/Math.ceil (/ (- (js/Date.parse end) (js/Date.parse start)) 60000)) " min" part)
            title))
        (when participants (el/element :small {} participants))
        (el/p {:style {:white-space "pre-wrap" :overflow-wrap "anywhere"}} speech))
      (cond review (reviews/card dispatch! review)
            wiki-run (el/element :small {} "Wiki workflow · See Activity")))))

(defn- conversation-list [{:keys [pane workspace window room-mail]} show! dispatch!]
  (let [{:keys [conversations older stale? new-activity?]} workspace]
    (el/div {:class "conversation-list" :key (or (:before window) "latest")
             :role "region" :aria-label "Room conversations"}
      (mail/shared-list room-mail show!)
      (when (:before window)
        (el/button {:class "thread-action" :on-click #(show! {:conversations true})}
          (if new-activity? "New activity · Show latest" "Latest conversations")))
      (cond
        (nil? workspace) (el/p {:role "status"} "Loading conversations…")
        stale? (el/p {:role "status"} "Messages changed. Return to the latest conversations.")
        (:error workspace) (el/p {:role "alert"} "Conversations unavailable.")
        (empty? conversations) (el/p {:class "conversation-empty"} "Start a conversation with a message below.")
        :else
        (mapv (fn [{:keys [id text author replies more? last-author excerpt time]}]
                (el/button {:key id :class "conversation-item"
                            :on-click #(reviews/open-thread! dispatch! pane id)}
                  (el/span {:class "conversation-byline"}
                    (el/strong {} author)
                    (when time (el/span {} (.toLocaleDateString (js/Date. time)) (timestamp time))))
                  (el/span {:class "conversation-subject"} text)
                  (when (pos? replies)
                    (el/span {:class "conversation-latest"}
                      (el/strong {} (str replies (when more? "+") (if (= 1 replies) " reply" " replies")))
                      (el/span {} (str last-author " · " excerpt))))))
              conversations))
      (when older (el/button {:class "thread-action" :on-click #(show! older)} "Older conversations")))))

(defn- room-content [{:keys [workspace waiting pane window] :as state} dispatch!]
  (let [{:keys [chat]} workspace
        id (layout/room (:pane state))
        info (navigation/room-info (:directory state) id)
        proposals (session/room-proposals state id)
        wiki (activity-panel/wiki-plan workspace)
        chat-links {:rooms (set (map :id (:directory state)))
                    :open! (fn [{:keys [room resource review memory generation path]}]
                             (cond
                               review (dispatch! [:layout :open review])
                               path (dispatch! [:follow (layout/attachment room (some #(when (= [memory generation] [(:id %) (:generation %)]) %)
                                                                                      (:memories info)))
                                                {:path path}])
                               :else (dispatch! [:follow (layout/pane :room room) resource])))}
        links (fn [run]
                (assoc chat-links
                       :picture (fn [{:keys [memory generation path] :as found} label k]
                                  (when (and memory (= :image (media/kind (or path ""))))
                                    (media/picture {:room id :memory memory :generation generation :path path} label k dispatch!
                                                   #((:open! chat-links) (assoc found :room id)))))
                       :locate
                       (partial layout/file-link info (when run (filter #(some #{run} (:runs %)) proposals)))))
        raw-chat chat
        by-id (into {} (map (juxt :id identity)) proposals)
        by-run (into {} (for [row (rseq proposals) run (:runs row)] [run row]))
        show! #(dispatch! [:window pane %])
        selection (:selection window)
        reply (get-in state [:editor :shared-reply])
        reply (when (and selection (= selection (:selection reply))) reply)
        limit (or (:chat-limit workspace) 50)
        earlier! #(show! (if (< limit 200)
                           (cond-> (assoc window :limit (+ 50 limit))
                             (not (or (:before window) (:anchor window)))
                             (assoc :anchor (:id (last chat))))
                           {:before (:older workspace) :limit limit}))
        root (:root workspace)
        visible (into {} (map (juxt :id identity)) (cond-> chat root (conj root)))
        chat (timeline/room-rows chat root (:anchor workspace))
        ;; A proposal stands under the first answer that is about it. Later
        ;; versions change the card, and what Simmis says about it is only text.
        by-message (reduce (fn [found {:keys [id thread model-run] :as message}]
                             (let [placed (into #{} (comp cat (map :id)) (vals found))
                                   rows (cond (and (:proposal message) (= id thread)) (keep by-id [(:proposal message)])
                                              (and model-run (not= id (:trigger model-run)))
                                              (filter #(some #{(:run model-run)} (:runs %)) proposals))]
                               (assoc found id (remove (comp placed :id) rows))))
                           {} chat)
        rows (external/interleaved state chat (:older workspace))
        from-group? (set (get-in state [:external :from-group]))
        unanswered (when-not root (session/unanswered (assoc workspace :chat raw-chat)))
        refused (session/refused (assoc workspace :chat raw-chat) (get-in state [:external :refused]))
        target (some #(when (:default? %) %) (:memories info))]
    [(el/div {:class "conversation-heading"}
        (el/div {}
          (el/h2 {} (if root "Thread" (:title info)))
          (cond (layout/thread pane) (el/span {} (:title info))
                (layout/resource pane) (el/span {} "Private room")
                :else (el/div {:class "room-views" :role "group" :aria-label "Room view"}
                        (el/button {:aria-pressed (str (not (:conversations window))) :on-click #(show! {})} "Chat")
                        (el/button {:aria-pressed (str (boolean (:conversations window)))
                                    :on-click #(show! {:conversations true})} "Conversations")))
          (when (:external state)
            (external/controls state dispatch!))
          (models/active-run state))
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
      (cond
        (:selection window)
        (mail/shared-detail (:room-mail state) (nil? workspace) waiting show! (:title info)
                            #(dispatch! [:act (assoc (:selection window) :room id :op :discuss-conversation) pane])
                            #(dispatch! [:act {:op :link-memory :mode "detach" :destination id
                                               :memory (:memory selection)}])
                            (assoc reply
                                   :edit! #(dispatch! [:shared-editor pane (when % {:selection selection :editing %})])
                                   :submit! #(dispatch! [:shared-reply pane
                                                         (assoc % :room id :selection selection
                                                                :basis (if-let [editing (:editing reply)]
                                                                         (:basis editing)
                                                                         (get-in state [:room-mail :suggestion :version]))) ])))
        (:conversations window) (conversation-list state show! dispatch!)
        :else
        (el/div {:class "conversation-scroll" :aria-label (if root "Thread replies" "Room messages") :role "log"
               :ref timeline/follow! :data-loading (str (nil? workspace))
               :data-cursor (or (:before window) (:anchor window) "live")}
        (timeline/navigation chat (:newer workspace) #(when (or (:anchor window) (:before window)) (show! {})))
        (when (or (:anchor window) (:before window))
          (el/div {:class "file-toolbar"}
            (when (:newer workspace)
              (el/button {:class "thread-action" :on-click #(show! {:anchor (:newer workspace) :limit limit})} "Newer messages"))
            (el/button {:class "thread-action" :on-click #(show! {})} (if root "Latest replies" "Latest in room"))))
        (if (or root (seq rows))
          (el/div {:class "conversation-log"}
            (when (:older workspace)
              (el/button {:class "thread-action earlier" :on-click earlier!} "Earlier messages"))
            (mapv (fn [{:keys [author author-kind call shared transcript? wiki-run own-post? wiki-review schedule-ref assignment model-run handle audience text id thread reply time parent work work-truncated? discussion proposal issue may edited deleted] asked :requests evidence :guide-activity :as message}]
                    (if-let [row (:external-row message)]
                      (external/inline state row dispatch!)
                      (let [cards (by-message id)
                          editing! #(dispatch! [:editor pane (assoc (:editor state) :message %)])
                          change! #(do (editing! nil)
                                       (dispatch! [:act (merge {:op :change-message :room (layout/room pane) :message id} %)]))]
                    (el/div {:key id :data-message id :class (str "message-row" (when evidence " assistant-message") (when (= id (:anchor workspace)) " anchored"))}
                      (el/span {:class "message-avatar" :tabindex 0 :aria-label author
                                :data-peek (author-hint workspace author author-kind handle)}
                        (some-> author first str/upper-case))
                      (el/div {}
                        (el/strong {} author)
                        (when assignment (el/element :small {:title assignment} (str " · Agent " handle)))
                        (when (from-group? id) (external/origin (:external state)))
                        (timestamp time)
                        (when edited (el/element :small {:title (.toLocaleString (js/Date. edited))} " · edited"))
                        (when (seq audience)
                          (el/element :small {:title (str/join ", " (map :actor audience))}
                            (str " → " (str/join ", " (map #(or (:handle %) (:author %)) audience)))))
                        (when (and reply (not= reply (:id root)))
                          (let [parent (or parent (visible reply))]
                            (el/button {:class "parent-preview" :aria-label "Go to parent message"
                                        :data-peek (if (visible reply) (preview/tip (:author parent) (apply str (take 280 (:text parent))))
                                                       (pr-str {:room (layout/room pane) :message reply}))
                                        :on-click #(show! {:anchor reply})}
                              (if parent (str "↳ " (:author parent) (when (:assignment parent) (str " " (:handle parent))) " · " (-> (js/Array.from (str/trim (library/message-body info (:text parent)))) (.slice 0 96) (.join "")))
                                  "↳ Show parent"))))
                        (timeline/activity work)
                        (when (and model-run (not= id (:trigger model-run)))
                          (el/div {} (steps/view state dispatch! model-run)
                            (models/helpers state model-run id) (models/additions state dispatch! model-run)
                            (models/unsubmitted model-run)))
                        (when work-truncated? (el/span {} "Showing the first 32 actions only"))
                        (cond
                          deleted (el/p {:class "message-deleted"} text)
                          (and (= id (:message (:editor state))) (:edit may))
                          (message-editor text #(change! {:text %}) #(editing! nil))
                          ;; A card says what its post says. A post somebody made an issue stays.
                          (and issue (= text (:title issue))) nil
                          call (call-card pane dispatch!
                                          #(some->> (layout/file-link info nil %) ((:open! chat-links)))
                                          id call)
                          shared (share/card dispatch! (layout/room pane) shared #(reviews/open-thread! dispatch! pane id))
                          transcript? (meeting-card dispatch! text (by-run wiki-run) wiki-run)
                          schedule-ref (activity-panel/inline state dispatch! schedule-ref text)
                          ;; The card says what this post says.
                          (and proposal (seq cards)) nil
                          (= :automation author-kind) (el/p {:class "schedule-post"} text)
                          :else (el/div {:class "message-body" :ref timeline/measure-body!} (markdown/view (library/message-body info text) (links (:run model-run)))))
                        (when issue (issues/room-card state dispatch! issue))
                        (requests/view state dispatch! asked)
                        (mapv #(reviews/card dispatch! %) cards)
                        (mapv #(tried/card dispatch! info (assoc % :run (:run model-run))) (:tried model-run))
                        (when (and discussion (not root) (not (session/only-answered? chat message)))
                          (discussion-link pane dispatch! id discussion))
                        (when-let [review (by-id wiki-review)] (reviews/card dispatch! review))
                        (when-not transcript? (library/citation state info id text dispatch!))
                        ;; An assistant names many sources. A card for each would hide its answer.
                        (when-not (or author-kind transcript? deleted call shared (:assignment message))
                          (link-card/view state id text dispatch!))
                        (when-not transcript? (reviews/references proposals text dispatch!))
                        (when (and model-run (= id (:trigger model-run)))
                          (el/div {} (steps/view state dispatch! model-run)
                            (models/helpers state model-run id) (steps/failure state model-run)
                            (models/additions state dispatch! model-run)))
                        (models/stream state id)
                        (when (= id (:id unanswered)) (models/silence state dispatch! unanswered))
                        (when (and (= id (:id refused)) (not= id (:id unanswered))) (models/allow state dispatch! refused))
                        (when evidence (guide-activity state dispatch! evidence))
                        (el/div {:class "message-actions"}
                          (when (:edit may)
                            (el/button {:class "thread-action" :title "Edit" :aria-label "Edit message" :on-click #(editing! id)}
                              (icons/icon :rename)))
                          (when (:delete may)
                            (el/button {:class "thread-action" :title "Delete" :aria-label "Delete message"
                                        :on-click #(when (js/confirm (str "Delete this message?\n\nNobody in this room can read it any more, and assistants are no longer given it. "
                                                                          "Copies stay where it was quoted, in the working logs of assistants that read it, and on the server until it is erased."))
                                                     (change! {:delete true}))}
                              (icons/icon :delete)))
                          (when (and own-post? (not wiki-review) (= :enabled (:state wiki)))
                            (activity-panel/propose-note state dispatch! wiki id true))
                          (el/button {:class "thread-action" :title "Copy link" :aria-label "Copy link"
                                      :on-click #(js/prompt "Copy Markdown link"
                                                           (str "[Message](simmis:message/" (layout/room pane) "/" id ")"))}
                            (icons/icon :link))
                          (el/button {:class "thread-action" :title "Reply" :aria-label "Reply"
                                      :on-click (fn [e]
                                                  (composer/focus-composer! e)
                                                  (dispatch! [:reply pane id]))}
                            (icons/icon :reply))
                          (when (and (not issue) (not evidence) (not reply) (= id thread) (not root) (ui/allowed? state :raise-issue))
                            (el/button {:class "thread-action" :title "Make it an issue" :aria-label "Make it an issue"
                                        :on-click (fn [_] (issues/raise! dispatch! (layout/room pane) {:id id :text (library/message-body info text)}) nil)}
                              (icons/icon :issues)))
                          (when (and thread (not root))
                            (el/button {:class "thread-action" :title "View thread" :aria-label (if reply "View thread" "Open thread")
                                        :on-click #(reviews/open-thread! dispatch! pane thread)}
                              (icons/icon :thread)))))))))
                  rows))
          (el/div {:class "conversation-empty"}
            (el/strong {} "Start a conversation")
            (el/p {} (if target (str "Default memory · " (:title target))
                         "Choose a default Memory in Room settings."))
            (when-let [notice (routes/notice (get-in workspace [:models :catalog]) (get-in workspace [:models :route]))]
              (el/p {} (str notice " Change this in Room settings.")))))
        (when root
          (el/div {:class "thread-root" :tabindex -1}
            (el/strong {} (str (:author root) (when (:assignment root) (str " " (:handle root)))))
            (el/p {} (library/message-body info (:text root)))
            (when-let [entry (some #(when (= (:id root) (:trigger %)) %) (get-in workspace [:models :runs]))]
              (models/helpers state entry (:id root)))
            (models/stream state (:id root))
            (when (:source-discussion? root)
              (el/div {}
                (if-let [selection (get-in state [:room-mail :selection])]
                  (el/button {:class "thread-action"
                              :on-click #(do (dispatch! [:window (layout/base pane) {:conversations true :selection selection}])
                                             (dispatch! [:layout :open (layout/base pane)]))}
                    "View shared mail")
                  (el/span {} "Source unavailable"))
                (el/p {:class "team-note"} "Comments stay in the room. Nothing is emailed.")))
            (when-let [row (session/thread-proposal state id (:id root))] (reviews/card dispatch! row))
            (library/citation state info (:id root) (:text root) dispatch!)))))]))

(defn- memory-notice
  "Said to everyone in the room, because code of their agents is stopped."
  [{{{:keys [limit]} :heap} :memory-use}]
  (el/p {:class "room-notice" :role "status"}
    (str "This room has used up its server memory (" limit " MB). Agents cannot run larger code until some is free.")))

(defn view [{:keys [workspace pane composer] :as state} dispatch!]
  (el/component
    (if (external/searching? state)
      (external/history state dispatch!)
      (el/div {:class "conversation"}
        (room-content state dispatch!)
        (when (= :full (get-in workspace [:memory-use :heap :level])) (memory-notice workspace))
        (cond
          (get-in state [:window :selection]) nil
          (or (nil? workspace) (and (layout/thread pane) (not (:root workspace))))
          (el/p {:role "status"} (if (:error workspace) "Thread unavailable" "Loading messages…"))
          :else
          (let [drafts (iv/get-new (sp/track composer))]
            (composer/view (assoc state :drafts drafts) dispatch!)))))))
