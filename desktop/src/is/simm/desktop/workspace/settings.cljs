(ns is.simm.desktop.workspace.settings
  "Account preferences and the management scopes projected for this actor."
  (:require [is.simm.desktop.workspace.mail :as mail]
            [clojure.string :as str]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.memory.git :as git]
            [is.simm.desktop.memory.transfer :as transfer]
            [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.ui.feedback :as feedback]
            [is.simm.desktop.ui.command-status :as command-status]
            [is.simm.desktop.workspace.navigation :as navigation]
            [is.simm.desktop.ui.routes :as routes]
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
                    (button "Make owner" name "They will decide who is here, which proposals are accepted and how agents take part. You stay as a member."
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

(declare dollars amount)

(defn- megabytes
  "A form for an amount of memory."
  [{:keys [label value waiting]} submit!]
  (el/form {:class "file-toolbar" :key (str label value)
            :on-submit (fn [e]
                         (.preventDefault e)
                         (let [n (js/parseInt (.get (js/FormData. (.-currentTarget e)) "megabytes"))]
                           (when-not (js/isNaN n) (submit! n))))}
    (el/input {:name "megabytes" :type "number" :step 1 :min 64 :max 1048576 :required true :aria-label (str label " in megabytes")
               :ref (fn [^js node] (when (and node value) (set! (.-defaultValue node) value)))})
    (el/button {:type "submit" :disabled (boolean waiting)} "Set limit")))

(defn- room-memory
  "How much of the server's memory agents may use here. Everyone shares the
   server, so admins decide."
  [{:keys [workspace waiting admin?]} {:keys [id]} dispatch!]
  (when admin?
    (let [part (fn [of title text]
                 (when-let [{:keys [held limit own?]} (get-in workspace [:memory-use of])]
                   (let [act {:op :set-room-memory :room id :of (if (= :programs of) "programs" "code")}]
                     (el/div {:key (name of) :class "room-limit"}
                       (el/h3 {} title)
                       (el/p {} (text held limit))
                       (megabytes {:label (str title " of this room") :value limit :waiting waiting}
                                  #(dispatch! [:act (assoc act :megabytes %)]))
                       (when own?
                         (el/button {:class "thread-action" :disabled (boolean waiting)
                                     :on-click #(dispatch! [:act act])} "Same as every room"))))))]
      (el/div {}
        (part :heap "Server memory"
              #(str "Code of agents uses " %1 " of " %2 " MB here. At the limit it is stopped until it lets go of data."))
        (part :programs "Memory of programs"
              #(str "Programs use " %1 " of " %2 " MB here. At the limit, those that need more are ended."))))))

(defn- each-room-memory [{:keys [room-memory program-memory waiting]} dispatch!]
  (el/div {}
    (el/h3 {} "Server memory of a room")
    (el/p {} (str "The code that agents run in a room may use " (if room-memory (str room-memory " MB") "a quarter") " of the server's memory. "
                  "You can set another limit in the settings of a room you are in."))
    (megabytes {:label "Server memory of each room" :value room-memory :waiting waiting}
               #(dispatch! [:act {:op :set-room-memory :megabytes %}]))
    (when room-memory
      (el/button {:class "thread-action" :disabled (boolean waiting)
                  :on-click #(dispatch! [:act {:op :set-room-memory}])} "Use a quarter"))
    (when program-memory
      (el/div {}
        (el/h3 {} "Memory of programs of a room")
        (el/p {} (str "The programs of a room may use " program-memory " MB together."))
        (megabytes {:label "Memory of programs of each room" :value program-memory :waiting waiting}
                   #(dispatch! [:act {:op :set-room-memory :of "programs" :megabytes %}]))))))

(defn- room-limit
  "What agents may spend here in a month. Only the owner's workspace has it."
  [{:keys [workspace waiting]} {:keys [id]} dispatch!]
  (when-let [{:keys [spent held limit]} (get-in workspace [:models :budget])]
    (el/div {:class "room-limit"}
      (el/h3 {} "Monthly limit")
      (el/p {} (str "Agents have used " (dollars spent) (when limit (str " of " (dollars limit))) " here this month."
                    (when (pos? held) (str " Up to " (dollars held) " is held while one works."))
                    (if limit " At the limit they stop until next month." " Only your credit limits them.")))
      (amount {:label "Monthly limit" :button "Set limit" :value limit :minimum 0 :waiting waiting}
              #(dispatch! [:act {:op :set-room-limit :room id :microdollars %}]))
      (when limit
        (el/button {:class "thread-action" :disabled (boolean waiting)
                    :on-click #(dispatch! [:act {:op :set-room-limit :room id}])} "No limit")))))

(def ^:private program-names {"python" "Python" "node" "Node.js" "clojure" "Clojure"})

(def ^:private reaches
  {"off" "Nothing" "packages" "Packages from PyPI, npm, Maven Central and Clojars" "sites" "Packages, and sites that you name" "any" "Any public site"})

(defn- room-network
  "What the programs of a room reach outside. It holds at once."
  [{:keys [waiting] {:keys [networks]} :programs} {:keys [id] {:keys [reach sites]} :network} dispatch!]
  (let [reach (if (some #{reach} networks) reach "packages")
        choose! #(dispatch! [:act (merge {:op :set-network :room id} %)])]
    (el/div {}
      (el/h3 {} "What programs reach")
      (mapv (fn [r]
              (el/label {:key (str r (= r reach)) :class "settings-check"}
                (el/input {:type "radio" :name "reach" :checked (= r reach) :disabled (boolean waiting) :on-change #(choose! {:reach r})})
                (reaches r)))
            networks)
      (when (= "sites" reach)
        (el/form {:class "file-toolbar" :key (str/join " " sites)
                  :on-submit (fn [e]
                               (.preventDefault e)
                               (choose! {:reach "sites" :sites (into [] (comp (remove str/blank?) (distinct))
                                                                     (str/split (str/lower-case (.get (js/FormData. (.-currentTarget e)) "sites")) #"[\s,]+"))}))}
          (el/input {:name "sites" :aria-label "Sites that programs reach" :placeholder "api.example.com, *.example.org" :maxlength 4000
                     :ref (fn [^js node] (when node (set! (.-defaultValue node) (str/join ", " sites))))})
          (el/button {:type "submit" :disabled (boolean waiting)} "Set sites")))
      (when (#{"sites" "any"} reach)
        (el/p {} "Programs can send what they read here to these sites, and what they send stays sent, also when you reject a proposal.")))))

(defn- room-programs
  "What agents may run here. Only its owner sees it."
  [{:keys [waiting] {:keys [images allowed? networks]} :programs :as state} {:keys [id programs image] :as info} dispatch!]
  (when (seq images)
    (el/div {:class "room-programs"}
      (el/h3 {} "Programs")
      (if allowed?
        (el/div {}
          (el/p {} "Agents can run these on the files of a Memory, for example its tests.")
          (when (or (next images) (not= image (:id (first images))))
            (el/div {}
              (mapv (fn [{:keys [title description] there :programs other :id}]
                      (el/label {:key (str other (= other image)) :class "settings-check"}
                        (el/input {:type "radio" :name "image" :checked (= other image) :disabled (boolean waiting)
                                   :on-change #(dispatch! [:act {:op :set-programs :room id :image other :programs (filterv (set there) programs)}])})
                        (str title (when (seq description) (str ": " description)))))
                    images)
              (el/p {} "Another choice ends the programs that run in this room.")))
          (mapv (fn [kit]
                  (let [on? (boolean (some #{kit} programs))]
                    (el/label {:key (str kit on?) :class "settings-check"}
                      (el/input {:type "checkbox" :checked on? :disabled (boolean waiting)
                                 :on-change #(dispatch! [:act {:op :set-programs :room id
                                                               :programs (vec (if on? (remove #{kit} programs) (conj (vec programs) kit)))}])})
                      (program-names kit kit))))
                (some #(when (= image (:id %)) (:programs %)) images))
          (when (and (seq programs) (seq networks)) (room-network state info dispatch!)))
        (el/p {} "Agents cannot run programs. An admin can allow it under People.")))))

(defn- company-programs [{:keys [waiting] {:keys [images allowed? any-site?]} :programs} dispatch!]
  (let [offered (into [] (comp (mapcat :programs) (distinct)) images)
        names (str/join ", " (map program-names offered))]
    (el/div {}
      (el/h3 {} "Programs")
      (cond
        (empty? offered)
        (el/p {} "This server cannot run Python or Node.js for agents. It needs one of them, and gVisor.")
        allowed?
        (el/div {:key "allowed"}
          (el/p {} (str "Owners can let the agents of a room run programs: " names "."))
          (el/label {:key (str "any" any-site?) :class "settings-check"}
            (el/input {:type "checkbox" :checked (boolean any-site?) :disabled (boolean waiting)
                       :on-change #(dispatch! [:act {:op :allow-programs :enabled true :any_site (not any-site?)}])})
            "Owners can let programs reach any public site")
          (act dispatch! waiting "Stop programs" "all rooms" "No agent can run a program from then on. The choice of each room is kept."
               {:op :allow-programs :enabled false}))
        :else
        (el/div {:key "off"}
          (el/p {} (str "Agents cannot run programs. If you allow it, each owner can choose from " names " for their rooms."))
          (act dispatch! waiting "Allow programs" "all rooms"
               "Programs run on this server in sandboxes, apart from its files and keys. Owners choose what they reach outside."
               {:op :allow-programs :enabled true}))))))

(defn room [{:keys [waiting] :as state} {:keys [title manage-room? personal?] :as info} dispatch!]
  (el/div {:key "room"}
    (when (and manage-room? (not personal?))
      (el/div {}
        (el/h3 {} "Room name")
        (rename dispatch! waiting :rename-room "Room name" info)))
    (when manage-room? (room-limit state info dispatch!))
    (when manage-room? (room-programs state info dispatch!))
    (room-memory state info dispatch!)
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

(defn- dollars [microdollars]
  (if (< 0 microdollars 5000)
    "less than $0.01"
    (str "$" (.toFixed (/ microdollars 1000000) 2))))

(defn- amount
  "A form for one amount in dollars. `submit!` gets it in microdollars."
  [{:keys [label button value minimum waiting now]} submit!]
  (el/form {:class "file-toolbar" :key (str label value now)
            :on-submit (fn [e]
                         (.preventDefault e)
                         (let [n (js/parseFloat (.get (js/FormData. (.-currentTarget e)) "amount"))]
                           (when-not (js/isNaN n) (submit! (js/Math.round (* 1000000 n))))))}
    (el/input {:name "amount" :type "number" :step "0.01" :min minimum :max 1000000 :required true :aria-label (str label " in US dollars")
               :ref (fn [^js node] (when (and node value) (set! (.-defaultValue node) (/ value 1000000))))})
    (el/button {:type "submit" :disabled (boolean waiting)} button)))

(defn- company-credit [{:keys [company allowance]} waiting dispatch!]
  (el/div {}
    (el/h3 {} "Credit for agents")
    (el/p {} (el/strong {} (str (dollars company) " left")) " for everyone together. Model calls are charged at the provider's list price.")
    (amount {:label "Credit to add" :button "Add credit" :now company :waiting waiting}
            (fn [n]
              (when (and (not= 0 n)
                         (or (pos? n) (js/confirm (str "Take away " (dollars (- n)) " of unused credit?"))))
                (dispatch! [:act {:op :change-credit :microdollars n}]))))
    (el/p {} (str "Each person may spend " (dollars allowance) " of it per month, unless you set another amount for them. What they do not use is not carried over."))
    (amount {:label "Allowance per month" :button "Set for everyone" :value allowance :minimum 0 :waiting waiting}
            #(dispatch! [:act {:op :set-allowance :microdollars %}]))))

(defn- short-number [x]
  (if (< x 0.01) "under 0.01" (.toLocaleString x js/undefined #js {:maximumSignificantDigits 2})))

(defn- used-text
  "What was used of the server, in units that people know."
  [{:keys [cpu memory disk sent received]}]
  (let [gigabytes #(/ % 1073741824) hours (/ cpu 3600000000) traffic (+ sent received)]
    (str/join " · "
      (remove nil? [(if (< hours 1) (str (short-number (* 60 hours)) " min processor") (str (short-number hours) " h processor"))
                    (str (short-number (/ (gigabytes memory) 3600)) " GB-hours memory")
                    (when (pos? disk) (str (short-number (/ (gigabytes disk) 86400)) " GB-days disk"))
                    (when (pos? traffic) (str (short-number (/ traffic 1048576)) " MB network"))]))))

(defn- ran? [usage] (some #(pos? (get usage % 0)) [:cpu :memory :disk :sent :received]))

(defn- allowance [{:keys [id name credit usage]} waiting dispatch!]
  (let [{:keys [allowance used own-limit?]} credit]
    (el/details {:key (str "allowance-" id)}
      (el/summary {} (str (dollars used) " of " (dollars allowance) " used this month"))
      (when (ran? usage) (el/p {} (str "Programs in their rooms: " (used-text usage))))
      (amount {:label (str "Allowance of " name) :button "Set allowance" :value allowance :minimum 0 :waiting waiting}
              #(dispatch! [:act {:op :set-allowance :person id :microdollars %}]))
      (when own-limit?
        (act dispatch! waiting "Same as everyone" name nil {:op :set-allowance :person id})))))

(defn- account [me reset-reply waiting dispatch! {:keys [id name handle email role status joined?] :as person}]
  (let [admin? (= :admin role) active? (= :active status)
        button (partial act dispatch! waiting)]
    (el/div {:key id :class "settings-row"}
      (el/div {}
        (el/strong {} (str name (when (= id me) " (you)")))
        (el/p {} (str/join " · " (remove nil? [(str "@" handle) email (when admin? "Admin")
                                               (cond (not active?) "Suspended" (not joined?) "Not joined yet")])))
        (allowance person waiting dispatch!)
        (when (= id (:person reset-reply))
          (el/p {:role "status"}
            (cond (= :mail (:to reset-reply)) (str "A link to choose a new password is on its way to " email ". It works for one hour.")
                  (= :server (:to reset-reply)) "This server cannot send mail. Whoever runs it now has a link for them, which works for one hour."
                  (= :limit (:error reset-reply)) "They were sent several links in the last hour. Try again later."
                  :else "The link was not sent. Try again."))))
      (when-not (= id me)
        (el/div {}
          (when (and active? (not joined?))
            (button "New invitation link" name "The previous link stops working." {:op :invite :person id}))
          (when (and active? joined?)
            (el/button {:key "reset" :class "thread-action" :aria-label (str "Send password link · " name)
                        :on-click #(when (js/confirm (str "Send " name " a link to choose a new password?\n\nIt goes to " email ". You will not see it. Their password stays as it is until they use it."))
                                     (dispatch! [:reset-link id]))}
              "Send password link"))
          (when active?
            (if admin?
              (button "Remove admin role" name nil {:op :set-role :person id :role "user"})
              (button "Make admin" name "Admins manage accounts. They cannot open rooms they are not in."
                      {:op :set-role :person id :role "admin"})))
          (if active?
            (button "Suspend" name "They are signed out at once and their running work stops. Nothing they own is deleted."
                    {:op :set-status :person id :status "suspended"})
            (button "Restore" name nil {:op :set-status :person id :status "active"})))))))

(defn- default-model [{:keys [routes room-model catalog waiting]} dispatch!]
  (el/div {}
    (el/h3 {} "Model for new rooms")
    (el/element :select
      {:key (str "default-model-" room-model) :aria-label "Model for new rooms" :disabled (boolean waiting)
       :on-change (fn [e]
                    (let [route (.. e -target -value)]
                      (set! (.. e -target -value) (or room-model "off"))
                      (when (or (#{"off" "rehearsal"} route)
                                (js/confirm (str "Start new rooms with " (routes/label catalog route) "?\n\n"
                                                 "This includes the private room of everyone you add. Agents can send what they read to the provider "
                                                 "without asking first, paid by the owner's credit. Owners can change it in their room.")))
                        (dispatch! [:act {:op :set-default-model :route route}]))))}
      (mapv (fn [route]
              (el/element :option {:key route :value route :selected (= route (or room-model "off"))}
                (cond (= "off" route) "Off" (some #{route} routes) (routes/option-label catalog route)
                      :else (str (routes/label catalog route) " · unavailable"))))
            (distinct (concat ["off"] routes (when room-model [room-model])))))
    (when-let [note (routes/pricing catalog room-model)] (el/p {} note))
    (el/p {} "Rooms that exist keep their model. In a room without one, agents cannot answer until its owner chooses.")))

(defn- erasures
  "What people asked to erase for good."
  [{:keys [erasures waiting]} dispatch!]
  (when-let [open (seq (remove #(= :refused (:status %)) erasures))]
    (let [decide! (fn [{:keys [id]} decision] (dispatch! [:act {:op :decide-erasure :erasure id :decision decision}]))]
      (el/section {:aria-label "Files to erase for good"}
        (el/h3 {} "Files to erase for good")
        (el/p {} "Erasing cannot be undone and reaches every version of the file, but not your backups.")
        (mapv (fn [{:keys [id by path size title at status] :as row}]
                (ui/row id
                  (el/div {} (el/strong {} path)
                    (el/p {} (str (max 1 (js/Math.round (/ size 1048576))) " MB in " title " · asked by " by " on " (.toLocaleDateString (js/Date. at)))))
                  (el/span {:class "file-toolbar"}
                    (el/button {:class "desk-action" :disabled (boolean waiting) :aria-label (str "Erase " path " for good")
                                :on-click #(when (js/confirm (str "Erase " path " for good? This cannot be undone.")) (decide! row "approved"))}
                      (if (= :approved status) "Erase again" "Erase for good"))
                    (when (= :asked status)
                      (el/button {:class "desk-action" :disabled (boolean waiting) :aria-label (str "Keep " path)
                                  :on-click #(decide! row "refused")} "Keep")))))
              open)))))

(defn- organization [{:keys [people me invitation reset-reply waiting credit] :as state} dispatch!]
  (el/div {:class "access-list"}
    (when invitation (invitation-link people invitation dispatch!))
    (erasures state dispatch!)
    (mapv (partial account me reset-reply waiting dispatch!) people)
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
    (el/p {} "Everyone gets a private room with an assistant that nobody else can open, admins included.")
    (default-model state dispatch!)
    (company-programs state dispatch!)
    (each-room-memory state dispatch!)
    (company-credit credit waiting dispatch!)))

(defn- my-credit [{:keys [allowance used own available held rooms]}]
  (el/div {}
    (el/h3 {} "Credit for agents")
    (el/p {} (el/strong {} (str (dollars available) " left")) " for agents in the rooms you own.")
    (el/div {}
      (el/p {} (str (dollars used) " of " (dollars allowance) " allowance used this month"))
      (el/p {:hidden (zero? own)} (str (dollars own) " of your own, used after the allowance. It does not expire."))
      (el/p {:hidden (zero? held)} (str (dollars held) " held while agents work. What they do not use comes back.")))
    (when (seq rooms)
      (el/details {}
        (el/summary {} "Spent this month by room")
        (mapv (fn [{:keys [room title spent]}]
                (el/div {:key room :class "settings-row"}
                  (el/span {} (or title "A room you are no longer in"))
                  (el/span {} (dollars spent))))
              rooms)))
    (el/p {} "Admins see how much of your allowance you used, not in which rooms.")))

(defn- my-usage
  "What programs in the rooms of this person used. Nothing is charged for it."
  [rooms]
  (when-let [rooms (seq (filter ran? rooms))]
    (el/details {}
      (el/summary {} "What programs used this month by room")
      (mapv (fn [{:keys [room title] :as used}]
              (el/div {:key room :class "settings-row"}
                (el/span {} (or title "A room you are no longer in"))
                (el/span {} (used-text used))))
            rooms)
      (el/p {} "This costs no credit. Admins see the total of your rooms, not which ones."))))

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

(defn- access-tokens
  "What lets Git act as this person."
  [{:keys [personal access-token waiting]} dispatch!]
  (let [tokens (:tokens personal)]
    (el/div {:class "access-list"}
      (el/h3 {} "Access tokens")
      (el/p {} "A token lets Git on your computer act as you: clone the Memories you can read and push branches to them. Each Memory shows its address in its settings.")
      (when access-token
        (el/div {:key access-token :class "invitation" :role "status"}
          (el/strong {} "Copy your new token")
          (el/p {} "It is shown only now. Git asks for a user name, which can be anything, and for a password, which is this token.")
          (el/div {:class "file-toolbar"}
            (el/input {:aria-label "Access token" :readonly true :value access-token :on-focus #(.select (.-target %))})
            (el/button {:on-click #(.writeText (.-clipboard js/navigator) access-token)} "Copy")
            (el/button {:on-click #(dispatch! [:discard-token])} "Done"))))
      (mapv (fn [{:keys [id name until]}]
              (el/div {:key id :class "settings-row"}
                (el/div {} (el/strong {} name) (el/p {} (str "Until " (.toLocaleDateString (js/Date. until)))))
                (act dispatch! waiting "Revoke" name "Whatever uses it loses access at once." {:op :revoke-token :token id})))
            tokens)
      (el/form {:class "file-toolbar" :key (str "token-" (count tokens))
                :on-submit (fn [e]
                             (.preventDefault e)
                             (let [data (js/FormData. (.-currentTarget e))
                                   name (str/trim (.get data "name"))]
                               (when (seq name)
                                 (dispatch! [:act {:op :create-token :name name :days (js/parseInt (.get data "days"))} :settings]))))}
        (el/input {:name "name" :placeholder "Such as: my laptop" :aria-label "Name of the token" :required true :maxlength 80})
        (el/element :select {:name "days" :aria-label "Valid for"}
          (mapv (fn [[days label]] (el/element :option {:key (str days) :value (str days) :selected (= 90 days)} label))
                [[30 "30 days"] [90 "90 days"] [365 "A year"]]))
        (el/button {:type "submit" :disabled (boolean waiting)} "Create token")))))

(defn confirm-password [& [label]]
  (el/input {:name "confirm" :type "password" :autocomplete "current-password"
             :required true :maxlength 200 :aria-label (or label "Confirm your Simmis password")
             :placeholder "Simmis password"}))

(defn confirmation [event data]
  (let [form (.-currentTarget event)
        input (.namedItem (.-elements form) "confirm")]
    (if input
      (let [password (.-value input)]
        (set! (.-value input) "")
        (assoc data :confirm password))
      data)))

(defn- add-account [{:keys [id label description password? permission]} accounts reply dispatch!]
  (let [result (when (= id (:selection reply)) reply)]
    (el/div {:key id :class "connection-permission"}
      (el/strong {} label)
      (el/p {} description)
      (el/form {:class "settings-rename"
                :on-submit (fn [event]
                             (.preventDefault event)
                             (let [fields (js/FormData. (.-currentTarget event))]
                               (dispatch! [:external-account
                                           (confirmation event {:action :connect :id id
                                                                :address (str/trim (.get fields "address"))})])))}
        (el/input {:name "address" :type "email" :required true :maxlength 254
                   :aria-label (str label " account email") :placeholder "Primary email address"})
        (when password? (confirm-password))
        (el/button {:type "submit" :disabled (boolean (:pending reply))} (str "Add " label " account")))
      (when (:pending result) (el/p {:role "status"} (if password? "Confirming…" "Check your paired terminal.")))
      (when (:error result) (el/p {:role "alert"} (if (= :login (:error result)) "Check your Simmis password."
                                                    "Could not start sign-in. Check the address and existing accounts.")))
      (when (and (:url result) (not-any? #(and (= label (:label %)) (= permission (:permission %)) (= (:address result) (:address %))) accounts))
        (el/a {:href (:url result) :target "_blank" :rel "noopener noreferrer"}
          (str "Continue to " label " as " (:address result)))))))

(defn- file-picker [{:keys [id revision] :as account} reply dispatch!]
  (let [{:keys [page folders path more? pending error changed]}
        (when (and (= id (:selection reply)) (= revision (:grant reply))) reply)
        send! #(dispatch! [:file-mirror (merge (select-keys account [:id :revision]) %)])
        visit! #(send! {:action :browse :page page :step %})]
    (el/div {}
      (when-not page
        (el/button {:class "mirror-primary" :disabled (boolean (:pending reply)) :on-click #(send! {:action :browse})}
          "Choose a drive or folder"))
      (when pending (el/span {:role "status"} "Checking your selection…"))
      (when changed (el/p {:role "status"} "Mirror saved. Refresh it below to see its files."))
      (when error (el/p {:role "alert"} "Could not use that selection. Check existing mirrors or choose again."))
      (when page
        (el/div {:class "mirror-picker" :key page}
          (el/div {:class "settings-row"}
            (el/strong {} (if (seq path) (str/join " / " path) "Drives"))
            (el/div {}
              (when (seq path) (el/button {:on-click #(visit! :back)} "Up one level"))
              (el/button {:on-click #(dispatch! [:close-picker])} "Close")))
          (when (seq path)
            (el/form {:class "settings-rename"
                      :on-submit (fn [event]
                                   (.preventDefault event)
                                   (let [fields (js/FormData. (.-currentTarget event))]
                                     (send! {:action :save :page page :label (str/trim (.get fields "label"))})))}
              (el/label {} "Mirror name"
                (el/input {:name "label" :aria-label "Mirror name" :maxlength 80 :required true
                           :value (subs (peek path) 0 (min 80 (count (peek path))))}))
              (el/button {:type "submit"} "Save private mirror")))
          (el/p {} (if (seq path)
                     "Save this location including its subfolders, or open a folder below. Saving downloads no files."
                     "Open a drive to choose the whole drive or a folder. Only folder names are listed."))
          (el/div {:class "mirror-choices"}
            (mapv (fn [index title]
                    (el/button {:key (str index) :on-click #(visit! index)} title))
                  (range (count folders)) folders))
          (when more? (el/button {:on-click #(visit! :more)} "Show next page")))))))

(defn- external-accounts [accounts reply mirror-reply dispatch!]
  (el/section {:class "connections"}
    (el/strong {} "External accounts")
    (el/p {:class "connection-note"} "Each permission stays active after sign-out. Connecting an account alone never syncs or shares files.")
    (mapv (fn [{:keys [id label address description revision] :as account}]
            (let [result (when (= id (:selection reply)) reply)
                  change! (fn [action]
                            (when (or (not= :remove action)
                                      (js/confirm (str "Disconnect " label " · " address "?\n" description
                                                       (when (:picker? account)
                                                         "\nThis removes every mirror on this permission. Encrypted history stays on the host."))))
                              (dispatch! [:external-account (assoc (select-keys account [:id :revision]) :action action)])))
                  button (fn [action text]
                           (el/button {:class "thread-action" :disabled (boolean (:pending reply))
                                       :on-click #(change! action)} text))]
              (el/div {:key id :class "connection-permission" :role "group"
                       :aria-label (str label " · " address " · " description)}
                (el/strong {} (str label " · " address))
                (el/p {} description)
                (if revision
                  (el/div {}
                    (when (:picker? account) (file-picker account mirror-reply dispatch!))
                    (el/div {:class "connection-actions"}
                      (button :check "Check connection")
                      (button :remove "Disconnect here"))
                    (when (= revision (:checked result)) (el/span {:role "status"} "Connection verified.")))
                  (el/div {}
                    (when (:url result)
                      (el/a {:href (:url result) :target "_blank" :rel "noopener noreferrer"}
                        (str "Continue to " label)))
                    (button :connect (if (:url result) "Restart sign-in" "Connect"))))
                (when (:pending result)
                  (el/p {:role "status"} (if revision "Checking settings…" "Check your paired terminal.")))
                (when (:error result)
                  (el/p {:role "alert"} "Could not confirm this permission. Check the account or reconnect.")))))
          (remove :add? accounts))
    (when-let [offers (seq (filter :add? accounts))]
      (let [choices (el/div {}
                      (el/p {:class "connection-note"}
                        (if (some :password? offers)
                          "Confirm each permission with your Simmis password, then sign in with the provider."
                          "Confirm each permission on your paired terminal, then sign in with the provider."))
                      (mapv #(add-account % accounts reply dispatch!) offers))]
        (if (some :revision accounts)
          (el/element :details {}
            (el/element :summary {} "Add account or permission")
            choices)
          choices)))
    (el/p {:class "connection-note"} "Disconnecting stops use here. To revoke access at the provider, use its account settings.")))

(defn- share-version [rooms item {:keys [head review display files shared]} send!]
  (cond
    shared (el/p {:role "status"} "Shared. Open the room’s Settings to read or withdraw this version.")
    review
    (el/div {}
      (el/strong {} (str "Share “" (:label display) "” with " (:room display) "?"))
      (el/p {} (str "Readers can copy the previews. This approval covers only these files and readers. "
                    "It ends on a change of version or membership, withdrawal or host restart."))
      (el/p {} (str/join ", " (map #(str (:name %) " · @" (:handle %)) (:readers display))))
      (mapv (fn [idx {:keys [folders name]}]
              (el/div {:key idx} (str/join " / " (conj folders name))))
            (range) (:files display))
      (el/form {:class "settings-rename"
                :on-submit (fn [event]
                             (.preventDefault event)
                             (send! (confirmation event {:action :share :review review})))}
        (when (:password? item) (confirm-password))
        (el/button {:type "submit"} "Share this version")
        (el/button {:type "button" :on-click #(send! {:action :close-review})} "Cancel sharing")))
    (and head (seq rooms) (some (complement :skipped) files))
    (el/form {:class "settings-rename"
              :on-submit (fn [event]
                           (.preventDefault event)
                           (send! {:action :review-share :head head
                                   :room (.get (js/FormData. (.-currentTarget event)) "room")}))}
      (el/element :select {:name "room" :aria-label "Room for this version"}
        (mapv (fn [{:keys [id title]}] (el/element :option {:key id :value id} title)) rooms))
      (el/button {:type "submit"} "Review room access"))))

(defn- mirror-schedule [{:keys [schedule password?]} send!]
  (cond
    (:unavailable? schedule)
    (el/p {:role "status"} "Schedule storage unavailable. Refreshes paused until the host can read approvals.")
    schedule
    (let [{:keys [until approval failed? last-success next storage-error?]} schedule]
      (el/div {}
        (el/p {} (str "Scheduled checks until " (.toLocaleString (js/Date. until))
                      (if (< next until)
                        (str ". Next check due " (.toLocaleString (js/Date. next)))
                        ". No further periodic checks due")
                      (when storage-error? ". Could not save schedule progress. Will retry.")
                      (when last-success (str ". Last refreshed " (.toLocaleString (js/Date. last-success))))
                      (when failed? ". Last attempt failed. Will retry.")))
        (el/button {:on-click #(send! {:action :schedule :stop approval})} "Stop scheduled refresh")))
    :else
    (el/element :details {}
      (el/element :summary {} "Schedule private refreshes")
      (el/p {} "Check every 15 minutes for seven days, even after sign-out or restart. When configured, Dropbox notifications can trigger earlier checks. New versions stay private and end any room access to earlier versions.")
      (el/form {:class "settings-rename"
                :on-submit (fn [event]
                             (.preventDefault event)
                             (send! (confirmation event {:action :schedule})))}
        (when password? (confirm-password))
        (el/button {:type "submit"} "Start scheduled refresh")))))

(defn- publication-label [state]
  (case state
    :synced "Synced"
    :conflict "Conflict"
    :awaiting-upload "Awaiting upload"
    :unverified "Sync unverified"
    nil))

(defn- mirror-proposal [{:keys [password? publish?]}
                        {:keys [head editable text proposal change-id exported publication]} send!]
  (cond
    publication
    (el/p {:role "status"}
      (case publication
        :awaiting-upload "Merged locally. Open the file marked Awaiting upload to download your version. Refresh if the list is missing."
        :synced "Merged and synced. The provider returned the accepted file."
        :conflict "Merged locally. The provider file changed or refused the update. Check the current file before proposing again."
        "Merged locally. Sync unverified. Refresh to check before making another proposal."))
    exported
    (el/div {}
      (el/p {:role "status"} "Proposal approved for download. The cloud file is unchanged.")
      (el/a {:download "file-proposal.json"
             :href (str "data:application/json;charset=utf-8," (js/encodeURIComponent exported))}
        "Download reviewed proposal"))
    proposal
    (let [[decision label] (case (:action proposal)
                             "file-merge-v1" [:merge-proposal "Merge and sync"]
                             "file-manual-v1" [:merge-manual "Merge for manual upload"]
                             "file-proposal-v1" [:export-proposal "Approve for download"])]
      (el/div {:class "mirror-review"}
        (el/strong {} (str "Review replacement for " (str/join " / " (:path proposal))))
        (el/p {} (str "File ID " (:file proposal) " · Source revision " (:version proposal)))
        (when-let [drive (get-in proposal [:location :drive])]
          (el/p {} (str "Drive ID " drive)))
        (when-let [{:keys [title memory path revision]} (:source proposal)]
          (el/p {} (str "From " title " (" memory ") · " path " · " revision)))
        (if-let [filename (:filename proposal)]
          (el/div {}
            (el/p {} (str "Replacement · " filename " · The destination keeps its name."))
            (mapv (fn [[label {:keys [bytes sha256]}]]
                    (el/p {:key label :style {:overflow-wrap "anywhere"}}
                      (str label " · " bytes " bytes · SHA-256 " sha256)))
                  [["Current" (:before proposal)] ["Proposed" (:after proposal)]]))
          (el/div {:class "mirror-comparison"}
            (el/div {} (el/strong {} "Current text") (el/pre {} (:before proposal)))
            (el/div {} (el/strong {} "Proposed text") (el/pre {} (:after proposal)))))
        (el/p {} (case decision
                   :merge-manual
                   "Merge into this private mirror and end previous room sharing. You upload the file yourself. Simmis checks it on refresh."
                   :merge-proposal
                   (str "Merge into this private mirror, end previous room sharing, replace the file at "
                        (name (:provider proposal)) " for " (:address proposal) " and refresh the mirror.")
                   "Approval lets you download the proposal for one minute. The download includes the account, file identity and proposed text. Nothing is sent to the provider."))
        (el/form {:class "settings-rename"
                  :on-submit (fn [event]
                               (.preventDefault event)
                               (send! (confirmation event {:action decision :change-id change-id})))}
          (when password? (confirm-password))
          (el/button {:class "mirror-primary" :type "submit"} label)
          (el/button {:type "button" :on-click #(send! {:head head :file (:file proposal)})}
            "Back to file"))))
    editable
    (el/element :details {}
      (el/element :summary {} "Propose a text change")
      (el/p {} "Private draft. Review within one minute. Leaving this view clears unsaved text.")
      (el/form {:autocomplete "off"
                :on-submit (fn [event]
                             (.preventDefault event)
                             (send! (cond-> {:action :propose :head head :file (:id editable)
                                             :text (.get (js/FormData. (.-currentTarget event)) "replacement")}
                                      (= "merge" (some-> event .-submitter .-value))
                                      (assoc (if publish? :publish? :manual?) true))))}
        (el/label {} "Proposed text"
          (el/textarea {:name "replacement" :required true :rows 6 :maxlength 8192 :spellcheck "false"
                        :ref (fn [^js node] (when node (set! (.-defaultValue node) text)))}))
        (el/button {:type "submit" :value "merge"} (if publish? "Review for sync" "Review for manual upload"))
        (el/button {:type "submit" :value "download"} "Review for download")))))

(defn- mirror-memory [item memories request filename send!]
  (when (seq memories)
    (el/element :details {}
      (el/element :summary {} "Work in a Memory")
      (el/p {} "A draft keeps an independent copy. It survives disconnect and can be shared later. Accepting it changes only the Memory.")
      (el/form {:on-submit
                (fn [event]
                  (.preventDefault event)
                  (let [fields (js/FormData. (.-currentTarget event))
                        target (assoc request :memory (.get fields "memory") :path (.get fields "path"))]
                    (if (= "publish" (some-> event .-submitter .-value))
                      (send! (assoc target :action :propose (if (:publish? item) :publish? :manual?) true))
                      (send! (confirmation event (assoc target :action :copy-draft))))))}
        (el/label {} "Private Memory"
          (el/element :select {:name "memory" :aria-label "Private Memory" :required true}
            (let [counts (frequencies (map :title memories))]
              (mapv (fn [{:keys [title id]}]
                      (el/element :option {:key id :value id}
                        (if (> (counts title) 1) (str title " · " id) title)))
                    memories))))
        (el/label {} "File path in Memory"
          (el/input {:name "path" :required true :maxlength 512
                     :ref (fn [^js node] (when node (set! (.-defaultValue node) filename)))}))
        (when (:password? item) (confirm-password))
        (el/button {:type "submit"} "Copy to new draft")
        (el/button {:type "submit" :value "publish" :formnovalidate true}
          (if (:publish? item) "Review accepted file for sync" "Review accepted file for manual upload"))))))

(defn- mirror-file [item memories {:keys [original head attempt local-size accepted-text] :as result} send!]
  (when original
    (let [request {:head head :file (:id original)}
          decide #(send! (merge request {:attempt attempt} %))]
      (el/div {:class "mirror-file"}
        (el/strong {} (str (str/join " / " (:path original)) " · " (:size result) " bytes"))
        (el/p {} (str "File ID " (:id original) " · Current revision " (:version original)))
        (when attempt
          (el/p {:class "mirror-notice" :role "status"}
            (case (:local-state result)
              :awaiting-upload "Awaiting upload. Download the local version. Check for newer edits before updating the original file, then refresh to verify."
              :conflict "Conflict. Both versions are available. Compare or download them before choosing which to keep."
              "Sync unverified. Refresh to check the provider before trying again.")))
        (el/div {:class (when attempt "mirror-comparison")}
          (el/div {}
            (when attempt (el/strong {} "At provider"))
            (when (:truncated? result)
              (el/p {} "Partial preview. Download the provider version to compare the whole file."))
            (when-let [text (:text result)] (el/pre {} text))
            (el/button {:on-click #(decide {:action :download :side :provider})} "Download provider version"))
          (when attempt
            (el/div {}
              (el/strong {} (str "Accepted locally · " local-size " bytes"))
              (when accepted-text (el/pre {} accepted-text))
              (el/button {:on-click #(decide {:action :download :side :local})} "Download local version"))))
        (when attempt
          (el/div {:class "mirror-decisions"}
            (el/button {:on-click #(when (js/confirm "Keep the provider version and close this attempt? The local version stays in private history.")
                                     (decide {:action :keep-provider}))} "Keep provider version")
            (when (:publish? item)
              (el/button {:on-click #(decide {:action :propose :publish? true})} "Review local version for sync"))))
        (mirror-memory item memories request (:name result) send!)
        (el/element :details {}
          (el/element :summary {} (if (:publish? item) "Replace with a file" "Prepare a file for manual upload"))
          (el/p {} "Choose any file up to 16 MiB. Check its name, size and checksum before merging.")
          (el/element :input
            {:type "file" :aria-label "Replacement file"
             :on-change (fn [event]
                          (let [input (.-target event) file (aget (.-files input) 0)]
                            (set! (.-value input) "")
                            (when file
                              (if (> (.-size file) 16777216)
                                (js/alert "Choose a file up to 16 MiB.")
                                (transfer/read-file! file
                                  (fn [{:keys [base64 path]}]
                                    (when (.-isConnected input)
                                      (send! (assoc request :action :propose :base64 base64 :filename path
                                                    (if (:publish? item) :publish? :manual?) true))))
                                  (fn [_] (js/alert "Could not read the selected file.")))))))}))))))

(defn- mirror-list [{:keys [files head query view-id updated? unresolved] :as result} send! dispatch!]
  (let [needs-attention? #(#{:awaiting-upload :conflict :unverified} (:publication %))
        waiting (filterv needs-attention? files)
        rows (if (seq waiting) (into waiting (remove needs-attention?) files) files)
        path #(str/join " / " (conj (:folders %) (:name %)))
        term (str/lower-case (str/trim (or query "")))
        shown (if (empty? term) rows
                  (filterv #(str/includes? (str/lower-case (str/join "/" (conj (:folders %) (:name %)))) term) rows))]
    (el/div {:class "mirror-list"}
      (when (pos? (or unresolved 0))
        (el/p {:role "alert" :class "mirror-notice"}
          (str "Unresolved local changes · " unresolved
               (when (< (count (remove :skipped waiting)) unresolved)
                 ". Some originals are missing or restricted. Restore access to the original files and refresh. A new file with the same name cannot resolve a change."))))
      (el/p {:role "status"} (str (if updated? "New version" "Current provider files")
                                  " · " (count files) (if (= 1 (count files)) " entry" " entries")
                                  " · Preview closes in one minute"))
      (when (and (:name result) (not (:original result)))
        (el/div {}
          (el/strong {} (str (:name result) " · " (:size result) " bytes"))
          (when (:truncated? result) (el/p {} "Partial preview. Open the original at the provider to see the whole file."))
          (el/pre {} (or (:text result) "No plain text preview."))))
      (when (seq files)
        (el/input {:type "search" :aria-label "Filter mirror files" :placeholder "Filter by folder or file name"
                   :key (str view-id) :maxlength 512
                   :on-input #(dispatch! [:mirror-filter view-id (.. % -target -value)])}))
      (when (and (seq files) (empty? shown))
        (el/p {:role "status"} "No matching files. Clear the filter to see all files."))
      (el/div {:class "mirror-rows"}
        (mapv (fn [{:keys [id skipped publication] :as file}]
                (let [title (str (path file) (when publication (str " · " (publication-label publication))))]
                  (if skipped
                    (el/span {:key id :class (when (needs-attention? file) "mirror-action-needed")}
                      (str title " · skipped (" (name skipped) ")"))
                    (el/button {:key id :class (if (needs-attention? file) "mirror-action-needed" "thread-action")
                                :on-click #(send! {:head head :file id})} title)))) shown)))))

(defn- file-mirrors [offers rooms memories reply dispatch! jump]
  (el/section {:class "file-mirrors"}
    (el/strong {} "Private file mirrors")
    (el/p {:class "connection-note"}
      "Refresh to check for changes and keep private versions on this host. Disconnecting ends access. Encrypted history stays here.")
    (mapv
      (fn [{:keys [id revision label address provider] :as item}]
        (let [result (when (and (= id (:selection reply)) (= revision (:grant reply))) reply)
              reviewing? (or (:proposal result) (:review result))
              send! (fn [data]
                      (let [request (merge (select-keys item [:id :revision]) data)]
                        (case (:action data)
                          :download (dispatch! [:mirror-download request (str (when (= :local (:side data)) "local-") (:name result))])
                          :close-review (dispatch! [:close-picker])
                          (dispatch! [:file-mirror request]))))]
          (el/div {:key id :class "mirror-location" :role "group" :aria-label (str label " · " address)}
            (el/div {:class "mirror-heading"}
              (el/strong {} label)
              (el/span {} (if (:publish? item) "Merge and sync available" "Manual upload")))
            (el/p {} (str (name provider) " · " address))
            (when-let [message (feedback/mirror-message item)]
              (el/p {:class "mirror-notice mirror-status" :tabindex -1
                     :on-commit-deferred
                     (when (and (= :mirror-status (first jump))
                                (= id (:id (first (filter feedback/mirror-message offers)))))
                       (fn [^js node]
                         (.focus node)
                         (.scrollIntoView node #js {:block "center"})
                         (dispatch! [:editor :settings {}])
                         nil))}
                message))
            (when-not reviewing?
              (el/form {:class "settings-rename"
                        :on-submit (fn [event]
                                     (.preventDefault event)
                                     (send! (confirmation event {})))}
                (when (:password? item) (confirm-password))
                (el/button {:type "submit" :class "mirror-primary" :disabled (boolean (:pending reply))}
                  "Refresh private mirror")))
            (when (:pending result) (el/p {:role "status"} (if (:password? item) "Checking access…" "Checking access. Confirm any refresh on your paired terminal.")))
            (when-let [error (:error result)]
              (el/p {:role "alert"}
                (case error
                  :login "Check your Simmis password."
                  :declined "Approval declined."
                  :busy "Another mirror is busy."
                  "Files changed or unavailable. Check your connection and refresh again.")))
            (share-version rooms item result send!)
            (when (:resolved result) (el/p {:role "status"} "Provider version kept. Refresh to see the current files."))
            (when-let [{:keys [memory proposal]} (:receipt result)]
              (el/button {:on-click #(dispatch! [:layout :open (layout/proposal-tab memory proposal)])}
                "Open file draft"))
            (mirror-file item memories result send!)
            (mirror-proposal item result send!)
            (when (:files result) (mirror-list result send! dispatch!))
            (when-not reviewing?
              (mirror-schedule item send!))
            (when-not reviewing?
              (el/element :details {}
                (el/element :summary {} "Manage mirror")
                (el/p {} "Removing this mirror ends access. Selecting it again starts a new history.")
                (el/button {:disabled (boolean (:pending reply))
                            :on-click #(when (js/confirm (str "Remove " label "? Encrypted history stays on this host."))
                                         (send! {:action :forget}))}
                  "Remove mirror"))))))
      offers)))

(defn- file-imports [offers reply dispatch!]
  (el/section {}
    (el/strong {} "File imports")
    (el/p {:class "team-note"}
      "Preview counts files without downloading their contents. Check the file list on your paired terminal before copying a batch into a draft. Disconnecting leaves the copy in Simmis.")
    (mapv (fn [{:keys [id revision label provider address destination] :as item}]
            (let [result (when (and (= id (:selection reply)) (= revision (:grant reply))) reply)
                  request (select-keys item [:id :revision])
                  pending? (boolean (:pending reply))]
              (el/div {:key id}
                (el/p {} (str label " · " (name provider) " · " address " → " destination))
                (el/button {:class "thread-action" :disabled pending?
                            :on-click #(dispatch! [:file-import request])} "Preview import")
                (when (:pending result)
                  (el/p {:role "status"} "Checking the selection. Confirm any copy on your paired terminal."))
                (when-let [preview (:preview result)]
                  (el/div {}
                    (el/p {} (str (:files result) (if (= 1 (:files result)) " file in " " files in ")
                                  (:batches result) (if (= 1 (:batches result)) " batch · " " batches · ")
                                  (:skipped result) " skipped · up to " (:max-bytes result) " bytes"))
                    (when (:needs-terminal? item)
                      (el/p {:class "team-note"} "Pair a local terminal before copying into a Memory."))
                    (when (and (not (:needs-terminal? item)) (pos? (:batches result)))
                      (el/form {:on-submit (fn [event]
                                             (.preventDefault event)
                                             (let [data (js/FormData. (.-currentTarget event))]
                                               (dispatch! [:file-import (assoc request :preview preview
                                                                                :batch (js/parseInt (.get data "batch")))])))}
                        (el/label {} "Batch number "
                          (el/input {:name "batch" :type "number" :required true :min 1
                                     :max (:batches result) :value "1"}))
                        (el/button {:type "submit" :disabled pending?} "Review and copy to draft")))))
                (when-let [{:keys [memory proposal]} (:receipt result)]
                  (el/button {:class "thread-action"
                              :on-click #(dispatch! [:layout :open (layout/proposal-tab memory proposal)])}
                    "Open import draft"))
                (when-let [error (:error result)]
                  (el/p {:role "alert"}
                    (case error
                      :declined "Copy declined."
                      :busy "Another import is in progress."
                      :hidden "This Memory has hidden files. Ask the host to map a different Memory."
                      "Import unavailable or unchanged. Check your drafts and preview again."))))))
          offers)))

(defn- mail-sync [{:keys [sync] :as source} pending dispatch!]
  (let [{:keys [id until failed? last-success partial]} sync
        stamp #(.toLocaleString (js/Date. %))]
    (el/div {}
      (el/p {:class "team-note"}
        (if id
          (str "Sync every 15 minutes until " (stamp until) ". "
               (when last-success (str "Last update " (stamp last-success) (when partial " (partial)") ". "))
               (when failed? "Last sync failed. Check the host credential or mirror."))
          (str "Sync up to " (:window source 50) " messages every 15 minutes for 7 days, even after signing out. "
               (when (and (= "gmail" (:provider source)) (:window source)) "Check mailbox history for changes. ")
               "Confirm on your paired terminal. The plaintext copy stays on the host after stopping.")))
      (el/button {:class "thread-action"
                  :disabled (boolean (and pending (not id)))
                  :on-click #(dispatch! [:mail-sync (cond-> (select-keys source [:selection :revision])
                                                     id (assoc :stop id))])}
        (if id "Stop sync" "Start mail sync")))))

(defn- google-access [{:keys [google selection] :as source} reply dispatch!]
  (let [target (select-keys source [:selection :revision])
        change! #(dispatch! [:google-connection (assoc target :action %)])
        refresh (when (and (:refresh? reply) (= selection (:selection reply))) reply)]
    (el/div {}
      (if-let [until (:until google)]
        (el/p {:class "team-note"} (str "Google checks available until " (.toLocaleTimeString (js/Date. until))
                                        (if (:share google)
                                          ". Start sharing from a message or thread preview using your paired terminal. Ending Google access stops all shared selections from this copy."
                                          ". Each check requires your paired terminal.")))
        (el/p {:class "team-note"}
          "Google grants mailbox-wide read access. Simmis checks your identity and primary address. Checking selected messages and mailbox changes requires a separate terminal confirmation. Access lasts up to 15 minutes. Nothing is sent or shared."))
      (cond
        (:until google)
        (when (:refresh google)
          (el/div {}
            (el/p {:class "team-note"}
              (str "Refresh replaces up to " (:window source 50) " messages and small attachments in a private plaintext file on the host. "
                   (when (:window source) "It checks mailbox history for changes. ")
                   "The file stays after disconnect."))
            (el/button {:class "thread-action" :disabled (boolean (:pending reply))
                        :on-click #(dispatch! [:refresh-gmail target])}
              "Refresh from Gmail")))
        (and (:pending google) (:url reply) (= selection (:selection reply)))
        (el/a {:href (:url reply) :target "_blank" :rel "noopener noreferrer"} "Continue to Google")
        :else
        (el/button {:class "thread-action" :disabled (boolean (:pending reply))
                    :on-click #(change! :connect)}
          (if (:pending google) "Restart Google sign-in" "Enable Google checks")))
      (when refresh
        (el/p {:role "status" :class "team-note"}
          (cond
            (:pending refresh) "Check your paired terminal. Refreshing can take up to two minutes after approval."
            (= :declined (:error refresh)) "Approval declined."
            (:error refresh) "Refresh could not be confirmed. Check Google access and the last copy time."
            :else (str "Messages copied: " (:count refresh) (when (:partial refresh) " (partial copy)")))))
      (when (or (:pending google) (:until google))
        (el/button {:class "thread-action" :on-click #(change! :remove)}
          (if (:pending google) "Cancel Google sign-in" "End Google access in Simmis"))))))

(defn- github-connections [connections {:keys [pending changed error]} dispatch!]
  (let [form (fn [{:keys [id name revision]}]
               (el/form {:class "settings-password" :key (or revision "add")
                         :on-submit (fn [event]
                                      (.preventDefault event)
                                      (let [node (.-currentTarget event)
                                            data (js/FormData. node)]
                                        (.reset node)
                                        (dispatch! [:github (cond-> {:name (or name (.get data "name"))
                                                                     :token (.get data "token")}
                                                              id (assoc :id id :revision revision))])))}
                 (if id (el/strong {} name)
                   (el/input {:name "name" :aria-label "GitHub connection name" :placeholder "Connection name"
                              :maxlength 80 :required true}))
                 (el/input {:name "token" :type "password" :autocomplete "off" :required true :maxlength 511
                            :aria-label (if id (str "Replacement token for " name) "GitHub token")
                            :placeholder (if id "Replacement token" "Fine-grained GitHub token")})
                 (el/button {:type "submit" :disabled (boolean pending)} (if id "Replace token" "Add GitHub connection"))
                 (when id
                   (el/button {:type "button" :disabled (boolean pending)
                               :on-click #(when (js/confirm (str "Remove " name "? All Memories using it will stop pulling. Files and history will stay."))
                                            (dispatch! [:github {:remove true :id id :revision revision}]))}
                     "Remove connection"))))]
    (el/div {}
      (el/h3 {} "GitHub connections")
      (el/p {} "Use a fine-grained token with read-only Contents access to selected repositories. Choose a connection when importing in Memory settings.")
      (mapv form connections)
      (form nil)
      (when (or pending changed error)
        (el/p {:role "status"}
          (cond pending "Updating connection…"
                changed "GitHub connections updated. Access is checked when you preview an import or pull."
                (= :invalid error) "Enter a name and a fine-grained GitHub token."
                (= :conflict error) "That connection name is already in use."
                (= :stale error) "The connection changed. Check it again."
                :else "Could not confirm the change. Check your connections before retrying."))))))

(defn- git-address
  "How to use a Memory with Git."
  [address dispatch!]
  (let [url (str (.. js/window -location -origin) address)]
    (el/div {}
      (el/h3 {} "Use with Git")
      (el/div {:class "file-toolbar git-address"}
        (el/input {:aria-label "Git address" :readonly true :value url :on-focus #(.select (.-target %))})
        (el/button {:on-click #(.writeText (.-clipboard js/navigator) url)} "Copy"))
      (el/p {} "Clone this address with an access token as the password. A branch that you push becomes a proposal. ")
      (el/button {:class "thread-action" :on-click #(dispatch! [:layout :open :settings])} "Create an access token"))))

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
        (when-let [address (:git current)] (git-address address dispatch!))
        (git/panel state dispatch! pane current)
        (when (and (:rename? current) (not (:personal? current))
                   (or (nil? (:git state)) (get-in state [:git :github?])))
          (el/details {}
            (el/summary {} "Git synchronization")
            (el/p {} (str "Ask the server operator to configure an upstream for Memory ID " (:id current) "."))))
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
    (panel "Personal settings" (command-status/view state dispatch!)
      (el/div {:class "settings-row"}
        (el/span {} (str (:name personal) " · @" (:handle personal)))
        (el/element :select {:aria-label "Appearance"
                             :on-change #(dispatch! [:layout :appearance (keyword (.. % -target -value))])}
          (mapv (fn [[k label]]
                  (el/element :option {:key k :value (name k) :selected (= k theme)} label))
                [[:system "Use device theme"] [:light "Light"] [:dark "Dark"]])))
      (el/element :details {}
        (el/element :summary {} "Person ID")
        (el/element :code {} (:id personal)))
      (when-let [credit (:credit personal)] (my-credit credit))
      (my-usage (:usage personal))
      (when (or (seq (:mail personal)) (seq (:external-accounts personal))) (el/h3 {} "Connections"))
      (when-let [accounts (seq (:external-accounts personal))]
        (external-accounts accounts (:account-reply state) (:mirror-reply state) dispatch!))
      (when-let [offers (seq (:file-mirrors personal))]
        (file-mirrors offers (:mirror-rooms state) (:mirror-memories personal) (:mirror-reply state) dispatch! (:jump state)))
      (when-let [offers (seq (:file-imports personal))]
        (file-imports offers (:import-reply state) dispatch!))
      (when-let [offers (seq (:mail personal))]
        (el/section {}
          (el/strong {} "Mail")
          (el/p {:class "team-note"} "Each folder or account copy opens as a private, read-only Memory. Disconnecting closes its tabs. The source keeps its own copy.")
          (mapv (fn [{:keys [selection connected?] :as source}]
                  (el/div {:key selection}
                    (el/p {} (mail/label source))
                    (when (:account source)
                      (el/p {:class "team-note"} "Across Gmail, including sent and archived mail. Drafts, spam and trash are excluded."))
                    (el/button {:class "desk-action" :disabled (and (get-in state [:mail-reply :pending]) (not (get-in state [:mail-reply :refresh?])))
                                :on-click #(dispatch! [:mail-connection (assoc (select-keys source [:selection :revision])
                                                                              :connect (not connected?))])}
                      (if connected? "Disconnect mail" "Connect mail"))
                    (when connected?
                      (el/button {:class "thread-action" :on-click #(dispatch! [:layout :open (layout/attachment "owned" {:id selection :generation (:generation source)})])}
                        "Open Memory"))
                    (when (get-in source [:delivery :needs-connection?])
                      (el/p {:class "team-note"} "Connect the matching read and send permissions before sending replies."))
                    (when-let [{:keys [outcome attempt transport at]} (:delivery source)]
                      (when outcome
                        (el/div {}
                          (el/p {:role "status"}
                            (str (when at (str (.toLocaleString (js/Date. at)) " · " (name transport) " · "))
                                 (case outcome
                                   :sending "Submitting reply…"
                                   :accepted "Last reply accepted by provider. Delivery unconfirmed."
                                   :unknown "Last send uncertain. Check the provider before enabling another send."
                                   :acknowledged "Uncertain send acknowledged."
                                   "Sending locked. Check the host key and delivery record.")))
                          (when (= outcome :unknown)
                            (el/button {:class "thread-action"
                                        :on-click #(dispatch! [:resolve-mail {:action :resolve :selection selection :attempt attempt}])}
                              "Acknowledge in terminal")))))
                    (when (:sync source)
                      (cond
                        (get-in source [:sync :locked?])
                        (el/p {:role "alert"} "Sync locked. Check the host key, reviewer and mail setup.")
                        (get-in source [:sync :needs-connection?])
                        (el/p {:class "team-note"} "Connect the matching read permission above before starting sync.")
                        :else (mail-sync source (get-in state [:mail-reply :pending]) dispatch!)))
                    (when (:google source) (google-access source (:mail-reply state) dispatch!)))) offers)
          (when (and (get-in state [:mail-reply :error]) (not (get-in state [:mail-reply :refresh?])))
            (el/p {:role "alert"} "Mail settings changed or are unavailable. Check the connection and try again."))))
      (when-let [connections (:github personal)]
        (github-connections connections (:github-reply state) dispatch!))
      (access-tokens state dispatch!)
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
