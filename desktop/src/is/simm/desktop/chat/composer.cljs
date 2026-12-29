(ns is.simm.desktop.chat.composer
  (:require [is.simm.desktop.memory.transfer :as transfer]
            [is.simm.desktop.ui.icons :as icons]
            [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.sync.session :as session]
            [is.simm.desktop.chat.timeline :as timeline]
            [is.simm.desktop.chat.model-panel :as models]
            [is.simm.desktop.workspace.navigation :as navigation]
            [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(defn focus-composer! [event]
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
        (icons/tool :attach "Attach file"
                    #(open! (or (some (fn [m] (when (:default? m) m)) attachments) (first attachments))))
        (el/div {:class "revision-picker"}
          (el/div {:class "file-toolbar"}
            (mapv (fn [m]
                    (el/button {:key (:id m) :disabled (= (:memory request) (:id m))
                                :on-click #(open! m)} (:title m))) attachments)
            (el/button {:on-click #(select! nil)} "Close"))
          (let [target (some #(when (= (:memory request) (:id %)) %) attachments)
                folder (:folder request)]
            (when (and folder (:revision files) (= "write" (:permission target))
                       (some #{"simmis_save-file"} (:actions state)))
              (el/div {:class "file-toolbar"}
                (transfer/upload "Upload and attach" (:waiting state)
                  #(dispatch! [:upload pane {:files % :folder folder :basis (:revision files)
                                             :target (assoc base :room room)}]))
                (el/span {} (str "Saves to " (:title target) (when-not (= "/" folder) (str "/" folder))
                                 " immediately. Send the message when ready.")))))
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

(defn- chat-mode [workspace draft replying proposal]
  (let [text (or (:text draft) "")
        token (when-not (:dismissed? draft)
                (second (re-find #"(?:^|\s)(@[A-Za-z0-9-]*)$" text)))
        shortcuts (when-not (:dismissed? draft)
                    (filterv #(and (:value %) (<= (count (:value %)) 4000)) (timeline/suggestions workspace text)))]
    {:addressed (session/direct-assistant workspace draft
                                         (when-not (and (:thread workspace)
                                                        (= replying (:thread workspace))
                                                        (session/asks-in-thread? workspace text proposal)) replying))
     :blank? (str/blank? text)
     :paused? (and (false? (:guide-enabled workspace))
                   (boolean (re-find #"^\s*@guide(?:[\s,:]|$)" (str/lower-case text))))
     :shortcuts shortcuts
     :token token
     ;; A paste can change the prefix while keeping the same mention.
     :prefix (when token (subs text 0 (- (count text) (count token))))}))

(defn- uploader "Saves files to the Memory that attachments come from, and adds them to the draft." [{:keys [pane directory citation actions waiting]} dispatch!]
  (let [room (layout/room pane)
        target (some #(when (if citation (= (:memory citation) (:id %)) (:default? %)) %) (:memories (navigation/room-info directory room)))]
    (when (and (not waiting) (= "write" (:permission target)) (some #{"simmis_save-file"} actions))
      (with-meta #(dispatch! [:upload pane {:files % :folder (:folder citation)
                                            :target {:room room :memory (:id target) :generation (:generation target)}}])
        {:title (:title target)}))))

(defn- attachments [{:keys [pane directory]} upload! dispatch!]
  (let [room (layout/room pane)
        memories (:memories (navigation/room-info directory room))]
    (transfer/drop-target
      (when upload!
        (fn [local]
          (when (js/confirm (str "Save to " (:title (meta upload!)) " now and attach to your draft?"))
            (upload! local))))
      (fn [{:keys [memory path revision]}]
        (if-let [m (some #(when (= memory (:id %)) %) memories)]
          (dispatch! [:append-file pane (session/reference directory (layout/attachment room m) path revision)])
          (js/alert "Attach this Memory to the room before sharing its files."))))))

(defn view [{:keys [workspace drafts waiting pane] :as state} dispatch!]
  (let [{:keys [agents chat root]} workspace
        upload! (uploader state dispatch!)
        drop (attachments state upload! dispatch!)
        draft (get drafts pane)
        text (or (:text draft) "")
        replying (session/reply-to pane draft)
        ;; In the thread of a draft or an agent's open proposal, a request is for its next version.
        proposal (session/thread-proposal state (layout/room pane) (:thread workspace))
        revising (when (and (session/pending? proposal) (= :review (:space proposal))) (:id proposal))
        parent (when (:reply draft) (some #(when (= replying (:id %)) %) (conj chat root)))
        {:keys [addressed paused? blank? token prefix shortcuts] :as mode} (chat-mode workspace draft replying proposal)
        routes (get-in workspace [:models :routes])
        {:keys [blocked? runs unfunded]} (:models workspace)
        run-busy? (boolean (or blocked? unfunded (models/running? (first runs))))
        may-ask? (and addressed (session/may-ask? workspace addressed))
        ;; Nobody waits for an agent they did not address.
        aside? (:unaddressed? addressed)
        direct? (and may-ask? (:session addressed) (:route addressed) (some #{(:route addressed)} routes)
                     (not (and aside? run-busy?)))
        ;; A message to an agent that is working reaches it there.
        working (when-not (or replying (:thread workspace))
                  (let [{:keys [agent] :as run} (first runs)]
                    (when (session/steerable? run)
                      (assoc run :name (or (some #(when (= agent (:id %)) (:name %)) agents) (:handle run))))))
        thread-run (session/thread-steering workspace draft addressed)
        adding (when (and direct? (not aside?) (= (:agent working) (:id addressed))) working)
        disabled? (or (and direct? run-busy? (not adding))
                      waiting paused? blank?)
        post [:send-chat (cond-> {:op :post :room (layout/room pane)}
                           replying (assoc :reply replying)) pane]
        send (cond
               adding [:send-chat {:op :steer-model :room (layout/room pane) :run (:run adding)} pane]
               direct?
               [:send-chat (merge {:op :ask-model :agent (:id addressed) :route (:route addressed)
                                   :room (layout/room pane)}
                                  (when aside? {:unaddressed true})
                                  (if revising
                                    {:review revising}
                                    (if-let [thread (:thread workspace)]
                                      {:thread thread} {:direct (:session addressed)}))) pane]
               :else post)
        changed #(assoc (dissoc draft :dismissed?) :text %)
        edit! #(dispatch! [:draft pane (changed %)])
        suggestions (when token
                      (filterv #(and (:active %) (str/starts-with? (:handle %) (str/lower-case token)))
                               (concat agents (:members workspace))))
        complete-handle! #(edit! (str prefix % " "))
        complete! #(if (seq suggestions)
                     (complete-handle! (:handle (first suggestions)))
                     (edit! (:value (first shortcuts))))]
    (el/div {:on-dragover (:on-dragover drop) :on-dragleave (:on-dragleave drop) :on-drop (:on-drop drop)
             :class "team-stack message-composer"}
      (when (and (:models workspace) (not replying))
        (models/controls state))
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
        {:aria-label "Team message"
         :placeholder (cond replying "Reply in this thread…"
                            working (if (get-in workspace [:models :personal?])
                                      (str (:name working) " is working · add something")
                                      (str "Message the room · " (:handle working) " to add to its work"))
                            (some #(and (:active %) (= "always" (:policy %))) agents)
                            (str "Message " (str/join ", " (map :name (filter #(and (:active %) (= "always" (:policy %))) agents))) "…")
                            :else "Message the room · @ to mention")
         ;; Chat is native between semantic changes. A controlled :value
         ;; would restore the last published string after every input. What
         ;; was typed since this view was made is newer than its text.
         :on-commit (fn [^js box] (dispatch! [:show-draft pane box]) nil)
         :on-paste (fn [event]
                     (when-let [files (transfer/pasted event)]
                       (.preventDefault event)
                       (if upload! (upload! files)
                         (js/alert "This room has no Memory that you can add files to."))))
         :rows 2 :maxlength 4000
         :on-input (fn [event]
                     (let [next (changed (.. event -target -value))
                           native? (= mode (chat-mode workspace next replying proposal))]
                       (dispatch! [(if native? :typing :draft) pane next])))
         :on-keydown (fn [e]
                       (when-not (or (.-isComposing e) (= 229 (.-keyCode e)))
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
      (el/div {:class "file-toolbar" :style {:justify-content "space-between"}}
        (picker state dispatch!)
        (el/element :small {:style {:color "var(--mono-text-secondary)"}}
            (cond
              paused? "Guide is paused. Remove @guide to post to the room."
              adding (str (:name adding) " receives this at the next step")
              (and direct? unfunded) (models/unfunded unfunded)
              (and direct? run-busy?) (str (:handle (first runs)) " is still working here. One request at a time.")
              (and direct? aside?) (str (:name addressed) (if (= "decides" (:answers addressed)) " reads this and decides whether to answer" " answers this question"))
              (or direct? aside?) "Enter to send · Shift+Enter for a new line"
              (and addressed (not may-ask?)) (str "Only the owner of this room can ask " (:handle addressed) ". This goes to the people here.")
              (and addressed (:route addressed)) "Assigned model unavailable · Room post only"
              (and addressed (not (:models workspace))) "No model is enabled in this room."
              (and addressed (= "off" (:override addressed))) "Direct replies off · Room post only"
              addressed "Choose a model in Room settings"
              :else "Enter to send · Shift+Enter for a new line"))
        (when (and (not (:thread workspace)) (session/lacks-assistant? workspace))
          (el/button {:class "thread-action" :title "No assistant takes part in this room, so only people answer. Add one in Room settings."
                      :on-click #(dispatch! [:layout :open (layout/settings-tab pane)])} "Add an assistant"))
        (when thread-run
          (el/button {:class "thread-action" :disabled (boolean (or waiting blank?))
                      :title "Send this text to the current Run at its next model step."
                      :on-click #(dispatch! [:send-chat {:op :steer-model :room (layout/room pane)
                                                         :run (:run thread-run)} pane])}
            (str "Add to " (:handle thread-run) "’s Run")))
        (models/stop state dispatch!)
        (when direct?
          (el/button {:class "thread-action" :disabled (boolean (or waiting blank?))
                      :title "Ask nobody. Assistants read it when they are asked something later."
                      :on-click #(dispatch! post)} "Post only"))
        (el/button {:class "btn desk-action" :disabled (boolean disabled?)
                    :on-click #(dispatch! send)}
          (cond (and direct? revising) "Request changes" (and direct? (not aside?)) (str "Send to " (:name addressed))
                (:source-discussion? root) (str "Post in " (:title (navigation/room-info (:directory state) (layout/room pane))))
                :else "Post message"))))))
