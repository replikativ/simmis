(ns is.simm.desktop.client
  (:require [cljs.reader :as edn]
            [is.simm.desktop.enquiries :as q]
            [is.simm.desktop.layout :as layout]
            [is.simm.desktop.navigation :as nav]
            [is.simm.desktop.session :as session]
            [is.simm.desktop.shell :as shell]
            [is.simm.desktop.transport :as transport]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.dom.browser :as browser]
            [org.replikativ.spindel.dom.render :as render]
            [org.replikativ.spindel.incremental.interval :as iv]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- login [{:keys [busy? notice]} dispatch!]
  (el/div {:class "landing-container"}
    (el/div {:class "landing-hero"}
      (el/div {:class "landing-logo"} (el/img {:src "/logo.png" :alt ""}))
      (el/h1 {:class "landing-title"} "Simm.is")
      (el/p {:class "landing-tagline"} "Team workspace · Fictional data only"))
    (el/div {:class "login-card"}
      (el/form {:class "login-form"
                :on-submit (fn [e]
                             (.preventDefault e)
                             (let [data (js/FormData. (.-currentTarget e))]
                               (dispatch! [:login {:email (.get data "email")
                                                   :password (.get data "password")}])))}
        (el/label {:class "login-field"} "Email"
          (el/input {:id "login-email" :name "email" :type "email" :required true :autocomplete "username"}))
        (el/label {:class "login-field"} "Password"
          (el/input {:id "login-password" :name "password" :type "password" :required true
                     :autocomplete "current-password"}))
        (when notice (el/p {:role "alert" :class "login-error"} notice))
        (el/button {:type "submit" :disabled (boolean busy?) :class "login-submit"} "Sign in")))))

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

(defn init! []
  (let [world (sp/world)
        state (atom {})
        timers (atom {})
        projection (sp/signal world {})
        visible (volatile! nil)
        link (atom nil)
        session-key "simmis.desktop.session"
        dev-reviewer (some-> (.querySelector js/document "meta[name=dev-reviewer]") .-content)
        signed-out-key "simmis.desktop.signed-out"
        clear! (fn []
                 (when-let [actor (:actor @link)]
                   ;; Drop draft text on expiry. Reconcile an opaque ID only.
                   (when-let [cmd (get-in @state [:enquiries :waiting])]
                     (save! js/sessionStorage (str "simmis.team." actor)
                            (session/interrupted cmd))))
                 (doseq [timer (vals @timers)] (js/clearTimeout timer))
                 (reset! timers {})
                 (reset! link nil)
                 (save! js/sessionStorage session-key nil)
                 (reset! state {}))
        transport (transport/open!
                    (fn []
                      ;; A restarted host has discarded the old session. Only
                      ;; resume the same reviewer, never a colleague.
                      (let [resume? (and dev-reviewer (= dev-reviewer (:actor @link)))]
                        (when (and dev-reviewer (not resume?))
                          (save! js/sessionStorage signed-out-key true))
                        (clear!)
                        (when resume? (.reload js/location)))))]
    (letfn [(refresh! []
              ((:subscribe! transport) (:token @link) (if (get-in @state [:enquiries :directory]) (session/interests @state) {})
               (fn [result]
                 (cond
                   (= :changed (:error result)) :resync
                   (:error result) (swap! state assoc :status :offline :notice "Reconnecting…")
                   (not (vector? (:directory result))) (do ((:stop! transport))
                                                            (swap! state assoc :status :incompatible))
                   (q/gap? (:enquiries @state) result) :resync
                   :else (swap! state #(-> % (assoc :status :online :notice nil)
                                           (update :enquiries q/project result)
                                           (session/change-layout layout/reconcile (:directory result) (:owned result))
                                           (update :enquiries merge {:study nil :evaluation nil :version nil
                                                                     :names (if (and (= (:directory result) (get-in % [:enquiries :directory]))
                                                                                 (= (:owned result) (get-in % [:enquiries :owned])))
                                                                              (get-in % [:enquiries :names])
                                                                              (nav/labels (:directory result) (:owned result)))}
                                                   (select-keys result [:actions :loaded :rooms :directory :owned :browsers :pages :documents :version :study :evaluation]))))))))
            (enter! [{:keys [token actor name] :as session}]
              (reset! link session)
              (save! js/sessionStorage session-key session)
              (let [saved (read-item js/localStorage (str "simmis.layout." actor))
                    pending (read-item js/sessionStorage (str "simmis.pending." actor))]
                (reset! state {:actor name :layout (from-location (layout/restore saved))
                               :status :connecting :enquiries (cond-> {:waiting (read-item js/sessionStorage (str "simmis.team." (:actor @link)))}
                                                                pending (assoc :pending pending))}))
              (.replaceState js/history nil "" (layout/href (:layout @state)))
              (refresh!))
            (send! [action displayed]
              (let [qs (:enquiries @state)]
                (when-not (:sending? qs)
                  (when-let [cmd (q/command qs action displayed (str (random-uuid)))]
                    (let [k (str "simmis.pending." (:actor @link))]
                      (if-not (save! js/sessionStorage k cmd)
                        (swap! state assoc-in [:enquiries :error] :storage)
                        (do
                          (swap! state update :enquiries assoc :pending cmd :sending? true :error nil)
                          ((:send! transport) (:token @link) cmd
                           (fn [result]
                             (swap! state update :enquiries q/complete cmd result)
                             (when-not (get-in @state [:enquiries :pending])
                               (save! js/sessionStorage k nil))
                             (when (:error result) (refresh!)))))))))))
            (act! [action source]
              (let [{:keys [waiting working? origin]} (:enquiries @state)
                    pane (or source origin
                             (when (#{:create-room :create-memory} (:op action))
                               (layout/focused (:layout @state))))
                    token (:token @link)
                    k (str "simmis.team." (:actor @link))
                    cmd (or waiting (cond-> action
                                      (and (not= :import (:op action)) (nil? (:command action))) (assoc :command (str (random-uuid)))))]
                (when (and (not working?) (if waiting (= action :retry) (map? action)))
                  (if-not (save! js/sessionStorage k cmd)
                    (swap! state assoc-in [:enquiries :issue] :storage)
                    (do
                      (swap! state update :enquiries assoc :working? true :waiting cmd :origin pane
                            :submitted-draft (if waiting (get-in @state [:enquiries :submitted-draft])
                                               (get-in @state [:enquiries :drafts pane :draft-id]))
                            :submitted-editor (if waiting (get-in @state [:enquiries :submitted-editor])
                                                 (get-in @state [:enquiries :editors pane])) :issue nil :recovered nil)
                      ((:send! transport) token cmd
                       (fn [{:keys [error] :as reply}]
                         (let [unknown? (and error (not (#{:invalid :denied :conflict :stale :paused :busy :limit :missing
                                                          :invalid-value :invalid-record :required :orphaned-value :invalid-list
                                                          :migration-required :invalid-id :invalid-field :invalid-identity} error)))]
                           (when-not unknown? (save! js/sessionStorage k nil))
                           (let [attached (get-in @state [:enquiries :origin])]
                             (swap! state update :enquiries session/finish-command cmd reply unknown?)
                             (when (and attached (not error) (session/file-writes (:op cmd))
                                        (not= (:path cmd) (:path (layout/resource attached))))
                               (when (and (not (get-in @state [:enquiries :editors attached]))
                                          (= attached (layout/focused (:layout @state))))
                                 (dispatch! [:follow attached {:path (:path cmd)}]))))
                           (when (and (not error) (#{:create-room :create-memory} (:op cmd)))
                             (swap! state assoc :creating nil :filter nil :created [(:command cmd) pane]))
                           (refresh!)))))))))
            (dispatch! [[op x y :as event]]
              (case op
                :login (do (swap! state assoc :busy? true :notice nil)
                           ((:login! transport) x
                            (fn [result]
                              (if (:token result) (enter! result)
                                (reset! state {:notice (if (= :signed-out (:error result))
                                                         "Check your email and password."
                                                         "The desktop is unavailable.")})))))
                :logout (do (save! js/sessionStorage signed-out-key true)
                            ((:logout! transport) (:token @link))
                            (clear!))
                :menu (swap! state update :menu? not)
                :layout (let [[old next] (swap-vals! state
                                            #(session/change-layout (dissoc % :menu?)
                                                                    layout/step (subvec event 1)))]
                          (when (not= (layout/focused (:layout old)) (layout/focused (:layout next)))
                            (.pushState js/history nil "" (layout/href (:layout next)))))
                :filter (swap! state assoc :filter x)
                :create (swap! state assoc :creating x)
                :tree (swap! state update :enquiries session/change-tree x y)
                :branch (do (dispatch! [:draft :parent x]) (dispatch! [:layout :open :campaigns]))
                :act (act! x y)
                :run-draft
                ;; Associate private receipts by command, never by matching
                ;; source text across identical cells or other REPL calls.
                (when-not (get-in @state [:enquiries :waiting])
                  (let [command (str (random-uuid))]
                    (swap! state update-in [:enquiries :cell-runs x]
                           #(vec (take 5 (cons [command (:cell y)] %))))
                    (act! {:op :repl :command command :room (layout/room x) :text (:code y)} x)))
                :cite (let [draft (get-in @state [:enquiries :drafts x])
                            text (str (when (seq (:text draft)) (str (:text draft) "\n")) y)]
                        (if (> (count text) 4000)
                          (swap! state assoc-in [:enquiries :issue] :limit)
                          (do (dispatch! [:draft x (assoc draft :text text)])
                              (dispatch! [:window x {}])
                              (dispatch! [:layout :open x]))))
                :follow (do (dispatch! [:layout :visit (layout/address x (dissoc y :id))])
                            (when (:id y)
                              (swap! state assoc-in [:enquiries :editors (layout/focused (:layout @state)) :jump]
                                     {:id (:id y) :token (str (random-uuid))})))
                :window (swap! state assoc-in [:enquiries :windows x] y)
                :editor (swap! state assoc-in [:enquiries :editors x] y)
                :preview-markdown
                (let [k [:enquiries :editors x :draft]
                      request (assoc (select-keys y [:path :text]) :op :preview-markdown)]
                  ((:send! transport) (:token @link) request
                   (fn [result]
                     ;; A late response cannot resurrect an editor or overwrite new input.
                     (when (= y (get-in @state k))
                       (swap! state update-in k
                              (fn [draft]
                                (if (:sections result)
                                  (-> draft (assoc :inline? true :preview (merge result (select-keys draft [:path :text])))
                                      (dissoc :selection :preview-error))
                                  (assoc draft :preview-error true))))))))
                :source (let [request (merge {:op :source :room (layout/room x)} y)]
                          (swap! state assoc-in [:enquiries :sources x] request)
                          ((:send! transport) (:token @link) request
                           (fn [result]
                             (when (= request (get-in @state [:enquiries :sources x]))
                               (swap! state assoc-in [:enquiries :sources x] result)))))
                :scorecard (swap! state assoc-in [:enquiries :scorecard-id] x)
                :draft (swap! state assoc-in [:enquiries :drafts x]
                              (if (map? y) (assoc y :draft-id (random-uuid)) y))
                :change (swap! state assoc-in [:enquiries :draft x] y)
                :edit (swap! state update :enquiries q/edit x)
                :inspect (do (dispatch! [:edit x]) (dispatch! [:layout :open :intake]))
                :refresh (refresh!)
                :send (send! x y)))
            (popstate [_] (when @link
                            (swap! state
                                   (fn [s]
                                     (session/change-layout s
                                       (fn [l]
                                         (if-let [directory (get-in s [:enquiries :directory])]
                                           (layout/reconcile (from-location l) directory (get-in s [:enquiries :owned]))
                                           (from-location l))))))
                            (.replaceState js/history nil "" (layout/href (:layout @state)))))]
      (add-watch state ::project
                 (fn [_ _ old next]
                   ;; React to eligibility changes as well as keystrokes. A
                   ;; previous write can finish while this pane is still dirty.
                   (doseq [pane (distinct (concat (keys @timers) (layout/showing (:layout next))))]
                     (let [eligible (fn [s]
                                      (let [{:keys [id text]} (get-in s [:enquiries :editors pane :draft])]
                                        (when (and id (not (get-in s [:enquiries :issue])))
                                          (session/autosave-command s pane id text))))
                           cmd (eligible next)]
                       (when (not= cmd (eligible old))
                         (js/clearTimeout (get @timers pane))
                         (swap! timers dissoc pane)
                         (when cmd
                           (swap! timers assoc pane
                                  (js/setTimeout
                                   (fn []
                                     (swap! timers dissoc pane)
                                     (when (= cmd (eligible @state)) (act! cmd pane))) 1700))))))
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
                     (sp/write! projection (assoc next :items items)))))
      (let [root (sp/with-world world (sp/spin
                     (let [s (iv/get-new (sp/track projection))]
                       (if (:items s)
                         (el/div {:class "workspace-root"} (sp/await (shell/view s dispatch!)))
                         (disconnected s dispatch!)))))
            mount (render/render! (.getElementById js/document "app") root
                                  (browser/make-dom-discharge js/document) {:world world})
            dispose! (fn dispose! [event]
                       (when-not (.-persisted event)
                         (.removeEventListener js/window "pagehide" dispose!)
                         (.removeEventListener js/window "popstate" popstate)
                         ((:stop! transport))
                         (doseq [timer (vals @timers)] (js/clearTimeout timer))
                         (remove-watch state ::project)
                         (render/unmount! mount)
                         (sp/release! root)
                         (sp/release! projection)
                         (sp/release-world! world)))]
        (.addEventListener js/window "popstate" popstate)
        (.addEventListener js/window "pagehide" dispose!)
        (if-let [session (read-item js/sessionStorage session-key)]
          (enter! session)
          (when (and dev-reviewer (not (read-item js/sessionStorage signed-out-key)))
            (dispatch! [:login {:dev-reviewer dev-reviewer}])))))))
