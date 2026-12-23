(ns is.simm.desktop.workspace.settings
  "Account preferences and the management scopes projected for this actor."
  (:require [clojure.string :as str]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.memory.git :as git]
            [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.ui.command-status :as command-status]
            [is.simm.desktop.workspace.navigation :as navigation]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- rename [dispatch! waiting op label {:keys [id title]}]
  (el/form {:class "settings-rename" :key (str id "-" title)
            :on-submit (fn [event]
                         (.preventDefault event)
                         (let [next (str/trim (.get (js/FormData. (.-currentTarget event)) "title"))]
                           (when (and (not waiting) (seq next) (not= title next))
                             (dispatch! [:act {:op op (if (= op :rename-room) :room :memory) id :title next}]))))}
    (el/input {:name "title" :aria-label (str label " for " title)
               :ref (fn [^js node] (when node (set! (.-defaultValue node) title))) :required true :maxlength 80})
    (el/button {:type "submit" :disabled (boolean waiting)} "Rename")))

(defn- act [dispatch! waiting label name warning command]
  (el/button {:key label :class "thread-action" :disabled (boolean waiting) :aria-label (str label " · " name)
              :on-click #(when (or (nil? warning) (js/confirm (str label " · " name "?\n\n" warning)))
                           (dispatch! [:act command]))}
    label))

(defn members
  "Who is in a room. Its owner decides, anyone else may leave."
  [{:keys [people me waiting]} {:keys [id title members manage-room? personal?]} dispatch!]
  (el/div {:class "access-list"}
    (el/h3 {} "People")
    (if personal?
      (el/p {} "Only you can read this room. Admins cannot, and neither it nor its Memory can be shared.")
      (el/div {}
        (el/p {} "Only the people listed here can read this room. Admins cannot, unless its owner adds them.")
        (mapv
          (fn [{:keys [actor name handle role]}]
            (let [owner? (= :owner role)
                  button (partial act dispatch! waiting)]
              (el/div {:key actor :class "settings-row"}
                (el/div {} (el/strong {} name) (el/p {} (str handle " · " (if owner? "Owner" "Member"))))
                (when (and manage-room? (not owner?))
                  (el/div {}
                    (button "Make owner" name "They will decide who is here, what is adopted and how agents take part. You stay as a member."
                            {:op :transfer :room id :person actor})
                    (button "Remove" name "They lose this room and everything reached through it at once."
                            {:op :remove-member :room id :person actor})))
                (when (and (= actor me) (not owner?))
                  (button "Leave" title "You lose this room and everything reached through it. Its owner can add you again."
                          {:op :remove-member :room id :person actor})))))
          members)
        (when manage-room?
          (let [here (set (map :actor members))
                others (remove (comp here :id) people)]
            (if (seq others)
              (el/form {:class "file-toolbar" :key (str (count members))
                        :on-submit (fn [e]
                                     (.preventDefault e)
                                     (let [person (.get (js/FormData. (.-currentTarget e)) "person")
                                           name (some #(when (= person (:id %)) (:name %)) others)]
                                       (when (and name (js/confirm (str "Add " name "?\n\nThey can read everything said here so far, "
                                                                        "and the attached Memories.")))
                                         (dispatch! [:act {:op :add-member :room id :person person}]))))}
                (el/element :select {:name "person" :aria-label "Person to add"}
                  (mapv (fn [{:keys [id name handle]}] (el/element :option {:key id :value id} (str name " · @" handle))) others))
                (el/button {:type "submit" :disabled (boolean waiting)} "Add to room"))
              (el/p {} "Everyone who has joined the organization is here."))))))))

(defn room [{:keys [waiting] :as state} {:keys [title manage-room? personal?] :as info} dispatch!]
  (el/div {:key "room"}
    (when (and manage-room? (not personal?))
      (el/div {}
        (el/h3 {} "Room name")
        (rename dispatch! waiting :rename-room "Room name" info)))
    (members state info dispatch!)))

(defn- invitation-link [people {:keys [person token]} dispatch!]
  (let [name (some #(when (= person (:id %)) (:name %)) people)
        link (str (.. js/window -location -origin) "/#join=" token)]
    (el/div {:key token :class "invitation" :role "status"}
      (el/strong {} (str "Send this link to " name))
      (el/p {} "It works once, for seven days, and is shown only now. Whoever opens it sets the password of this account.")
      (el/div {:class "file-toolbar"}
        (el/input {:aria-label "Invitation link" :readonly true :value link :on-focus #(.select (.-target %))})
        (el/button {:on-click #(.writeText (.-clipboard js/navigator) link)} "Copy")
        (el/button {:on-click #(dispatch! [:discard-invitation])} "Done")))))

(defn- account [me waiting dispatch! {:keys [id name handle email role status joined?]}]
  (let [admin? (= :admin role) active? (= :active status)
        button (partial act dispatch! waiting)]
    (el/div {:key id :class "settings-row"}
      (el/div {}
        (el/strong {} (str name (when (= id me) " (you)")))
        (el/p {} (str/join " · " (remove nil? [(str "@" handle) email (when admin? "Admin")
                                               (cond (not active?) "Suspended" (not joined?) "Not joined yet")]))))
      (when-not (= id me)
        (el/div {}
          (when (and active? (not joined?))
            (button "New invitation link" name "The previous link stops working." {:op :invite :person id}))
          (when active?
            (if admin?
              (button "Remove admin role" name nil {:op :set-role :person id :role "user"})
              (button "Make admin" name "Admins manage accounts. They cannot open rooms they are not in."
                      {:op :set-role :person id :role "admin"})))
          (if active?
            (button "Suspend" name "They are signed out at once and their running work stops. Nothing they own is deleted."
                    {:op :set-status :person id :status "suspended"})
            (button "Restore" name nil {:op :set-status :person id :status "active"})))))))

(defn- organization [{:keys [people me invitation waiting]} dispatch!]
  (el/div {:class "access-list"}
    (when invitation (invitation-link people invitation dispatch!))
    (mapv (partial account me waiting dispatch!) people)
    (el/h3 {} "Add a person")
    (el/form {:class "file-toolbar" :key (str "add-" (count people))
              :on-submit (fn [e]
                           (.preventDefault e)
                           (let [data (js/FormData. (.-currentTarget e))]
                             (dispatch! [:act {:op :add-person :name (str/trim (.get data "name"))
                                               :email (str/trim (.get data "email")) :role (.get data "role")}])))}
      (el/input {:name "name" :placeholder "Name" :aria-label "Person's name" :required true :maxlength 80})
      (el/input {:name "email" :type "email" :placeholder "Email" :aria-label "Person's email" :required true :maxlength 254})
      (el/element :select {:name "role" :aria-label "Role"}
        (el/element :option {:key "user" :value "user"} "User") (el/element :option {:key "admin" :value "admin"} "Admin"))
      (el/button {:type "submit" :disabled (boolean waiting)} "Create account"))
    (el/p {} "Everyone gets a private room with an assistant that nobody else can open, admins included.")))

(defn- password [reply dispatch!]
  (el/form {:class "settings-password" :key (str "password-" (:changed reply))
            :on-submit (fn [e]
                         (.preventDefault e)
                         (let [data (js/FormData. (.-currentTarget e))]
                           (dispatch! [:password {:current (.get data "current") :password (.get data "password")}])))}
    (el/h3 {} "Password")
    (el/input {:name "current" :type "password" :aria-label "Current password" :placeholder "Current password"
               :required true :autocomplete "current-password"})
    (el/input {:name "password" :type "password" :aria-label "New password" :placeholder "New password"
               :required true :minlength 10 :maxlength 200 :autocomplete "new-password"})
    (el/button {:type "submit"} "Change password")
    (when reply
      (el/p {:role "status"} (cond (:changed reply) "Password changed. Your other sessions are signed out."
                                   (= :login (:error reply)) "The current password is not right."
                                   (= :password (:error reply)) "Use at least 10 characters."
                                   (= :limit (:error reply)) "Too many attempts. Try again in 15 minutes."
                                   :else "The password was not changed. Try again.")))))

(defn- panel [title status & body]
  (el/div {:class "tasks-view room-preferences"}
    (ui/heading title)
    status
    (ui/slots body)))

(defn memory [{:keys [directory owned waiting] :as state} dispatch! pane]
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
        (when (:rename? current)
          (el/div {}
            (el/h3 {} "Memory name")
            (rename dispatch! waiting :rename-memory "Memory name" current)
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
                      (when (or (:rename? path) (:manage-room? (navigation/room-info directory room)))
                        (el/button {:class "thread-action" :on-click #(open! (layout/settings-tab tab))}
                          "Manage attachment"))))) rooms)
          (el/p {} "No attached rooms visible."))))))

(defn view [{:keys [personal system theme password-reply] :as state} dispatch! perspective]
  (case perspective
    :settings
    (panel "Personal settings" nil
      (el/div {:class "settings-row"}
        (el/span {} (str (:name personal) " · @" (:handle personal)))
        (el/element :select {:aria-label "Appearance"
                             :on-change #(dispatch! [:layout :appearance (keyword (.. % -target -value))])}
          (mapv (fn [[k label]]
                  (el/element :option {:key k :value (name k) :selected (= k theme)} label))
                [[:system "Use device theme"] [:light "Light"] [:dark "Dark"]])))
      (password password-reply dispatch!))
    :organization
    (panel "People" (command-status/view state dispatch!)
      (organization state dispatch!))
    :system
    (panel "System settings" (command-status/view state dispatch!)
      (when-let [{:keys [upstream commit digest]} (:template system)]
        (el/div {}
          (el/h3 {} "Template for new rooms")
          (el/p {} upstream)
          (el/code {:title (str "Manifest " digest)} commit)
          (el/p {} "Configured on the host. Existing projects keep their installed revision."))))))
