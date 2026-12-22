(ns is.simm.desktop.examples.intake-view
  (:require [is.simm.desktop.ui.controls :as ui]
            [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]
            [is.simm.desktop.examples.enquiries :as q]))

(def titles {:pending "Pending" :clarify "Needs details" :review "Ready for review"
             :approved "Approved for follow-up" :rejected "Declined" :abandoned "Closed"})

(defn- field [draft busy dispatch! k label]
  (el/label {:key (name k) :class "intake-field"}
    (el/span {} label)
    (el/element (if (= k :summary) :textarea :input)
      {:value (get draft k "") :disabled busy :aria-label label :maxlength 4000
       :rows (when (= k :summary) 4)
       :on-input #(dispatch! [:change k (.. % -target -value)])})))

(defn- events [history]
  (el/ol {}
    (mapv (fn [{:keys [position kind status revision]}]
            (el/li {:key position}
              (el/code {:title revision} (subs revision 0 8))
              (el/span {} (case kind
                            :submit "Revision submitted"
                            :abandon "Assessment abandoned"
                            (titles status)))))
          history)))

(defn history [{:keys [cases position pending]} dispatch!]
  (el/div {:class "tasks-view intake-view"}
    (el/div {:class "tasks-header"} (el/h2 {} "Enquiry history"))
    (el/p {:class "intake-note"} (str "Intake journal · " position " events"))
    (when (empty? cases) (el/p {} "Submitted enquiries will appear here."))
    (mapv (fn [{:keys [case fields history] :as row}]
            (el/section {:key case :class "intake-history"}
              (el/button {:class "btn btn-ghost" :disabled (boolean pending)
                          :on-click (fn [_] (dispatch! [:inspect row]))}
                (or (:name fields) "Unnamed enquiry"))
              (events history))) cases)))

(defn- assessment [state selected dispatch!]
  (let [{:keys [status missing suggestion]} selected
        busy (boolean (:pending state))]
    (el/div {:class "intake-assessment"}
      (el/strong {} (if (q/dirty? state) "Unsaved changes" (titles status)))
      (cond
        (q/stale? state) (el/p {:role "alert"} "A newer revision is available. Review it before editing again.")
        (q/dirty? state) (el/p {} "Check changes before making a decision.")
        (:paused? selected) (el/p {} "Assessment paused. Ask the operator to check the room.")
        (= :pending status) (el/p {} "Assessment queued. This view updates automatically.")
        (= :clarify status)
        (el/p {} (str "Please provide "
                      (str/join ", " (map {:name "a name" :contact "an email or phone number"
                                          :summary "a reason for consultation"} missing)) "."))
        (= :review status)
        (el/div {}
          (el/p {} suggestion)
          (when (ui/allowed? state :decide)
           (el/div {:class "intake-actions"}
            (ui/action dispatch! "Approve for follow-up" [:send :approved (q/basis state)] busy)
            (ui/action dispatch! "Decline" [:send :rejected (q/basis state)] busy))))
        :else (el/p {} "Recorded locally. No message was sent.")))))

(defn view [{:keys [draft cases pending sending? error] :as state} dispatch!]
  (let [selected (q/selected state)
        readonly? (not (ui/allowed? state :assess))
        busy (boolean pending)]
    (el/div {:class "intake-view tasks-view"}
      (el/div {:class "tasks-header"}
        (el/h2 {} "Immigration intake")
        (el/div {:class "intake-actions"}
          (ui/action dispatch! "Refresh" [:refresh] false)
          (when-not readonly? (ui/action dispatch! "New enquiry" [:edit nil] busy))))
      (el/p {:class "intake-note"} "Local demonstration · Fictional enquiries only · No external delivery")
      (when error
        (el/p {:class "proposal-error" :role "alert"}
          (case error
            :storage "Local storage unavailable. No command sent."
            (:denied :conflict) "This command was refused. Refresh and review your access."
            :invalid "Check the enquiry fields and try again."
            :stale "The enquiry changed. Review the latest version."
            :paused "Assessment paused. Ask the operator to check the room."
            "The outcome is unknown. Retry the original submission to check its receipt.")))
      (when (and pending (not sending?))
        (el/div {:class "intake-actions"}
          (el/span {} (if-let [decision (:decision pending)]
                        (str (titles decision) " · revision " (:revision pending))
                        (str "Check enquiry · " (get-in pending [:fields :name]) " · " (:event pending))))
          (ui/action dispatch! "Retry submission" [:send :retry] false)))
      (el/div {:class "intake-grid"}
        (el/div {:class "intake-queue"}
          (el/h3 {} (str "Enquiries · " (count cases)))
          (if (seq cases)
            (mapv (fn [{:keys [case fields status] :as row}]
                    (el/button {:key case :class (str "intake-row" (when (= (:case selected) case) " selected"))
                                :disabled busy :on-click (fn [_] (dispatch! [:edit row]))}
                      (el/strong {} (or (:name fields) "Unnamed enquiry"))
                      (el/span {} (titles status)))) cases)
            (el/p {} "Checked enquiries appear here.")))
        (el/div {:class "intake-editor"}
          (el/h3 {} (if selected "Enquiry details" "New enquiry"))
          (field draft (or readonly? busy) dispatch! :name "Name")
          (field draft (or readonly? busy) dispatch! :contact "Email or phone")
          (field draft (or readonly? busy) dispatch! :summary "Reason for consultation")
          (el/div {:class "intake-actions"}
            (when-not readonly? (ui/action dispatch! (if selected "Check changes" "Check enquiry")
                    [:send :assess (q/basis state)] (or busy (not (q/dirty? state)) (q/stale? state))))
            (when selected (ui/action dispatch! (if (q/stale? state) "Use latest revision" "Undo edits")
                                   [:edit selected] busy)))
          (when selected (assessment state selected dispatch!))
          (when selected
            (el/details {:class "intake-history"}
              (el/summary {} "Enquiry history")
              (events (:history selected)))))))))
