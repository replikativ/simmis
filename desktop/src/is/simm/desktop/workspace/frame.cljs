(ns is.simm.desktop.workspace.frame
  (:require [is.simm.desktop.chat.composer :as composer]
            [is.simm.desktop.chat.context :as context]
            [is.simm.desktop.chat.room-settings :as room-settings]
            [is.simm.desktop.chat.team :as team]
            [is.simm.desktop.memory.library :as library]
            [is.simm.desktop.review.pushed :as pushed]
            [is.simm.desktop.review.reviews :as reviews]
            [is.simm.desktop.ui.command-status :as command-status]
            [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.ui.icons :as icons]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.workspace.navigation :as navigation]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- review-change [{:keys [waiting] :as state} dispatch! id stale?]
  (when (ui/allowed? state :resolve)
    (let [act #(vector :act {:op :resolve :room (layout/room (:pane state)) :proposal id :decision %})]
      (el/div {:class "activity-links"}
        (ui/action dispatch! "Approve proposal" (act :approved) (or waiting stale?))
        (ui/action dispatch! "Reject proposal" (act :rejected) waiting)))))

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
      (el/h3 {} (str "Working notes · revision " basis))
      (el/p {:class "team-note"} page)
      (if shared?
        (el/p {:class "read-only"} "Working notes are read only in this room")
        (composer/view state dispatch! :propose))
      (when-not shared? (el/h3 {} (str "Proposed revisions · " (count pending))))
      (mapv (fn [{:keys [command actor text] from :basis}]
              (el/div {:class "team-item" :key command}
                (el/strong {} (str (people actor) " · from " from (when (not= from basis) " · superseded")))
                (el/p {:class "team-note"} text)
                (review-change state dispatch! command (not= from basis))))
            pending))))))

(defn- briefing [{:keys [briefing names workspace-reviews pushed-proposals pane offset]} dispatch!]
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
          (ui/open-tab dispatch! "Review proposals" :proposals)
          (let [n (+ (count reviews) (count (pushed/awaiting pushed-proposals)))]
            (when (pos? n) (el/span {} (str n " pending"))))))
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
            (and (= :room perspective) (not settings)) (sp/await (team/view state dispatch!))
            :else ((case perspective :room room-settings/view :memory memory
                   :feed briefing :inbox briefing)
             state dispatch!)))
        (when (and (:workspace state) context-pane?) (sp/await (el/component (context/view state dispatch!))))))))
