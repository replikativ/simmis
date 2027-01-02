(ns is.simm.desktop.client
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.word :as word]
            [is.simm.desktop.memory.media :as media]
            [is.simm.desktop.memory.scene :as scene]
            [is.simm.desktop.memory.transfer :as transfer]
            [is.simm.desktop.workspace.tab-drag :as drag]
            [is.simm.desktop.chat.call :as call]
            [is.simm.desktop.chat.capture :as capture]
            [is.simm.desktop.chat.link-card :as link-card]
            [is.simm.desktop.chat.share :as share]
            [is.simm.desktop.workspace.preview :as preview]
            [cljs.reader :as edn]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.review.reviews :as reviews]
            [is.simm.desktop.workspace.navigation :as nav]
            [is.simm.desktop.sync.session :as session]
            [is.simm.desktop.workspace.shell :as shell]
            [is.simm.desktop.sync.transport :as transport]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.dom.browser :as browser]
            [org.replikativ.spindel.dom.render :as render]
            [org.replikativ.spindel.incremental.interval :as iv]
            [org.replikativ.spindel.dom.elements :as el]
            [taoensso.trove :as trove]
            [taoensso.trove.console :as console]))

(defn- remember-mode []
  (some-> (.querySelector js/document "meta[name=simmis-remember]") .-content))

(defn- login
  "Signs in, or chooses a password with the secret of a link: `join` for the first one, `reset` for
   a new one. `forgot` asks for such a link, and then says where it went."
  [{:keys [busy? notice join reset forgot]} dispatch!]
  (el/div {:class "landing-container"}
    (el/div {:class "landing-hero"}
      (el/div {:class "landing-logo"} (el/img {:src "/logo.png" :alt ""}))
      (el/h1 {:class "landing-title"} "Simm.is")
      (when-let [aim (cond join "Choose a password to join" reset "Choose a new password" forgot "Forgot your password?")]
        (el/p {:class "landing-tagline"} aim)))
    (el/div {:class "login-card"}
      (el/form {:class "login-form" :key (cond join "join" reset "reset" forgot "forgot" :else "login")
                :on-submit (fn [e]
                             (.preventDefault e)
                             (let [data (js/FormData. (.-currentTarget e))]
                               (dispatch! (cond
                                            forgot [:forgotten {:email (.get data "email")}]
                                            join [:login {:invitation join :password (.get data "password")}]
                                            reset [:login {:reset reset :password (.get data "password")}]
                                            :else [:login (cond-> {:email (.get data "email") :password (.get data "password")}
                                                            (.has data "remember") (assoc :remember true))]))))}
        (when-not (or join reset)
          (el/label {:class "login-field"} "Email"
            (el/input {:id "login-email" :name "email" :type "email" :required true :autocomplete "username"})))
        (when-not forgot
          (el/label {:class "login-field"} (if reset "New password" "Password")
            (el/input {:id "login-password" :name "password" :type "password" :required true :maxlength 200
                       :autocomplete (if (or join reset) "new-password" "current-password")})))
        (when (and (not (or join reset forgot)) (remember-mode))
          (el/label {}
            (el/input {:type "checkbox" :name "remember"})
            " Stay signed in on this device for 30 days"))
        (when notice (el/p {:role "alert" :class "login-error"} notice))
        (case forgot
          :mail (el/p {:role "status"} "If this address has an account, a link is on its way to it. It works for one hour. Look among the spam as well.")
          :server (el/p {:role "status"} "If this address has an account, whoever runs this server now has a link for you. It cannot send mail itself, so ask them for it. The link works for one hour.")
          nil)
        (el/button {:type "submit" :disabled (boolean busy?) :class "login-submit"}
          (cond join "Join" reset "Save and sign in" forgot (if (keyword? forgot) "Send another link" "Send me a link") :else "Sign in"))
        (when-not (or join reset)
          (el/button {:type "button" :class "login-other" :on-click #(dispatch! [:forgot (not forgot)])}
            (if forgot "Back to sign in" "Forgot password?")))))))

(defn- refusal [error]
  (case error
    :login "Check your email and password."
    :invitation "This invitation was already used or has expired. If you have chosen a password, sign in with your email. Otherwise ask an admin for a new link."
    :link "This link was already used or has expired. Ask for a new one."
    :password "Use at least 10 characters."
    :limit "Too many attempts. Try again in 15 minutes."
    :busy "Too many people are signing in. Try again in a moment."
    "The desktop is unavailable."))

(defn- read-item [storage k]
  (try (some-> (.getItem storage k) edn/read-string)
       (catch :default _ nil)))

(defn- save! [storage k value]
  (try
    (if (nil? value) (.removeItem storage k) (.setItem storage k (pr-str value)))
    true
    (catch :default _ false)))

(defn- from-location [l]
  (layout/from-url l (.get (js/URLSearchParams. (.-search js/location)) "workspace")))

(defn- apply-theme! [theme]
  (let [root (.-documentElement js/document)]
    (if (or (nil? theme) (= theme :system))
      (.removeAttribute root "data-theme")
      (.setAttribute root "data-theme" (name theme)))))

(defn- disconnected [state dispatch!]
  (if (:actor state)
    (el/div {:class "tasks-view"}
      (el/p {} (case (:status state) :offline "Offline" :incompatible "This server needs the updated desktop host." "Connecting…"))
      (el/button {:on-click (fn [_] (dispatch! [:logout]))} "Sign out"))
    (login state dispatch!)))

;; Shadow replaces view functions in place. Trigger a fresh projection
;; without mounting a second world, transport, or page event listener.
(defonce ^:private refresh-view (atom nil))

(defn reload! []
  (when-let [refresh @refresh-view] (refresh)))

(defn init! []
  ;; Kabel reports every frame otherwise.
  (trove/set-log-fn! (console/get-log-fn {:min-level :warn}))
  (let [world (sp/world)
        state (atom {})
        projection (sp/signal world {})
        marker (sp/signal world nil)
        ;; The desktop supports at most three columns. Signals belong to
        ;; this mount and are cleared on close, navigation or sign-out.
        composers (vec (repeatedly 3 #(sp/signal world nil)))
        slots (volatile! [nil nil nil])
        published (volatile! nil)
        visible (volatile! nil)
        sidebar (volatile! nil)
        source-expiry (atom nil)
        link (atom nil)
        session-key "simmis.desktop.session"
        dev-login (some-> (.querySelector js/document "meta[name=dev-login]") .-content)
        page-build (some-> (.querySelector js/document "meta[name=simmis-build]") .-content)
        ;; After the #, so that it never reaches a server log.
        joining (second (re-matches #"#join=([A-Za-z0-9_-]+)" (.-hash js/location)))
        resetting (second (re-matches #"#reset=([A-Za-z0-9_-]+)" (.-hash js/location)))
        signed-out-key "simmis.desktop.signed-out"
        clear! (fn []
                 (js/clearTimeout @source-expiry)
                 (capture/discard! state)
                 (share/discard! state)
                 (when-let [actor (:actor @link)]
                   ;; Drop draft text on expiry. Reconcile an opaque ID only.
                   (when-let [cmd (get-in @state [:enquiries :waiting])]
                     (save! js/sessionStorage (str "simmis.command." actor)
                            (session/interrupted cmd))))
                 (reset! link nil)
                 (save! js/sessionStorage session-key nil)
                 (link-card/clear!)
                 (reset! state {}))
        transport (transport/open!
                    (fn []
                      ;; A restarted host has discarded the old session. Load the page again
                      ;; to resume the automatic sign-in, never anyone else's, or a browser
                      ;; that stays signed in.
                      (let [resume? (if dev-login (:dev? @link) (remember-mode))]
                        (when (and dev-login (not resume?))
                          (save! js/sessionStorage signed-out-key true))
                        (clear!)
                        (when resume? (.reload js/location)))))
        previews (preview/install! (.getElementById js/document "app")
                                   #((:preview! transport) (:token @link) %1 %2))]
    (letfn [(refresh! []
              ((:subscribe! transport) (:token @link) (if (get-in @state [:enquiries :directory]) (session/interests @state) {})
               (fn [result]
                 (js/clearTimeout @source-expiry)
                 (when-let [limits (seq (keep :remaining-ms [(:room-mail result) (:external result)
                                                             (get-in result [:activity :data :schedule])]))]
                   ;; The provider's freshness limit can precede the next poll.
                   ;; Drop the projection even when the server cannot be reached.
                   (reset! source-expiry
                           (js/setTimeout (fn []
                                            (swap! state session/forget-sources)
                                            (when (= :online (:status @state)) (refresh!))) (apply min limits))))
                 (cond
                   (= :changed (:error result)) (do ((:reset! previews)) (swap! state session/forget-sources) :resync)
                   (:error result) (swap! state #(-> % session/forget-sources
                                                     (assoc :status :offline :notice "Reconnecting…")))
                   (not (vector? (:directory result))) (do ((:stop! transport))
                                                            (swap! state assoc :status :incompatible))
                   (and (some? (:membership-revision @link))
                        (not= (:membership-revision @link) (:membership-revision result)))
                   (let [session (assoc @link :membership-revision (:membership-revision result))
                         drafts (session/private-drafts (:enquiries @state) (:directory result))]
                     ;; Cancel stale requests and discard projections. Only personal drafts
                     ;; with a continuous grant survive a shared membership change.
                     ((:stop! transport))
                     (clear!)
                     (enter! session)
                     (swap! state update :enquiries merge drafts))
                   :else (do
                           ((:synced! previews))
                           (when-let [room (get-in @state [:capture :room])]
                             (when-not (nav/room-info (:directory result) room)
                               (capture/discard! state)))
                           (when-let [room (get-in @state [:share :room])]
                             (when-not (nav/room-info (:directory result) room)
                               (share/discard! state)))
                           (when (nil? (:membership-revision @link))
                             (save! js/sessionStorage session-key
                                    (swap! link assoc :membership-revision (:membership-revision result))))
                           (swap! state #(-> % (assoc :status :online :notice nil :updated? (and (some? (:build result)) (not= page-build (:build result))))
                                           (call/reconcile (:directory result))
                                           (assoc-in [:enquiries :external] (get-in result [:external :rooms]))
                                           (session/change-layout layout/reconcile (:directory result) (:owned result) (:settings result))
                                           (update :enquiries merge {:settings (:settings result)
                                                                     :room-mail (get-in result [:room-mail :panes])
                                                                     :proposals (:proposals result)
                                                                     :accounting nil :briefing nil :issues nil :search nil :activity nil :version nil
                                                                     :names (if (and (= (:directory result) (get-in % [:enquiries :directory]))
                                                                                 (= (:owned result) (get-in % [:enquiries :owned]))
                                                                                 (= (:proposals result) (get-in % [:enquiries :proposals])))
                                                                              (get-in % [:enquiries :names])
                                                                              (nav/labels (:directory result) (:owned result) (:proposals result)))}
                                                   (select-keys result [:actions :manage-actions :loaded :rooms :directory :owned :browsers :pages :documents :version :accounting :activity :search :briefing :issues]))))
                           ;; Not in a watch of the state. What this changes would be shown, and then what was before it.
                           (call/follow! @state))))))
            (enter! [{:keys [token actor name] :as session}]
              (reset! link session)
              (save! js/sessionStorage session-key session)
              (save! js/sessionStorage signed-out-key nil)
              (let [saved (read-item js/localStorage (str "simmis.layout." actor))]
                (reset! state {:actor name :layout (from-location (layout/restore saved))
                               :status :connecting :enquiries {:waiting (read-item js/sessionStorage (str "simmis.command." (:actor @link)))}}))
              (show-location!)
              (refresh!))
            (show-location! []
              ;; A push prints a link to its proposal.
              (let [[_ memory id] (re-matches #"#proposal=([a-f0-9-]{36})/([a-f0-9-]{36})" (.-hash js/location))]
                (.replaceState js/history nil "" (layout/href (:layout @state)))
                (when id (dispatch! [:layout :open (layout/proposal-tab memory id)]))))
            (act! [action source & [done!]]
              (let [{:keys [waiting working? origin]} (:enquiries @state)
                    pane (or source origin
                             (when (#{:create-room :create-memory} (:op action))
                               (layout/focused (:layout @state))))
                    token (:token @link)
                    k (str "simmis.command." (:actor @link))
                    cmd (or waiting (cond-> action
                                      (and (not= :import (:op action)) (nil? (:command action))) (assoc :command (str (random-uuid)))))]
                (when (and (not working?) (if waiting (= action :retry) (map? action)))
                  (if-not (save! js/sessionStorage k (if (some cmd [:base64 :size :correction :edits]) (session/interrupted cmd) cmd))
                    (do (swap! state assoc-in [:enquiries :issue] :storage) (when done! (done! {:error :storage})))
                    (do
                      (swap! state update :enquiries assoc :working? true :waiting cmd :origin pane
                            :submitted-draft (if waiting (get-in @state [:enquiries :submitted-draft])
                                               (get-in @state [:enquiries :drafts pane :draft-id]))
                            :submitted-editor (if waiting (get-in @state [:enquiries :submitted-editor])
                                                 (get-in @state [:enquiries :editors pane])) :issue nil :problem nil :recovered nil)
                      (send-command! token cmd
                       (fn [{:keys [error] :as reply}]
                         ;; Access can change after a post was admitted and before its receipt.
                         (let [unknown? (or (contains? #{:unavailable :signed-out} error)
                                            (and (= :post (:op cmd)) (= :changed error)))]
                           (when-not unknown? (save! js/sessionStorage k nil))
                           (let [attached (get-in @state [:enquiries :origin])]
                             (swap! state update :enquiries session/finish-command cmd reply unknown?)
                             (when (and attached (= :discuss-conversation (:op cmd)) (get-in reply [:receipt :thread])
                                        (= attached (layout/focused (:layout @state)))
                                        (= (select-keys cmd [:memory :generation])
                                           (get-in @state [:enquiries :windows attached :selection])))
                               (reviews/open-thread! dispatch! attached (get-in reply [:receipt :thread])))
                             (when (and (not error) (= :import-transcript (:op cmd))
                                        (= (:command cmd) (get-in @state [:capture :ticket])))
                               (swap! state assoc-in [:capture :shared?] true))
                             (if-let [tab (when (and attached (not error)) (session/drafted attached cmd (:receipt reply)))]
                               ;; It is in a draft now, and so is what goes on in the editor.
                               (when (or (not= :save-draft (:op cmd)) (nil? (get-in @state [:enquiries :editors attached])))
                                 (swap! state update-in [:enquiries :editors]
                                        #(cond-> (dissoc % attached) (get % attached) (assoc tab (get % attached))))
                                 (when (and (= attached (layout/focused (:layout @state))) (not= :arrange-files (:op cmd)))
                                   (dispatch! [:layout :open tab]))
                                 ;; Its first tabs would begin another one.
                                 (when (= "new" (layout/draft attached))
                                   (doseq [begun [attached (layout/listing attached)]
                                           :when (nil? (get-in @state [:enquiries :editors begun :draft]))]
                                     (dispatch! [:layout :close begun]))))
                               (when (and attached (not error) (session/file-writes (:op cmd))
                                         (not= (:path cmd) (:path (layout/resource attached))))
                                (if (and (or (:base64 cmd) (:size cmd)) (= :room (layout/kind attached)))
                                  (when-let [revision (get-in reply [:receipt :revision])]
                                    (let [target (layout/attachment (:room cmd) {:id (:memory cmd) :generation (:generation cmd)})]
                                      (dispatch! [:append-file attached
                                                  (session/reference (get-in @state [:enquiries :directory])
                                                                     target (:path cmd) revision)])))
                                  (when (and (not (get-in @state [:enquiries :batch?]))
                                             (not (get-in @state [:enquiries :editors attached]))
                                             (= attached (layout/focused (:layout @state))))
                                    (dispatch! [:follow attached {:path (:path cmd)}]))))))
                           (when (and (not error) (#{:create-room :create-memory} (:op cmd)))
                             (swap! state assoc :creating nil :filter nil :created [(:command cmd) pane]))
                           (refresh!)
                           (when done! (done! reply))))))))))
            (send-command! [token cmd reply!]
              (if-let [file (:file (meta cmd))]
                (let [shown (get-in @state [:enquiries :upload])]
                  ((:upload! transport) token (dissoc cmd :size) file
                   (fn [part]
                     (when (and shown (= cmd (get-in @state [:enquiries :waiting])))
                       (swap! state assoc-in [:enquiries :upload] (str shown " · " (js/Math.floor (* 100 part)) " %"))))
                   reply!))
                ((:send! transport) token cmd reply!)))
            (address! [target play? use!]
              ;; What the browser fetches by itself cannot name the session.
              (let [ticket (str (random-uuid))]
                ((:ticket! transport) (:token @link)
                 {:ticket ticket :play play?
                  :file (if (:side target) (select-keys target [:memory :proposal :version :path :side]) (dissoc target :op))}
                 (fn [{:keys [error]}]
                   (if error
                     (swap! state assoc-in [:enquiries :issue] error)
                     (use! (str (if play? "/play/" "/file/") ticket)))))))
            (blob! [target use!]
              (address! target false
                (fn [address]
                  (-> (js/fetch address) (.then #(if (.-ok %) (.blob %) (throw (js/Error. "Not found")))) (.then use!)
                      (.catch (fn [_] (swap! state assoc-in [:enquiries :issue] :unavailable)))))))
            (read-file! [{:keys [path revision side] :as target} done! & [failed!]]
              ;; One side of a proposal, or a file of the Memory, which can be in a draft.
              (let [cmd (if side
                          (-> (select-keys target [:memory :proposal :version :path :side]) (assoc :op :read-proposal))
                          (assoc target :op :files :download true))]
                ((:send! transport) (:token @link) cmd
                 (fn [{:keys [document error]}]
                   (if (and (or (:base64 document) (:large document)) (= path (:path document))
                            (= side (:side document)) (or side (nil? revision) (= revision (:revision document))))
                     (done! document)
                     (if failed! (failed!)
                         (do (swap! state assoc-in [:enquiries :issue] (or error :unavailable))
                             (done! nil))))))))
            (read-proposal! [pane request]
              ((:send! transport) (:token @link) (assoc (dissoc request :row) :op :read-proposal)
               (fn [result]
                 (when (= request (get (session/proposal-requests @state) pane))
                   (swap! state assoc-in [:enquiries :opened pane] {:request request :data result})
                   (when (:proposal result)
                     (let [target (dissoc request :row)
                           put! (fn [k v]
                                  (swap! state update-in [:enquiries :opened pane]
                                         #(cond-> % (= request (:request %)) (assoc k v))))]
                       ((:send! transport) (:token @link) (assoc target :op :read-proposal :effects true)
                        (fn [{:keys [effects]}] (put! :effects (or effects :unavailable))))
                       (when (session/checkable? (:proposal result))
                         (put! :findings :running)
                         ((:send! transport) (:token @link) (assoc target :op :read-proposal :findings true)
                          (fn [{:keys [findings]}] (put! :findings (or findings :unavailable)))))))))))
            (upload! [pane batch]
              (let [token (:token @link)
                    current? #(and token (= token (:token @link)))
                    update! (fn [f & args] (when (current?) (apply swap! state update :enquiries f args)))]
                (when-not (or (get-in @state [:enquiries :waiting]) (get-in @state [:enquiries :upload]))
                  (update! assoc :upload "Preparing files…" :batch? (> (count (:files batch)) 1))
                  (transfer/batch! batch
                    #((:send! transport) token %1 %2)
                    #(act! %1 pane %2)
                    #(and (current?) (some #{pane} (layout/tabs (:layout @state)))
                          (not (get-in @state [:enquiries :waiting])))
                    #(update! assoc :upload %)
                    (fn [error]
                      (update! (fn [q] (cond-> (dissoc q :upload :batch?) error (assoc :issue error)))))))))
            (dispatch! [[op x y z :as event]]
              (case op
                :login (do (swap! state assoc :busy? true :notice nil)
                           ((:login! transport) x
                            (fn [result]
                              (if (:token result) (enter! (cond-> result (:dev-login x) (assoc :dev? true)))
                                (reset! state (cond-> (if (:resume x) {} {:notice (refusal (:error result))})
                                                (and (:invitation x) (not= :invitation (:error result)))
                                                (assoc :join (:invitation x))
                                                (:reset x)
                                                (assoc (if (= :link (:error result)) :forgot :reset)
                                                       (if (= :link (:error result)) true (:reset x)))))))))
                :forgot (reset! state (if x {:forgot true} {}))
                :forgotten (do (swap! state assoc :busy? true :notice nil)
                               ((:forgotten! transport) x
                                (fn [{:keys [to error]}]
                                  (reset! state (cond-> {:forgot (or to true)} error (assoc :notice (refusal error)))))))
                :reset-link ((:reset-link! transport) (:token @link) {:person x}
                             #(swap! state assoc-in [:enquiries :reset-reply] (assoc % :person x)))
                (:room-connection :room-calendar)
                (let [session (:token @link)
                      calendar? (= op :room-calendar)
                      location (if calendar?
                                 [:enquiries :calendar-replies (:room x) (or (:request x) (:account x) (:label x))]
                                 [:enquiries :connection-replies (or (:room x) (get-in x [:path :room]))])]
                  (swap! state assoc-in location (cond-> {:pending true} (:discover? x) (assoc :discover? true)))
                  ((if calendar? (:calendar! transport) (:source! transport)) session x
                   (fn [reply]
                     (when (= session (:token @link))
                       (swap! state assoc-in location
                              (if (and calendar? (:discover? x))
                                (assoc (select-keys reply [:error :choices]) :revision (:revision x) :discover? true)
                                (select-keys reply [:error :outcome])))
                       (when (:room reply)
                         (dispatch! [:layout :open (layout/pane :room (:room reply))]))))))
                :conversation-source
                (let [session (:token @link)
                      location [:enquiries :editors x :source-status]
                      pending {:pending (random-uuid)}]
                  (swap! state assoc-in location pending)
                  ((:source! transport) session y
                   (fn [result]
                     (when (and (= session (:token @link)) (= pending (get-in @state location)))
                       (swap! state assoc-in location (select-keys result [:error]))))))
                :shared-editor (swap! state assoc-in [:enquiries :editors x :shared-reply] y)
                :shared-reply
                (let [session (:token @link)
                      location [:enquiries :editors x :shared-reply]
                      pending {:selection (:selection y) :pending (random-uuid)
                               :editing (:editing (get-in @state location))}
                      send? (= :send-shared (:action y))]
                  (swap! state assoc-in location pending)
                  ((if send? (:mail-send! transport) (:mail-reply! transport)) session y
                   (fn [{:keys [error accepted]}]
                     (when (and (= session (:token @link)) (= pending (get-in @state location)))
                       (swap! state assoc-in location
                              (cond-> {:selection (:selection y) :accepted accepted}
                                error (assoc :editing (:editing pending) :error error)))))))
                :rehearse-reply
                (let [session (:token @link)
                      location [:enquiries :editors x :reply-status]
                      pending {:message (:message y) :pending (random-uuid)}]
                  (swap! state assoc-in location pending)
                  ((if (= :send (:action y)) (:mail-send! transport) (:mail-reply! transport)) session y
                   (fn [{:keys [error accepted]}]
                     (when (and (= session (:token @link)) (= pending (get-in @state location)))
                       (swap! state assoc-in location
                              (when (or accepted error)
                                {:message (:message y) :action (:action y) :accepted accepted :error error}))))))
                (:review-mail :verify-gmail :share-gmail)
                (let [session (:token @link)
                      location [:enquiries :editors x :review]
                      pending {:head (:head y) :pending true :id (random-uuid)}]
                  (swap! state assoc-in location pending)
                  ((case op
                     :verify-gmail (:verify-gmail! transport)
                     :share-gmail (:share-gmail! transport)
                     (:review-mail! transport)) session y
                   (fn [reply]
                     (when (and (= session (:token @link)) (= pending (get-in @state location)))
                       (swap! state assoc-in location (assoc reply :head (:head y)))))))
                :close-picker (swap! state update :enquiries dissoc :mirror-reply)
                :mirror-filter
                (swap! state session/filter-mirror x y)
                :mirror-download
                (let [session (:token @link)
                      view-id (get-in @state [:enquiries :mirror-reply :view-id])]
                  ((:mirror! transport) session x
                   (fn [{:keys [download]}]
                     (when (and view-id (= session (:token @link))
                                (= view-id (get-in @state [:enquiries :mirror-reply :view-id])))
                       (if download
                         (let [url (js/URL.createObjectURL download)]
                           (transfer/download! {:path y} url)
                           (js/setTimeout #(js/URL.revokeObjectURL url) 60000))
                         (js/alert "File changed or unavailable. Refresh the mirror."))))))
                (:file-mirror :file-import :external-account :mail-connection :google-connection :refresh-gmail :mail-sync :resolve-mail)
                (let [session (:token @link)
                      location [:enquiries (case op :file-mirror (if (#{:room-read :withdraw} (:action x))
                                                                  :room-mirror-reply :mirror-reply)
                                                 :file-import :import-reply :external-account :account-reply :mail-reply)]
                      pending (cond-> {:pending true :refresh? (= op :refresh-gmail) :id (random-uuid)
                                       :selection (if (#{:external-account :file-import :file-mirror} op) (:id x) (:selection x))}
                                (= :room-mirror-reply (second location)) (assoc :room (:room x))
                                (and (= op :external-account) (:address x)) (assoc :address (:address x))
                                (#{:file-mirror :file-import} op) (assoc :grant (:revision x)))
                      send! (case op
                              :file-mirror (:mirror! transport)
                              :file-import (:import! transport)
                              :external-account (:account! transport)
                              :resolve-mail (:mail-send! transport)
                              :mail-sync (:mail-sync! transport)
                              :refresh-gmail (:refresh-gmail! transport)
                              :google-connection (:google! transport)
                              (:mail! transport))]
                  (swap! state assoc-in location pending)
                  (send! session x
                         (fn [reply]
                           (when (and (= session (:token @link)) (= pending (get-in @state location)))
                             (let [result (cond-> (merge (dissoc pending :pending :id) reply)
                                            (= op :file-mirror) (assoc :view-id (:id pending)))]
                               (swap! state assoc-in location result)
                               (when (= op :file-mirror)
                                 (js/setTimeout
                                   #(swap! state session/expire-mirror (second location) (:id pending))
                                   (session/mirror-timeout-ms result))))))))
                :github (let [session (:token @link)]
                          (swap! state assoc-in [:enquiries :github-reply] {:pending true})
                          ((:github! transport) session x
                           #(when (= session (:token @link))
                              (swap! state assoc-in [:enquiries :github-reply] %))))
                :password ((:password! transport) (:token @link) x
                           #(swap! state assoc-in [:enquiries :password-reply] %))
                :discard-invitation (swap! state update :enquiries dissoc :invitation)
                :discard-token (swap! state update :enquiries dissoc :access-token)
                :preview-workflow
                (let [location [:enquiries :editors x :program]
                      pending (assoc (select-keys (get-in @state location) [:tip :path])
                                     :command (str (random-uuid)) :request y)]
                  (swap! state assoc-in location pending)
                  ((:send! transport) (:token @link) (assoc y :op :model-context)
                   (fn [reply]
                     (when (= pending (get-in @state location))
                       (swap! state assoc-in location (assoc pending :reply reply))))))
                :proposal-file
                (let [{:keys [request data]} (get-in @state [:enquiries :opened x])
                      version (get-in data [:proposal :shown :number])
                      put! (fn [file] (swap! state update-in [:enquiries :opened x]
                                             #(cond-> % (= request (:request %)) (assoc-in [:files y] file))))]
                  (put! :loading)
                  ((:send! transport) (:token @link) (assoc (dissoc request :row) :op :read-proposal :path y :version version)
                   (fn [result] (put! (first (get-in result [:proposal :changes]))))))
                :logout (do (save! js/sessionStorage signed-out-key true)
                            (share/discard! state)
                            ((:logout! transport) (:token @link))
                            (clear!))
                :capture (capture/start! state (:token @link) x y)
                :discard-capture (capture/discard! state)
                :ask-share (share/ask! state x)
                :share-screen (share/start! state (:token @link) x)
                :unshare-screen (share/discard! state)
                :screen-pictures (share/look! state (:token @link) (partial (:send! transport) (:token @link)) x y)
                :screen-cover (share/cover! (partial (:send! transport) (:token @link)) x y)
                :screen-picture (share/step! state (:token @link) (partial (:send! transport) (:token @link)) x y)
                :screen-speed (share/speed! state x)
                :keep-screen (share/keep! state (partial (:send! transport) (:token @link)) x)
                :close-pictures (share/close! state)
                :clear-screen (share/clear! state (partial (:send! transport) (:token @link)) x)
                :meeting (call/join! state (:meeting! transport) (:token @link) x)
                :leave-call (swap! state dissoc :meeting)
                :toggle-call (swap! state update-in [:meeting :small?] not)
                :menu (swap! state update :menu? not)
                :layout (when (or (not= :close x) (not (session/unsaved? (:enquiries @state) y))
                                  (js/confirm "Close this tab and discard what you have not saved?"))
                          (let [[old next] (swap-vals! state
                                              #(let [next (session/change-layout (dissoc % :menu? :related) layout/step (subvec event 1))]
                                                 ;; Coming back must not play a video, and contact its site, again.
                                                 (cond-> next
                                                   (not (some #{(first (get-in next [:enquiries :playing]))} (layout/showing (:layout next))))
                                                   (update :enquiries dissoc :playing))))]
                            (when (not= (layout/focused (:layout old)) (layout/focused (:layout next)))
                              (.pushState js/history nil "" (layout/href (:layout next))))))
                :related (swap! state assoc-in [:related x] y)
                :filter (swap! state assoc :filter x)
                :create (swap! state assoc :creating x)
                :tree (swap! state update :enquiries session/change-tree x y)
                :upload (upload! x y)
                :act (when-not (get-in @state [:enquiries :upload]) (act! x y (or z (fn [_] nil))))
                ;; Text may be newer than the last visible change of controls.
                :show-draft (let [text (or (get-in @state [:enquiries :drafts x :text]) "")]
                              (when (not= text (.-value ^js y)) (set! (.-value ^js y) text)))
                :send-chat (when-let [text (get-in @state [:enquiries :drafts y :text])]
                             (act! (assoc x :text text) y))
                :run-draft
                ;; Associate private receipts by command, never by matching
                ;; source text across identical cells or other REPL calls.
                (when-not (get-in @state [:enquiries :waiting])
                  (let [command (str (random-uuid))]
                    (swap! state update-in [:enquiries :cell-runs x]
                           #(vec (take 5 (cons [command (:cell y)] %))))
                    (act! {:op :repl :command command :room (layout/room x) :text (:code y)} x)))
                :edit-word
                (word/open! state x y
                  (fn [loaded!] (read-file! y #(loaded! (some-> % transfer/buffer))))
                  (fn [cmd done!]
                    (if (some (get-in @state [:enquiries]) [:waiting :upload :working?])
                      (done! {:error :busy})
                      (act! cmd x done!))))
                :arrange (act! x y (fn [{:keys [error receipt]}]
                                     (let [tab (when-not error (session/drafted y x receipt))
                                           there (or tab y)]
                                       (cond error nil
                                             (or (= z :listing) (and tab (nil? z))) (dispatch! [:layout :open (layout/listing there)])
                                             z (dispatch! [:follow there z])))))
                :forget-undo (swap! state update :enquiries dissoc :undo)
                :copy (transfer/copies! y read-file! blob! #(upload! x (assoc z :files %)))
                :ticket ((:ticket! transport) (:token @link) {:ticket x :file y})
                :show-scene (scene/show! y (:token @link) x z (:name @link))
                :write-down
                (when-not (get-in @state [:enquiries :upload])
                  (let [token (:token @link)]
                    (swap! state update :enquiries assoc :issue nil :upload "Writing down what is said. A long file takes a few minutes.")
                    ((:write-down! transport) token y
                     (fn [{:keys [path error]}]
                       (when (= token (:token @link))
                         (swap! state update :enquiries #(cond-> (dissoc % :upload) error (assoc :issue error)))
                         (when (and path (= x (layout/focused (:layout @state)))) (dispatch! [:follow x {:path path}])))))))
                :show-media
                (read-file! x
                  (fn [{:keys [large path] :as document}]
                    (cond
                      (nil? document) nil
                      (nil? large) (media/show! y document)
                      (:state large) (.dispatchEvent y (js/Event. "error"))
                      (media/plays? path) (address! x true #(set! (.-src y) %))
                      :else (blob! x #(media/show! y document %)))))
                :link-card
                (let [{room :room address :link} x token (:token @link)]
                  (when-not (get-in @state [:enquiries :link-cards room address])
                    (swap! state assoc-in [:enquiries :link-cards room address] {})
                    (link-card/ask!
                     (fn [done!]
                       ((:link-card! transport) token x
                        (fn [reply]
                          (done!)
                          (when (= token (:token @link))
                            (swap! state (fn [s]
                                           ;; Pictures are large, so only the rooms on the screen keep theirs.
                                           (update-in s [:enquiries :link-cards]
                                                      #(-> (select-keys % (map layout/room (layout/showing (:layout s))))
                                                           (cond-> (contains? % room) (update room (if (:error reply) dissoc assoc) address reply)))))))))))))
                :play-link (swap! state assoc-in [:enquiries :playing] x)
                :read-sheet
                ((:send! transport) (:token @link) (assoc x :op :files :grid true)
                 (fn [{:keys [document error]}]
                   (when error (swap! state assoc-in [:enquiries :issue] error))
                   (y (:grid document))))
                (:download :word-layout)
                (read-file! x
                  (fn [document]
                    (when document
                      (if (= :download op)
                        (if (:large document)
                          (address! x false #(transfer/download! document %))
                          (transfer/download! document))
                        (when (and (.-isConnected y) (= (:revision x) (.getAttribute y "data-revision")))
                          (let [buf (transfer/buffer document)]
                            (.postMessage (.-contentWindow y)
                                          #js {:type "simmis:docx-load" :id (:revision x) :bytes buf}
                                          "*" #js [buf])))))))
                (:cite :append-file)
                (let [draft (get-in @state [:enquiries :drafts x])
                      text (str (when (seq (:text draft)) (str (str/trimr (:text draft)) "\n")) y (when (= :append-file op) "\n"))]
                  (if (> (count text) 4000)
                    (swap! state assoc-in [:enquiries :issue] (if (= :cite op) :limit :attachment-limit))
                    (do (dispatch! [:draft x (assoc draft :text text)])
                        (when (= :cite op)
                          (dispatch! [:window x {}])
                          (dispatch! [:layout :open x])))))
                :follow (dispatch! [:layout :visit (layout/address x y)])
                :window (swap! state session/change-window x y)
                :editor (swap! state assoc-in [:enquiries :editors x] y)
                :preview-markdown
                (let [k [:enquiries :editors x :draft]
                      request (assoc (select-keys y [:path :text]) :op :preview-markdown)]
                  ((:send! transport) (:token @link) request
                   (fn [result]
                     ;; A late response cannot resurrect an editor or overwrite new input.
                     (when (apply = (map #(select-keys % [:id :path :text :inline?]) [y (get-in @state k)]))
                       (swap! state update-in k
                              (fn [draft]
                                (if (:sections result)
                                  (-> draft (assoc :inline? true :preview (merge result (select-keys draft [:path :text])))
                                      (dissoc :selection :preview-error))
                                  (assoc draft :preview-error true))))))))
                :step
                ((:send! transport) (:token @link) {:op :run-step :room (layout/room x) :run y :step (first z)}
                 (fn [result]
                   ;; A late response cannot bring a closed pane back.
                   (when (some #{x} (layout/tabs (:layout @state)))
                     (swap! state assoc-in [:enquiries :steps x z] result))))
                (:source :family)
                (let [family? (= :family (first event))
                      request (if family?
                                {:op :model-run :room (layout/room x) :run y :family true}
                                (merge {:op :source :room (layout/room x)} y))]
                  (swap! state assoc-in [:enquiries :sources x] request)
                  ((:send! transport) (:token @link) request
                   (fn [result]
                     (when (= request (get-in @state [:enquiries :sources x]))
                       (swap! state assoc-in [:enquiries :sources x]
                              (if family?
                                {:family (or (:family result) {:root y :unavailable? true})}
                                result))))))
                :reply (let [draft (get-in @state [:enquiries :drafts x])]
                         (dispatch! [:draft x (if y (assoc draft :reply y) (dissoc draft :reply))]))
                (:typing :draft)
                (swap! state assoc-in [:enquiries :drafts x]
                       (if (map? y)
                         (assoc y :draft-id (random-uuid) :native-input? (= op :typing))
                         y))
                :refresh (refresh!)))
            (popstate [_] (when @link
                            (swap! state
                                   (fn [s]
                                     (session/change-layout s
                                       (fn [l]
                                         (if-let [directory (get-in s [:enquiries :directory])]
                                           (layout/reconcile (from-location l) directory (get-in s [:enquiries :owned]) (get-in s [:enquiries :settings]))
                                           (from-location l))))))
                            (show-location!)))]
      (add-watch state ::call (fn [_ _ old next]
                                (when (not= (get-in old [:meeting :ticket]) (get-in next [:meeting :ticket]))
                                  (when-let [close! (get-in old [:meeting :dispose!])] (close!)))))
      (add-watch state ::project
                 (fn [_ _ old next]
                   (let [typing? (session/typing? old next)
                         assignments (if typing? @slots (vswap! slots session/composer-slots next))]
                     ;; The browser already displays ordinary edits. Rejoin
                     ;; the exact draft on any external projection or when
                     ;; routing, completion or button eligibility changes.
                     (doseq [i (range (count composers))
                             :let [pane (get assignments i)
                                   value (when pane {pane (get-in next [:enquiries :drafts pane])})]
                             :when (and (not= (get @published i) value)
                                        (not (and typing? (:native-input? (first (vals value))))))]
                       (vswap! published assoc i value)
                       (sp/write! (nth composers i) value))
                     (when-not typing?
                       (when (or (not= (:status old) (:status next))
                                 (not= (:actor old) (:actor next))
                                 (not= (:layout old) (:layout next))
                                 (not= (get-in old [:enquiries :version]) (get-in next [:enquiries :version]))
                                 (not= (get-in old [:enquiries :names]) (get-in next [:enquiries :names])))
                         ((:reset! previews)))
                       (let [before (session/proposal-requests old)]
                         (doseq [[pane request] (session/proposal-requests next) :when (not= request (get before pane))]
                           (read-proposal! pane request)))
                       (when (and (= :online (:status next))
                                  (or (and (nil? (get-in old [:enquiries :directory]))
                                           (seq (layout/showing (:layout next))))
                                      (not= (session/interests next) (session/interests old))))
                         (refresh!))
                       (when (and (:layout next) (not= (get-in old [:enquiries :directory])
                                                        (get-in next [:enquiries :directory])))
                         (.replaceState js/history nil "" (layout/href (:layout next))))
                       (when-let [[created origin] (:created next)]
                         (when-let [tab (nav/created-tab (get-in next [:enquiries :names]) created)]
                           (js/queueMicrotask
                             #(when (= [created origin] (:created @state))
                                (swap! state dissoc :created)
                                (when (= origin (layout/focused (:layout @state)))
                                  (dispatch! [:layout :open tab]))))))
                       (when (not= (:layout old) (:layout next))
                         (apply-theme! (get-in next [:layout :theme]))
                         (when-let [l (:layout next)]
                           (save! js/localStorage (str "simmis.layout." (:actor @link)) l)))
                       (let [items (vswap! visible session/render-items next)]
                         (sp/write! projection (assoc next :items items :composers (zipmap assignments composers)
                                                      :sidebar (vswap! sidebar session/render-sidebar next))))))))
      (let [stop-drag! (drag/install! (.getElementById js/document "app") marker state dispatch!)
            root (sp/with-world world (sp/spin
                     (let [s (iv/get-new (sp/track projection))]
                       (if (:items s)
                         (el/div {:class "workspace-root"}
                           (sp/await (shell/view s dispatch! marker))
                           (call/view s dispatch!)
                           (capture/view s dispatch!)
                           (share/bar s dispatch!)
                           (share/viewer s dispatch!))
                         (disconnected s dispatch!)))))
            _ (render/render! (.getElementById js/document "app") root
                              (browser/make-dom-discharge js/document) {:world world})
            dispose! (fn dispose! [event]
                       (js/clearTimeout @source-expiry)
                       (swap! state #(-> % session/forget-sources (dissoc :meeting)))
                       (capture/discard! state)
                       (share/discard! state)
                       (when-not (.-persisted event)
                         (.removeEventListener js/window "pagehide" dispose!)
                         (.removeEventListener js/window "popstate" popstate)
                         ((:stop! transport))
                         (when goog.DEBUG (reset! refresh-view nil))
                         (stop-drag!)
                         ((:dispose! previews))
                         (remove-watch state ::call)
                         ;; The page itself and the world that draws it end with
                         ;; the document. Taking them down here would fail when
                         ;; someone leaves while the page is still being drawn.
                         (remove-watch state ::project)))]
        (when goog.DEBUG
          (reset! refresh-view
                  (fn []
                    (vreset! visible nil)
                    (vreset! sidebar nil)
                    (swap! state update ::view-version (fnil inc 0)))))
        (.addEventListener js/window "popstate" popstate)
        ;; A link of an invitation or a new password, opened in a tab that shows Simmis already
        (.addEventListener js/window "hashchange" #(when (re-find #"^#(join|reset)=" (.-hash js/location)) (.reload js/location)))
        (.addEventListener js/window "pagehide" dispose!)
        (if (or joining resetting)
          (do (.replaceState js/history nil "" "/")
              ;; Whoever was signed in here may be somebody else
              (reset! state (if joining {:join joining} {:reset resetting})))
          (if-let [session (read-item js/sessionStorage session-key)]
            (enter! session)
            (when-not (read-item js/sessionStorage signed-out-key)
              (cond
                dev-login (dispatch! [:login {:dev-login dev-login}])
                (= "resume" (remember-mode)) (dispatch! [:login {:resume true}])))))))))
