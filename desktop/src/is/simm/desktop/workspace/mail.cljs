(ns is.simm.desktop.workspace.mail
  "Read a private copy or a separately authorized room selection. The browser receives text, never remote HTML."
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.icons :as icons]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- stamp [millis] (if (pos? millis) (.toLocaleString (js/Date. millis)) "Date unknown"))
(defn- title [subject] (if (str/blank? subject) "(No subject)" subject))

(def ^:private changed-thread
  "Nothing sent. Could not confirm this is the latest message. Check the thread in Gmail and review the latest message.")

(defn- reply-panel [{:keys [request result pane reply-status send-outcome]} dispatch! {:keys [id subject]}]
  (let [{:keys [version state to text at observed]} (get-in result [:replies id])
        busy? (boolean (:pending reply-status))
        error (when (= id (:message reply-status)) (:error reply-status))
        change! (fn [action fields]
                  (dispatch! [:rehearse-reply pane
                              (merge {:request (dissoc request :query) :message id
                                      :action action :basis version} fields)]))
        button (fn [label action]
                 (el/button {:type "button" :class "thread-action" :disabled busy?
                             :on-click #(change! action nil)} label))
        initial (fn [value] (fn [^js node] (when node (set! (.-defaultValue node) (or value ""))) nil))]
    (el/div {:class "mail-reply"}
      (if (or (nil? state) (= :empty state))
        (button (if (:send-via result) "Draft a private reply" "Try a private reply") :edit)
        (el/div {:class "mail-audience"}
          (el/strong {} (case state :editing (if (:send-via result) "Private reply" "Private reply · Simulation")
                                    :review "Review this reply"
                                    :simulated "Simulated outbox · Nothing was sent"))
          (when (= :simulated state)
            (el/p {:class "team-note"} (str "Simulated " (stamp at) " · Copy from " (stamp observed))))
          (el/p {} (str "From " (:reply-from result)))
          (el/p {} (str "Subject · " (title subject)))
          (el/p {:class "team-note"}
            (if (:send-via result)
              "Sending requires a separate terminal confirmation. One recipient, no attachments. A changed copy clears the draft."
              "Only you can see this. Nothing is sent or shared. No attachments. Changes to the copy or cache expiry clear this reply."))
          (if (= :editing state)
            (el/form {:key version :autocomplete "off"
                      :on-submit (fn [e]
                                   (.preventDefault e)
                                   (let [fields (js/FormData. (.-currentTarget e))]
                                     (change! :review {:to (.get fields "to") :text (.get fields "text")})))}
              (el/label {} "To"
                (el/input {:type "email" :required true :name "to" :maxlength 254
                           :placeholder "One email address" :ref (initial to)}))
              (el/label {} "Reply"
                (el/textarea {:rows 5 :required true :name "text" :maxlength 32768
                              :spellcheck "false" :ref (initial text)}))
              (el/p {:class "team-note"} "Unsaved edits are lost when you leave this view.")
              (el/div {:class "activity-links"}
                (el/button {:class "desk-action" :type "submit" :disabled busy?} "Review reply")
                (button "Discard reply" :discard)))
            (el/div {}
              (el/p {} (str "To " to))
              (el/div {:class "mail-body"} text)
              (el/div {:class "activity-links"}
                (when (= :review state)
                  (el/button {:class "desk-action" :disabled busy?
                              :on-click #(change! :simulate nil)} "Simulate reply"))
                (when (and (= :review state) (:send-via result))
                  (case send-outcome
                    :sending (el/span {:role "status"} "A reply is being submitted.")
                    (:unknown :locked) (el/span {:role "status"} "Sending paused. Check Settings → Connections.")
                    (button (if (= :gmail (:send-via result)) "Confirm Gmail send in terminal" "Confirm SMTP send in terminal") :send)))
                (when (= :review state) (button "Edit reply" :edit))
                (button (if (= :simulated state) "Clear simulation" "Discard reply") :discard))))))
      (when (and (= id (:message reply-status)) (:accepted reply-status))
        (el/p {:role "status"} "Accepted by the mail provider. Delivery is unconfirmed."))
      (when error
        (el/p {:role "alert"}
          (case error
            :invalid "Enter one email address and a nonempty reply."
            :thread-changed changed-thread
            :stale "This reply has changed. Check the latest version."
            (if (= :send (:action reply-status))
              "Send unconfirmed. Check Settings → Connections and your sent mail before trying again."
              "Cannot confirm the simulation. Reopen this conversation to check. Nothing was sent.")))))))

(defn- letter [{:keys [id subject from to date text attachments partial?]} preview! & [reply]]
  (el/element :article {:class "mail-letter" :key id}
    (el/h3 {} (title subject))
    (el/strong {} (if (seq from) from "Unknown sender"))
    (el/p {:class "team-note"} (str (stamp date) (when (seq to) (str " · To " to))))
    (el/div {:class "mail-body"} text)
    (when partial? (el/p {:class "team-note"} "This copy is incomplete. Open the original for the full message."))
    (when (seq attachments)
      (el/div {:class "activity-links"}
        (mapv (fn [i {:keys [name data]}]
                (if data
                  (el/a {:key i :download name :href (str "data:application/octet-stream;base64," data)}
                    (icons/icon :download) (str " " name))
                  (el/span {:key i} (str name " · Available in the original"))))
              (range) attachments)))
    (when preview!
      (el/button {:class "thread-action" :on-click #(preview! {:message id})}
        "Preview this message for a room"))
    reply))

(defn shared-list [{:keys [rows more?]} show!]
  (when (seq rows)
    (el/section {:class "shared-mail" :aria-label "Shared mail"}
      (el/h3 {} "Shared mail")
      (mapv (fn [{:keys [selection from date subject count]}]
              (el/button {:class "conversation-item" :key (:memory selection)
                          :on-click #(show! {:conversations true :selection selection})}
                (el/span {:class "conversation-byline"}
                  (el/strong {} (if (seq from) from "Unknown sender"))
                  (el/span {} (stamp date)))
                (el/span {:class "conversation-subject"} (title subject))
                (el/span {:class "conversation-latest"}
                  (str count (if (= count 1) " message" " messages") " · Read only"))))
            rows)
      (when more? (el/p {} "Showing the 30 most recently attached selections."))
      (el/h3 {} "Room discussions"))))

(defn- reply-dialog [{:keys [suggestion messages sender]} {:keys [index basis send?]} pending error cancel! submit!]
  (let [stale? (not= basis (:version suggestion))
        unavailable? (and send? (or (nil? sender) (= :sending (:outcome sender))))
        uncertain? (and send? (or (#{:unknown :unavailable} error)
                                   (#{:locked :unknown} (:outcome sender))))
        blocked? (boolean (or pending stale? unavailable? uncertain?))
        target (nth messages index)
        close! (fn [e]
                 (.preventDefault e)
                 (when (and (not pending) (js/confirm "Discard your unsaved changes?")) (cancel!)))]
    (el/element :dialog {:class "mail-reply mail-dialog" :aria-label (if send? "Private review" "Suggest a reply")
                         :ref (fn [node]
                                (when node
                                  (set! (.-oncancel node) close!)
                                  (js/requestAnimationFrame
                                   #(when (and (.-isConnected node) (not (.-open node))) (.showModal node)))))}
      (el/h3 {} (if send? "Private review" "Suggest a reply"))
      (el/p {} (str "Reply to " (:from target) " · " (stamp (:date target)) " · " (title (:subject target))))
      (el/p {:class "team-note"}
        (cond
          unavailable? "Sending is unavailable. Check Settings → Connections."
          send? (str "From " (:from sender) ". Only you see the recipient. Check for later mail before confirming in the terminal.")
          :else "Everyone with access to this selection can read and edit your suggestion. Only the mailbox owner can send. Closing access clears unsaved text."))
      (el/form {:autocomplete "off"
                :on-submit (fn [e]
                             (.preventDefault e)
                             (let [fields (js/FormData. (.-currentTarget e))]
                               (when-not blocked?
                                 (submit! (if send?
                                            {:action :send-shared :to (.get fields "to")}
                                            {:action :suggest :index index :text (.get fields "text")})))))}
        (if send?
          (el/div {}
            (when-not stale? (el/div {:class "mail-body"} (:text suggestion)))
            (el/label {} "To" (el/input {:type "email" :required true :name "to" :maxlength 254
                                         :disabled pending :placeholder "One email address"})))
          (el/label {} "Suggested reply"
            (el/textarea {:rows 6 :required true :aria-label "Suggested reply" :name "text" :maxlength 32768 :spellcheck "false"
                          :disabled pending :ref #(when (and % (not stale?))
                                                    (set! (.-defaultValue %) (or (:text suggestion) "")))})))
        (when (or pending stale? error uncertain?)
          (el/p {:role "status"}
            (cond
              pending (if send? "Waiting for terminal confirmation or provider response…" "Saving…")
              uncertain? "This reply may have been sent. Check Settings → Connections and your sent mail before trying again."
              stale? "Someone changed the suggestion. Check the latest version before editing again."
              (= error :thread-changed) changed-thread
              (= error :declined) "Declined in the terminal."
              (= error :invalid) "Check the recipient or reply text."
              send? "Submission unconfirmed. Check Settings → Connections and your sent mail."
              :else "Save unconfirmed. Check the suggestion before trying again.")))
        (el/div {:class "activity-links"}
          (el/button {:type "submit" :class "desk-action" :disabled blocked?}
            (if send? "Confirm send in terminal" "Save suggestion"))
          (el/button {:type "button" :class "thread-action" :disabled pending :on-click close!} "Cancel"))))))

(defn- shared-reply [{:keys [suggestion sender can-suggest?]} i
                     {:keys [pending edit! submit!]}]
  (let [{:keys [index author text version]} suggestion
        here? (= index i)
        disabled? (boolean pending)]
    (when (and can-suggest? (or here? (nil? index)))
      (el/div {:class "mail-reply"}
        (when here?
          (el/div {:class "mail-audience"}
            (el/strong {} (str "Suggested reply · " author))
            (el/div {:class "mail-body"} text)
            (el/p {:class "team-note"} "Visible to these readers until access ends. Only the owner can submit a reply.")))
        (el/div {:class "activity-links"}
          (el/button {:class "thread-action" :disabled disabled?
                      :on-click #(edit! {:index i :basis version})}
            (if here? "Edit suggestion" "Suggest a reply"))
          (when here?
            (el/button {:class "thread-action" :disabled disabled?
                        :on-click #(when (js/confirm "Remove the suggestion for all readers?")
                                     (submit! {:action :discard-suggestion}))}
              "Discard suggestion"))
          (when (and here? sender (not (#{:unknown :locked :sending} (:outcome sender))))
            (el/button {:class "desk-action" :disabled disabled?
                        :on-click #(edit! {:index i :basis version :send? true})}
              "Review privately")))))))

(defn shared-detail [{:keys [messages owner?] :as item} loading? waiting show! room-title discuss! detach!
                     {:keys [editing pending error accepted edit! submit!] :as actions}]
  (el/div {:class "conversation-list" :role "region" :aria-label "Shared mail"}
    (el/section {:class "shared-mail"}
      (el/button {:class "thread-action" :on-click #(show! {:conversations true})}
        "← All conversations")
      (cond
        loading? (el/p {:role "status"} "Loading shared mail…")
        (empty? messages) (el/p {:role "status"} "This selection is unavailable.")
        :else
        (el/div {}
          (el/h3 {} "Shared mail")
          (el/p {:class "team-note"} "Read only · Only the approved text is shown. Attachments and later replies are excluded.")
          (el/p {:class "team-note"}
            (str "Everyone in " room-title " can see the discussion. Comments remain in the room after removal. Nothing is emailed."))
          (el/button {:class "thread-action" :disabled (boolean waiting) :on-click discuss!}
            (str "Discuss in " room-title))
          (when owner?
            (el/button {:class "thread-action" :disabled (boolean waiting)
                        :on-click #(when (js/confirm "Remove this mail selection for everyone in this room?")
                                     (detach!))}
              "Remove from room"))
          (case (get-in item [:sender :outcome])
            :sending (el/p {:role "status"} "A reply is being submitted.")
            (:unknown :locked) (el/p {:role "alert"} "Sending paused. Check Settings → Connections and your sent mail.")
            (when accepted
              (el/p {:role "status"} "The provider accepted your previous submission. Delivery is unconfirmed.")))
          (when (and error (not editing))
            (el/p {:role "alert"} "Could not confirm the change. Check the latest suggestion."))
          (when editing
            (reply-dialog item editing (boolean pending) error #(edit! nil) submit!))
          (mapv (fn [i message] (letter (assoc message :id i) nil (shared-reply item i actions))) (range) messages))))))

(defn- confirmation [{:keys [pending reviewed verified shared error]} review! verify! share!]
  (el/div {}
    (el/p {:class "team-note"} "Start your paired terminal reviewer first. Rehearsing uses only your private copy.")
    (el/button {:class "thread-action" :disabled (boolean pending) :on-click review!}
      "Rehearse confirmation")
    (when verify!
      (el/button {:class "thread-action" :disabled (boolean pending) :on-click verify!}
        "Check selection with Google"))
    (when share!
      (el/div {}
        (el/p {} "Test mail only. Confirm the Google check, then confirm sharing in your terminal. Simmis repeats checks every 30 seconds while shared. Readers can copy the text. Room comments remain after access ends.")
        (el/button {:class "desk-action" :disabled (boolean pending) :on-click share!}
          "Review sharing with this room")))
    (el/p {:role "status"}
      (cond
        shared "Sharing was approved. Check Conversations for current access or remove the selection there."
        pending "Waiting for confirmation or checking the selection…"
        verified "The selection matched Gmail at the time of the check. Nothing was shared."
        (= :unverified error) "Could not verify the selection. Check your copy and Google access."
        reviewed "Rehearsal complete. Nothing was shared."
        (= :declined error) "Review declined."
        (= :unavailable error) "Check your terminal. If you approved sharing, check Conversations before trying again."
        error "Review cancelled. Check the current preview and try again."))))

(defn- review [destinations {:keys [room scope] :as preview}
               {:keys [readers messages audience can-review?]} preview! status review! verify! share!]
  (let [target (some #(when (= room (:id %)) %) destinations)]
    (el/div {:class "mail-review"}
      (el/h3 {} (case scope
                  :account "Private preview · Account copy"
                  :folder "Private preview · Folder copy"
                  "Private preview"))
      (el/p {} "Only you can see this preview.")
      (if (and target (seq readers))
        (el/div {:class "mail-audience"}
          (el/strong {} (str "Who would see this in " (:title target) " today"))
          (el/ul {}
            (mapv (fn [i {:keys [name handle owner?]}]
                    (el/li {:key i} (str name (when (seq handle) (str " · @" handle))
                                         (when owner? " (owner)")))) (range) readers))
          (el/label {:class "mail-policy"}
            (el/input {:type "checkbox" :checked (= :members audience)
                       :on-change #(preview! (assoc preview :audience (if (.. % -target -checked) :members :fixed)))})
            "Follow room membership")
          (el/p {:role "status"}
            (if (= :members audience)
              "New members would see these messages, including earlier mail. People who leave would lose access."
              "Only these people. A membership change would close access for everyone until a new review."))
          (when (false? can-review?)
            (el/p {:class "team-note"} "Review covers up to 50 messages. Choose one message or a shorter thread."))
          (when can-review? (confirmation status review! (when (= :fixed audience) verify!)
                                          (when (= :fixed audience) share!)))
          (el/button {:class "thread-action" :on-click #(preview! (dissoc preview :room :audience))}
            "Choose another room"))
        (if (seq destinations)
          (el/div {:class "mail-audience"}
            (el/strong {} "Choose a room to see its current readers")
            (el/div {:class "activity-links"}
              (mapv (fn [{:keys [id title]}]
                      (el/button {:key id :class "thread-action" :on-click #(preview! (assoc preview :room id))}
                        title))
                    destinations)))
          (el/p {} "You need a shared room you own to preview its readers.")))
      (el/p {} (str (count messages) (if (= 1 (count messages)) " message" " messages")
                    " from this copy. Earlier correspondence quoted in the text is included."))
      (el/p {:class "team-note"}
        "The preview excludes attachments, edits and future messages.")
      (mapv (fn [i message] (letter (assoc message :id i) nil)) (range) messages))))

(defn label [{:keys [address folder provider account]}]
  (str address " · " (if account "Account copy" folder) " · " (if (= provider "gmail") "Gmail" "Briefkasten")))

(defn view [{:keys [request result pane conversation-memory destinations review-status] :as view-data} dispatch!]
  (let [{:keys [query thread preview]} request
        {:keys [rows messages error observed revision partial?]} result
        select! #(dispatch! [:editor pane %])
        account? (:account? conversation-memory)
        detail (select-keys request [:query :thread :revision])
        preview! #(select! (assoc detail :revision (or (:revision request) revision) :preview %))
        search! #(select! (when (seq %) {:query %}))]
    (el/div {:class "tasks-view team-view"}
      (el/div {:class "activity-view mail-view"}
        (el/div {:class "mail-heading"}
          (el/h2 {} (:title conversation-memory))
          (el/span {:class "team-note"} "Private · Read only"))
        (el/span {:class "team-note"} (if (= "gmail" (:provider conversation-memory)) "Gmail" "Briefkasten"))
        (when observed
          (el/p {:class "team-note"} (str "Last copied " (stamp observed)
                                          (when partial? " · Partial copy"))))
        (when account?
          (el/p {:class "team-note"} "Includes sent and archived mail. Excludes drafts, spam and trash. Only the latest copy is shown."))
        (cond
          (and thread preview (not= :changed error))
          (el/button {:class "thread-action" :on-click #(select! detail)} "← Back to thread")
          (or thread preview)
          (el/button {:class "thread-action" :on-click #(search! query)}
            (if (seq query) "← Back to results" "← Back to conversations"))
          :else
          (el/form {:class "file-toolbar" :key (str "mail-" (:generation request) "-" query)
                    :on-submit (fn [e]
                                 (.preventDefault e)
                                 (search! (str/trim (.get (js/FormData. (.-currentTarget e)) "query"))))}
            (el/input {:type "search" :name "query" :placeholder "Search this copy" :maxlength 128
                       :aria-label "Search mail" :autocomplete "off"
                       :ref (fn [^js node] (when node (set! (.-defaultValue node) (or query ""))))})
            (el/button {:class "desk-action" :type "submit"} "Search")
            (when (seq query)
              (el/button {:type "button" :class "thread-action" :on-click #(search! nil)} "Clear"))))
        (when (and (not preview) (not thread) (not (seq query)) (seq rows))
          (el/button {:class "thread-action" :on-click #(preview! {:scope (if account? :account :folder)})}
            (if account? "Preview account copy for a room" "Preview folder copy for a room")))
        (cond
          (or (nil? result) (= error :loading)) (el/p {:role "status"} "Loading mail…")
          (= :changed error) (el/p {:role "status"} "The mailbox changed. Return to the list and review the new copy.")
          (and preview error) (el/p {:role "alert"} "Preview unavailable. Go back and review your selection.")
          error (el/p {:role "alert"} "Mail unavailable. Check the selected source in Settings.")
          preview (review destinations preview result preview!
                          (when (= (:head result) (:head review-status)) review-status)
                          #(dispatch! [:review-mail pane {:request request :head (:head result)}])
                          (when (:verify-gmail? conversation-memory)
                            #(dispatch! [:verify-gmail pane {:request request :head (:head result)}]))
                          (when (and thread (:share-gmail? conversation-memory))
                            #(dispatch! [:share-gmail pane {:request request :head (:head result)}])))
          thread (el/div {}
                   (when (> (count messages) 1)
                     (el/button {:class "thread-action" :on-click #(preview! {:whole-thread? true})}
                       (str "Preview thread for a room (" (count messages) ")")))
                   (mapv #(letter % preview! (reply-panel view-data dispatch! %)) messages))
          (empty? rows) (el/p {} (if (seq query) "No conversations match this search." "No messages in this copy."))
          :else
          (mapv (fn [{:keys [thread subject from date excerpt attached? count]}]
                  (el/button {:key thread :class "mail-row"
                              :on-click #(select! {:query query :thread thread :revision revision})}
                    (el/span {:class "mail-heading"}
                      (el/strong {} (if (seq from) from "Unknown sender"))
                      (el/span {:class "team-note"} (stamp date)))
                    (el/span {} (when attached? (icons/icon :attach)) (title subject)
                      (when (> count 1) (el/strong {} (str " · " count))))
                    (el/span {:class "mail-excerpt"} excerpt)))
                rows))))))
