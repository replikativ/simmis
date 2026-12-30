(ns is.simm.desktop.workspace.shell
  "Desktop chrome. The session owns navigation, persistence and subscriptions."
  (:require [is.simm.desktop.workspace.tab-drag :as drag]
            [is.simm.desktop.workspace.preview :as preview]
            [is.simm.desktop.ui.icons :refer [icon tool]]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.ui.command-status :as command-status]
            [is.simm.desktop.ui.separator :as separator]
            [is.simm.desktop.workspace.navigation :as nav]
            [clojure.string :as str]
            [is.simm.desktop.workspace.panes :as panes]
            [org.replikativ.spindel.dom.foreach :refer [ifor-each]]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- title [names tab]
  (or (nav/label names tab) (layout/titles (layout/kind tab))))

(defn- hint [{:keys [directory pending owned]} tab]
  (let [room (nav/room-info directory (layout/room tab))
        memory (some #(when (= tab (layout/attachment (:id room) %)) %) (:memories room))]
    (case (layout/kind tab)
      :room (str (if (:personal? room) "Personal room" "Room") " · "
                 (count (:memories room)) (if (= 1 (count (:memories room))) " attached Memory" " attached Memories")
                 (when-let [m (some #(when (:default? %) %) (:memories room))]
                   (str "\nDefault · " (:title m))))
      :memory (cond room (str "Memory in " (:title room) "\n" (nav/access-label memory))
                    (layout/conversation-memory owned tab) "Private Memory · Read and search conversations"
                    :else "Personal Memory · Browse files and revisions")
      :proposals (str pending " awaiting review · Compare changes and see past decisions.")
      :history "Follow room events, branches and decisions over time."
      :accounting "Review journals, account balances and reporting periods."
      :feed "Browse updates across your rooms."
      :inbox "See what needs your attention."
      :issues "What has to be solved in your rooms, by whom and until when."
      "Open this perspective.")))

(defn- destination [layout {:keys [names pending] :as enquiries} dispatch! tab caption peer]
  (let [active (layout/focused layout)
        active? (= tab (cond (= :proposal (layout/kind active)) :proposals
                             (layout/room active) (assoc active 2 0)
                             :else active))]
    (el/a {:key (layout/route tab) :href (layout/link tab) :aria-label (title names tab)
           :class (str "nav-item" (when active? " active"))
           :on-focus #(when peer (dispatch! [:related :pair-focus peer]))
           :on-blur #(when peer (dispatch! [:related :pair-focus nil]))
           :aria-current (when active? "page")
           :data-peek (preview/tip (title names tab) (str (hint enquiries tab) "\nShift-click to open alongside"))
           :on-click (fn [e]
                       (when-not (or (.-ctrlKey e) (.-metaKey e) (.-altKey e))
                         (.preventDefault e)
                         (when (= :history tab)
                           (dispatch! [:editor :history {:source :calendar}]))
                         (dispatch! [:layout (if (.-shiftKey e) :alongside :open) tab])))}
      (icon (if (layout/conversation-memory (:owned enquiries) tab) :mail (layout/kind tab)))
      (el/span {} (or caption (title names tab)))
      (when (and (= tab :proposals) (pos? pending))
        (el/strong {:class "nav-count" :title "Waiting for your review"} (str pending))))))

(defn- filter-input! [^js box dispatch!]
  ;; Filtering changes the shape of the whole tree. Coalesce the typing
  ;; burst, and never publish from a previous session or a submitted form.
  (js/clearTimeout (.-simmisFilter box))
  (if (empty? (.-value box))
    (dispatch! [:filter nil])
    (set! (.-simmisFilter box)
          (js/setTimeout #(when (.-isConnected box) (dispatch! [:filter (.-value box)])) 120))))

(defn- sidebar [{:keys [layout status actor notice updated?] :as state} dispatch!]
  (let [management (get-in state [:enquiries :management])
        [label tone] (case status
                       :online ["Online" "connected"]
                       :offline ["Offline" "disconnected"]
                       ["Connecting" "connecting"])]
    (el/aside {:data-preview-rail "sidebar" :class (str "nav-sidebar" (when (:menu? state) " menu-open"))
               :on-keydown (fn [e]
                             (when (and (:menu? state) (= "Escape" (.-key e)))
                               (dispatch! [:menu])
                               (.focus (.querySelector (.-currentTarget e) ".menu-toggle"))))}
      (el/button {:class "menu-toggle" :aria-expanded (str (boolean (:menu? state)))
                  :on-click #(dispatch! [:menu])} (if (:menu? state) "Close menu" "Menu"))
      (el/div {:class "nav-header"}
        (el/div {:class "nav-logo"}
          (el/img {:src "/logo.png" :class "nav-logo-svg" :alt ""})
          (el/span {:class "nav-logo-text"} "Simm.is")))
      (el/nav {:class "nav-content" :aria-label "Perspectives"}
        (el/form {:class "nav-search"
                  :on-submit (fn [e]
                               (.preventDefault e)
                               (let [^js box (.querySelector (.-currentTarget e) "input")
                                     query (str/trim (.-value box))]
                                 (when (seq query)
                                   (js/clearTimeout (.-simmisFilter box))
                                   (set! (.-value box) "")
                                   (dispatch! [:editor :search {:query query}])
                                   (dispatch! [:filter nil])
                                   (dispatch! [:layout :open :search]))))}
          (el/span {:class "nav-search-icon"} (icon :search))
          (el/input {:type "search" :class "nav-search-input" :maxlength 128 :placeholder "Search · Enter for all"
                     :aria-label "Find a room or memory"
                     :on-commit (ui/search-draft (:filter state))
                     :on-input #(filter-input! (.-target %) dispatch!)}))
        (el/div {:class "nav-title"} "Perspectives")
        (let [link (fn [tab & [caption peer]]
                     (destination layout (:enquiries state) dispatch! tab caption peer))]
          (el/div {} (mapv link (get-in state [:enquiries :perspectives])) (nav/tree state dispatch! link))))
      (when (seq notice)
        (el/div {:class "shell-notice" :role "alert"} notice))
      (when updated?
        (el/div {:class "shell-notice" :role "status"}
          (el/p {} "Simmis was updated. Reload to use the new version. Send or save what you are writing first.")
          (el/button {:class "desk-action" :on-click #(.reload js/location)} "Reload")))
      (el/div {:class "shell-account"}
        (el/button {:class "shell-actor" :data-peek (preview/tip actor "Personal settings · Choose your desktop appearance.") :aria-label "Settings"
                    :on-click #(dispatch! [:layout :open :settings])}
          (icon :settings) (el/span {} actor))
        (el/button {:on-click (fn [_] (dispatch! [:logout]))} "Sign out"))
      (el/div {:class "nav-footer"}
        (el/div {:role "status" :tabindex 0
                 :data-peek (pr-str {:title (str label " · Desktop server") :connection true})
                 :class (str "nav-status nav-status--" tone)}
          (el/span {:class "nav-status-dot"})
          (el/span {:class "nav-status-text"} label))
        (when (management :organization)
          (preview/control :organization "People" "Invite people, manage their accounts and decide what is erased for good." #(dispatch! [:layout :open :organization])))
        (when (management :system)
          (preview/control :system "System settings" "Inspect what new rooms start with." #(dispatch! [:layout :open :system])))
        (el/button {:class "shell-theme" :aria-label "Change theme" :data-peek (preview/tip "Change theme" "Cycle between light, dark and system appearance.")
                    :on-click (fn [_] (dispatch! [:layout :theme]))}
          (icon :theme)
          (case (:theme layout) :light "Light" :dark "Dark" "Auto"))))))

(defn- copy-tab! [k]
  (let [dest (if (layout/room k) (assoc k 2 0) k)
        url (str js/location.origin js/location.pathname (layout/link dest))
        fallback #(js/prompt "Copy tab link" url)]
    (if-let [clipboard (.-clipboard js/navigator)]
      (-> (.writeText clipboard url) (.catch fallback))
      (fallback))))

(defn- open-actions! [e]
  (.preventDefault e)
  (let [tab (.closest (.-currentTarget e) ".tab")
        popup (.querySelector tab ".tab-actions")]
    (letfn [(show! []
              (when (.-isConnected tab)
                (.showPopover popup)
                (preview/place! tab popup)
                (.focus (.querySelector popup "button") #js {:preventScroll true})))]
      ;; Chromium on Linux sends contextmenu before pointerup, which
      ;; would immediately light-dismiss an already visible popover.
      (if (and (= "contextmenu" (.-type e)) (pos? (.-buttons e)))
        (.addEventListener js/window "pointerup" show! #js {:once true})
        (show!)))))

(defn- tab [{:keys [pins columns] :as layout} names i selected slot k dispatch!]
  (let [label (title names k)
        pinned? (contains? pins k)
        pin-label (str (if pinned? "Unpin " "Pin ") label)
        close? (and (next (layout/tabs layout)) (not pinned?))
        tabs (:tabs (nth columns i))
        commands (concat
                  [["Copy link" #(copy-tab! k)]]
                  (when (layout/room k)
                    [["Duplicate" #(dispatch! [:layout :duplicate k])]])
                  (when (pos? slot)
                    [["Move left" #(dispatch! [:layout :move k {:column i :slot (dec slot)}])]])
                  (when (< (inc slot) (count tabs))
                    [["Move right" #(dispatch! [:layout :move k {:column i :slot (+ slot 2)}])]])
                  (for [j (range (count columns)) :when (not= i j)]
                    [(str "Move to pane " (inc j)) #(dispatch! [:layout :move k {:column j}])])
                  (when (layout/can-split? layout k)
                    [["Split left" #(dispatch! [:layout :move k :left])]
                     ["Split right" #(dispatch! [:layout :move k :right])]])
                  [[(if pinned? "Unpin" "Pin") #(dispatch! [:layout :pin k])]]
                  (when close? [["Close" #(dispatch! [:layout :close k])]]))]
    (el/div {:key (layout/route k) :draggable "true" :data-tab-route (layout/route k)
             :on-contextmenu open-actions!
             :on-keydown (fn [e]
                           (when (or (= "ContextMenu" (.-key e))
                                     (and (.-shiftKey e) (= "F10" (.-key e))))
                             (open-actions! e)))
             :class (str "tab" (when (= k selected) " active") (when pinned? " pinned"))}
      (el/button {:class "tab-title" :aria-pressed (str (= k selected))
                  :aria-description "Drag to move. Double-click to close. Right-click or press Shift+F10 for tab actions."
                  ;; Counting clicks keeps a longer burst from closing the
                  ;; tab that moves under the pointer.
                  :on-dblclick (fn [e] (when (and close? (= 2 (.-detail e))) (dispatch! [:layout :close k])))
                  :on-click (fn [_] (dispatch! [:layout :open k]))}
        label)
      (el/button {:class "shell-tool shell-link" :aria-label (str "Copy link to " label)
                  :data-peek (preview/tip "Copy link" "Copy this destination without your pane layout. Access stays unchanged.")
                  :on-click (fn [_] (copy-tab! k))}
        (icon :link))
      (el/button {:class "shell-tool shell-pin" :aria-label pin-label :aria-pressed (str pinned?)
                  :data-peek (preview/tip pin-label (if pinned? "Allow closing this tab again."
                                                      "Protect against closing. The tab stays movable and live."))
                  :on-click #(dispatch! [:layout :pin k])}
        (icon :pin))
      (when close? (tool :close (str "Close " label) #(dispatch! [:layout :close k])))
      (el/button {:class "shell-tool tab-options" :aria-label (str "Tab actions for " label)
                  :on-click open-actions!} "⋯")
      (el/div {:class "control-preview tab-actions" :role "group" :popover "auto"
               :aria-label (str label " actions")
               :on-keydown (fn [e]
                             (when (= "Escape" (.-key e))
                               (.preventDefault e)
                               (let [popup (.-currentTarget e)]
                                 (.hidePopover popup)
                                 (.focus (.querySelector (.closest popup ".tab") ".tab-title")))))}
        (mapv (fn [[caption action]]
                (el/button {:key caption
                            :on-click (fn [e]
                                        (.hidePopover (.closest (.-currentTarget e) ".tab-actions"))
                                        (action))}
                  caption)) commands)))))

(defn- divider [cuts i dispatch!]
  (separator/control (if (zero? i) "Left column width" "Middle column boundary")
                     true (nth cuts i) (+ 20 (get cuts (dec i) 0)) (- (get cuts (inc i) 100) 20)
                     #(dispatch! [:layout :width i %])))

(defn- column [{:keys [columns focus] :as layout} names i dispatch! data]
  (el/component
    (let [{:keys [tabs selected]} (nth columns i)
          n (count columns)]
      (el/section {:data-stack (str i) :aria-label (title names selected)
                   :class (str "column" (when (= i focus) " active"))}
        (el/div {:class "tab-bar"}
          (mapv #(tab layout names i selected %1 %2 dispatch!) (range) tabs)
          (when (zero? i)
            (el/div {:class "shell-tools"}
              (el/span {:role "status" :class "operation-status"}
                (command-status/indicator (:attention data) dispatch!))
              (when (= n 2)
                (tool :swap "Swap columns" #(dispatch! [:layout :swap])))
              (when (and (< n 3) (or (layout/room (layout/focused layout))
                                        (> (count (:tabs (nth columns focus))) 1)))
                (tool :split "Split columns" #(dispatch! [:layout :split])))
              (when (> n 1) (tool :join "Join columns" #(dispatch! [:layout :join]))))))
        (el/div {:class "column-content" :key (layout/route selected)
                 :on-pointerdown (fn [_] (when (not= i focus) (dispatch! [:layout :open selected])))
                 :on-focusin (fn [_] (when (not= i focus) (dispatch! [:layout :open selected])))}
          (sp/await (panes/view data dispatch! selected)))))))

(defn view [{:keys [layout items composers] :as state} dispatch! marker]
  (el/component
    (let [cuts (:cuts layout)
          sizes (map (fn [[a b]] (str "minmax(0," (- b a) "fr)"))
                     (partition 2 1 (concat [0] cuts [100])))]
      (el/div {:class "app-shell app-shell--chromeless room-desktop"}
        (preview/surface)
        (sp/await (drag/marker marker))
        (ifor-each :actor [(:sidebar state)] (fn [item] (sidebar item dispatch!)))
        (el/main {:class (str "columns-container" (when (seq cuts) " shell-split"))
                  :style {:--stacks (str/join " 0 " sizes)}}
          (ifor-each :key items
            (fn [item]
              (if (:cuts item)
                (divider (:cuts item) (:index item) dispatch!)
                (column (:layout item) (:names item) (:index item) dispatch!
                        (assoc (:data item) :composer (get composers (get-in layout [:columns (:index item) :selected]))))))))))))
