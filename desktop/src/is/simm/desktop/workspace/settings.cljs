(ns is.simm.desktop.workspace.settings
  "Account preferences and the management scopes projected for this actor."
  (:require [clojure.string :as str]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.memory.git :as git]
            [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.ui.command-status :as command-status]
            [is.simm.desktop.workspace.navigation :as navigation]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- rename [dispatch! version waiting {:keys [id title]}]
  (el/form {:class "settings-rename" :key (str id "-" title)
            :on-submit (fn [event]
                         (.preventDefault event)
                         (let [next (str/trim (.get (js/FormData. (.-currentTarget event)) "title"))]
                           (when (and (not waiting) (seq next) (not= title next))
                             (dispatch! [:act {:op :rename-memory :memory id :title next :basis version}]))))}
    (el/input {:name "title" :aria-label (str "Memory name for " title)
               :ref (fn [^js node] (when node (set! (.-defaultValue node) title))) :required true :maxlength 80})
    (el/button {:type "submit" :disabled (boolean waiting)} "Rename")))

(defn- change-edge [dispatch! waiting {:keys [subject name basis] :as member} relation label consequence]
  (let [enabled (not (get member relation))]
    (el/button {:class "thread-action" :disabled (boolean (or waiting (and enabled (:frozen member))))
                :aria-label (str label " · " name)
                :on-click #(when (js/confirm (str label " · " name "?\n\n" consequence))
                             (dispatch! [:act {:op :membership :subject subject :relation (cljs.core/name relation)
                                               :enabled enabled :basis basis}]))}
      label)))

(defn access-list [members room? waiting dispatch!]
  (when (seq members)
    (el/div {:class "access-list"}
      (el/h3 {} (if room? "People and access" "Organization members"))
      (when (:frozen (first members)) (el/p {} "New membership grants are paused by the system operator."))
      (mapv
        (fn [{:keys [subject name organization direct team] :as member}]
          (let [change #(change-edge dispatch! waiting member %1 %2 %3)]
            (ui/row subject
              (el/div {}
                (el/strong {} name)
                (el/p {} (cond
                           (not organization) "Suspended"
                           (and team direct) "Direct and via Shared team"
                           team "Via Shared team"
                           direct "Direct access to Team room"
                           :else "No access to Team room")))
              (when organization
                (if room?
                  (change :direct (if direct "Remove direct access" "Grant direct access")
                          (cond (not direct) "Can read, post and propose changes in Team room."
                                team "Access remains via Shared team."
                                :else "Team room and its project Memory will close. Personal rooms stay open."))
                  (change :team (if team "Remove from Shared team" "Add to Shared team")
                          (cond (not team) "Shared team participates in Team room."
                                direct "Direct access to Team room remains."
                                :else "Access to Team room will end."))))
              (when-not room?
                (change :organization (if organization "Suspend account" "Restore account")
                        (if organization "Ends this person’s organization sessions, including personal rooms."
                            "Restores sign-in with the existing memberships."))))))
        members))))

(defn- panel [title status & body]
  (el/div {:class "tasks-view room-preferences"}
    (ui/heading title)
    status
    (ui/slots body)))

(defn memory [{:keys [directory owned version waiting] :as state} dispatch! pane]
  (let [base (assoc (layout/base pane) 2 0)
        paths (navigation/paths directory)
        targets (concat paths (map #(assoc % :pane (layout/attachment "owned" %)) owned))
        current (some #(when (= base (:pane %)) %) targets)
        rooms (filter #(= (:id current) (:id %)) paths)
        open! #(dispatch! [:layout :open %])]
    (when current
      (panel (str (:title current) " · Memory settings") (command-status/view state dispatch!)
        (el/button {:class "thread-action" :on-click #(open! base)} "Open Memory")
        (when (and (:room current) (not (:native? current)))
          (el/p {} (str (navigation/permission-label (:permission current)) " through " (:room-title current) ".")))
        (when (and version (:rename? current))
          (el/div {}
            (el/h3 {} "Memory name")
            (rename dispatch! version waiting current)
            (el/p {} "Renaming applies everywhere this Memory is attached. Links and permissions stay the same.")))
        (if (:git state)
          (git/panel state dispatch! pane current)
          (when (and (:rename? current) (not (:personal? current)))
            (el/details {}
              (el/summary {} "Git synchronization")
              (el/p {} (str "Ask the server operator to configure an upstream for Memory ID " (:id current) ".")))))
        (el/h3 {} "Attached rooms")
        (if (seq rooms)
          (mapv (fn [{:keys [room room-title] :as path}]
                  (let [tab (layout/pane :room room)]
                    (ui/row room
                      (el/button {:class "thread-action" :on-click #(open! tab)} room-title)
                      (el/span {} (navigation/access-label path))
                      (when (:manage-links? (navigation/room-info directory room))
                        (el/button {:class "thread-action" :on-click #(open! (layout/settings-tab tab))}
                          "Manage attachment"))))) rooms)
          (el/p {} "No attached rooms visible."))))))

(defn view [{:keys [personal memberships system theme waiting] :as state} dispatch! perspective]
  (case perspective
    :settings
    (panel "Personal settings" nil
      (el/div {:class "settings-row"}
        (el/span {} (:name personal))
        (el/element :select {:aria-label "Appearance"
                             :on-change #(dispatch! [:layout :appearance (keyword (.. % -target -value))])}
          (mapv (fn [[k label]]
                  (el/element :option {:key k :value (name k) :selected (= k theme)} label))
                [[:system "Use device theme"] [:light "Light"] [:dark "Dark"]]))))
    :organization
    (panel "Organization settings" (command-status/view state dispatch!)
      (if (seq memberships)
        (access-list memberships false waiting dispatch!)
        (el/p {} "No other organization members.")))
    :system
    (panel "System settings" (command-status/view state dispatch!)
      (when-let [{:keys [frozen basis]} (:grant-policy system)]
        (el/div {:class "settings-row"}
          (el/div {}
            (el/strong {} "New membership grants")
            (el/p {} "Pausing blocks new grants and account restorations. Current access and removals are unaffected."))
          (el/button {:disabled (boolean waiting)
                      :on-click #(when (js/confirm (if frozen "Resume membership grants?" "Pause membership grants?"))
                                   (dispatch! [:act {:op :grant-policy :basis basis :frozen (not frozen)}]))}
            (if frozen "Resume grants" "Pause grants"))))
      (when-let [{:keys [upstream commit digest]} (:template system)]
        (el/div {}
          (el/h3 {} "Template for new rooms")
          (el/p {} upstream)
          (el/code {:title (str "Manifest " digest)} commit)
          (el/p {} "Configured on the host. Existing projects keep their installed revision."))))))
