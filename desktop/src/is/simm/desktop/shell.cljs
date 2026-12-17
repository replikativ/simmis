(ns is.simm.desktop.shell
  "Desktop chrome. The session owns navigation, persistence and subscriptions."
  (:require [is.simm.desktop.layout :as layout]
            [is.simm.desktop.separator :as separator]
            [is.simm.desktop.navigation :as nav]
            [clojure.string :as str]
            [is.simm.desktop.panes :as panes]
            [org.replikativ.spindel.dom.foreach :refer [ifor-each]]
            [org.replikativ.spindel.dom.elements :as el]))

(def ^:private titles {:intake "Intake" :history "History" :room "Team room" :memory "Memory"
                         :inbox "Inbox" :campaigns "Campaigns" :research "Research"})

(defn- icon [kind]
  (el/svg {:width "16" :height "16" :viewBox "0 0 24 24" :aria-hidden "true"
           :fill "none" :stroke "currentColor" :stroke-width "1.7"
           :stroke-linecap "round" :stroke-linejoin "round"}
    (el/element :path
      {:d (case kind
            :intake "M4 4h16v16H4z M4 13h5l1 3h4l1-3h5 M12 7v5m-3-3 3 3 3-3"
            :history "M3 10a9 9 0 1 1 1 7 M3 4v6h6 M12 7v5l4 2"
            :inbox "M3 5h18v14H3z M3 6l9 7 9-7"
            :room "M3 4h18v13H9l-5 4v-4H3z M7 9h10 M7 13h6"
            :memory "M5 3h14v18H5z M8 7h8 M8 11h8 M8 15h4"
            :campaigns "M3 4v16h18 M7 16v-4 M12 16V6 M17 16V9"
            :research "M5 5v14 M5 15Q17 15 17 6 M2 3h6v4H2z M14 2h6v4h-6z"
            :duplicate "M8 8h12v12H8z M4 14V4h10"
            :pin "M8 3h8l-1 8 3 3v1H6v-1l3-3z M12 15v6"
            :close "M6 6l12 12M6 18 18 6"
            :split "M3 4h18v16H3z M12 4v16"
            :join "M3 4h18v16H3z M3 9h18"
            :swap "M3 8h18l-4-4 M21 16H3l4 4"
            :theme "M12 3a9 9 0 1 0 0 18 9 9 0 1 0 0-18 M12 3v18")})))

(defn- title [names tab]
  (or (nav/label names tab) (titles (layout/kind tab))))

(defn- destination [layout names dispatch! tab]
  (let [active (layout/focused layout)
        active? (= tab (if (layout/room active) (assoc active 2 0) active))]
    (el/a {:key (layout/route tab) :href (layout/link tab) :aria-label (title names tab)
           :class (str "nav-item" (when active? " active"))
           :aria-current (when active? "page")
           :title (str (title names tab) " · Shift-click to open alongside")
           :on-click (fn [e]
                       (when-not (or (.-ctrlKey e) (.-metaKey e) (.-altKey e))
                         (.preventDefault e)
                         (dispatch! [:layout (if (.-shiftKey e) :alongside :open) tab])))}
      (icon (layout/kind tab))
      (el/span {} (title names tab)))))

(defn- sidebar [{:keys [layout status actor notice] :as state} dispatch!]
  (let [[label tone] (case status
                       :online ["Online" "connected"]
                       :offline ["Offline" "disconnected"]
                       ["Connecting" "connecting"])]
    (el/aside {:class (str "nav-sidebar" (when (:menu? state) " menu-open"))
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
        (el/div {:class "nav-title"} "Perspectives")
        (let [link #(destination layout (get-in state [:enquiries :names]) dispatch! %)]
          (el/div {} (mapv link layout/perspectives) (nav/tree state dispatch! link))))
      (when (seq notice)
        (el/div {:class "shell-notice" :role "alert"} notice))
      (el/div {:class "shell-account"}
        (el/span {:class "shell-actor" :title actor} actor)
        (el/button {:on-click (fn [_] (dispatch! [:logout]))} "Sign out"))
      (el/div {:class "nav-footer"}
        (el/div {:role "status" :class (str "nav-status nav-status--" tone)}
          (el/span {:class "nav-status-dot"})
          (el/span {:class "nav-status-text"} label))
        (el/button {:class "shell-theme" :title "Change theme"
                    :on-click (fn [_] (dispatch! [:layout :theme]))}
          (icon :theme)
          (case (:theme layout) :light "Light" :dark "Dark" "System"))))))

(defn- tool [icon-key label action]
  (el/button {:class (str "shell-tool shell-" (name icon-key))
              :aria-label label :title label :on-click (fn [_] (action))}
    (icon icon-key)))

(def drag-type "application/x-simmis-pane")

(defn- tab [{:keys [pins columns] :as layout} names i selected k dispatch!]
  (let [tabs (layout/tabs layout)
        label (title names k)
        pinned? (contains? pins k)]
    (el/div {:key (layout/route k) :draggable "true"
             :on-dragstart #(.setData (.-dataTransfer %) drag-type (layout/route k))
             :on-dragover #(.preventDefault %)
             :on-drop (fn [e]
                        (.preventDefault e)
                        (let [route (.getData (.-dataTransfer e) drag-type)]
                          (when-let [source (some #(when (= route (layout/route %)) %) tabs)]
                            (dispatch! [:layout :exchange source k]))))
             :class (str "tab" (when (= k selected) " active") (when pinned? " pinned"))}
      (el/button {:class "tab-title" :aria-pressed (str (= k selected))
                  :on-click (fn [_] (dispatch! [:layout :open k]))}
        label)
      (when (> (count columns) 1)
        (tool :swap (str "Move " label " to next column")
              #(dispatch! [:layout :move k (mod (inc i) (count columns))])))
      (when (layout/room k)
        (tool :duplicate (str "Duplicate " label) #(dispatch! [:layout :duplicate k])))
      (tool :pin (str (if pinned? "Unpin " "Pin ") label) #(dispatch! [:layout :pin k]))
      (when (and (> (count tabs) 1) (not pinned?))
        (tool :close (str "Close " label) #(dispatch! [:layout :close k]))))))

(defn- divider [cuts i dispatch!]
  (separator/control (if (zero? i) "Left column width" "Middle column boundary")
                     true (nth cuts i) (+ 20 (get cuts (dec i) 0)) (- (get cuts (inc i) 100) 20)
                     #(dispatch! [:layout :width i %])))

(defn- column [{:keys [columns focus] :as layout} names i dispatch! data]
  (let [{:keys [tabs selected]} (nth columns i)
        n (count columns)]
    (el/section {:aria-label (title names selected)
                 :class (str "column" (when (= i focus) " active"))}
      (el/div {:class "tab-bar"}
        (mapv #(tab layout names i selected % dispatch!) tabs)
        (when (zero? i)
          (el/div {:class "shell-tools"}
            (when (> n 1)
              (tool :swap "Swap columns" #(dispatch! [:layout :swap])))
            (when (and (< n 3) (or (layout/room (layout/focused layout))
                                      (> (count (:tabs (nth columns focus))) 1)))
              (tool :split "Split columns" #(dispatch! [:layout :split])))
            (when (> n 1) (tool :join "Join columns" #(dispatch! [:layout :join]))))))
      (el/div {:class "column-content" :key (layout/route selected)
               :on-pointerdown (fn [_] (when (not= i focus) (dispatch! [:layout :open selected])))
               :on-focusin (fn [_] (when (not= i focus) (dispatch! [:layout :open selected])))}
        (panes/view data dispatch! selected)))))

(defn view [{:keys [layout items] :as state} dispatch!]
  (el/component
    (let [cuts (:cuts layout)
          sizes (map (fn [[a b]] (str "minmax(0," (- b a) "fr)"))
                     (partition 2 1 (concat [0] cuts [100])))]
      (el/div {:class "app-shell app-shell--chromeless room-desktop"}
        (sidebar state dispatch!)
        (el/main {:class (str "columns-container" (when (seq cuts) " shell-split"))
                  :style {:--stacks (str/join " 0 " sizes)}}
          (ifor-each :key items
            (fn [item]
              (if (:cuts item)
                (divider (:cuts item) (:index item) dispatch!)
                (column (:layout item) (:names item) (:index item) dispatch! (:data item))))))))))
