(ns is.simm.desktop.shell
  "Desktop chrome. The session owns navigation, persistence and subscriptions."
  (:require [is.simm.desktop.layout :as layout]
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

(defn- title [tab]
  (let [k (layout/kind tab)
        label (if (= "studio" (layout/room tab))
                (if (= k :room) "Research studio" "Studio notes")
                (titles k))]
    (if (and (layout/room tab) (pos? (last tab))) (str label " · " (inc (last tab))) label)))

(defn- destination [layout dispatch! tab]
  (let [active (layout/focused layout)
        active? (and (= (layout/kind tab) (layout/kind active))
                     (= (layout/room tab) (layout/room active)))]
    (el/a {:key (layout/route tab) :href (layout/href {:active tab})
           :class (str "nav-item" (when active? " active"))
           :aria-current (when active? "page")
           :on-click (fn [e]
                       (when-not (or (.-ctrlKey e) (.-metaKey e) (.-altKey e) (.-shiftKey e))
                         (.preventDefault e)
                         (dispatch! [:layout :open tab])))}
      (icon (layout/kind tab))
      (el/span {} (title tab)))))

(defn- sidebar [{:keys [layout status actor notice] :as state} dispatch!]
  (let [[label tone] (case status
                       :online ["Online" "connected"]
                       :offline ["Offline" "disconnected"]
                       ["Connecting" "connecting"])]
    (el/aside {:class "nav-sidebar"}
      (el/div {:class "nav-header"}
        (el/div {:class "nav-logo"}
          (el/img {:src "/logo.png" :class "nav-logo-svg" :alt ""})
          (el/span {:class "nav-logo-text"} "Simm.is")))
      (el/nav {:class "nav-content" :aria-label "Perspectives"}
        (el/div {:class "nav-title"} "Perspectives")
        (mapv #(destination layout dispatch! %) layout/perspectives)
        (mapv (fn [scope]
                (el/div {:key scope :class "shell-room"}
                  (el/div {:class "nav-title"} (if (= scope "team") "Legal team" "Private"))
                  (mapv #(destination layout dispatch! (layout/pane % scope)) [:room :memory])))
              (get-in state [:enquiries :rooms])))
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

(defn- tab [{:keys [tabs pins]} selected k dispatch!]
  (let [label (title k)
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
      (when (layout/room k)
        (tool :duplicate (str "Duplicate " label) #(dispatch! [:layout :duplicate k])))
      (tool :pin (str (if pinned? "Unpin " "Pin ") label) #(dispatch! [:layout :pin k]))
      (when (and (> (count tabs) 1) (not pinned?))
        (tool :close (str "Close " label) #(dispatch! [:layout :close k]))))))

(defn- divider [width dispatch!]
  (el/div {:class "shell-divider" :role "separator" :tabindex 0
           :aria-label "Left column width" :aria-orientation "vertical"
           :aria-valuenow width :aria-valuemin 25 :aria-valuemax 75
           :on-pointerdown (fn [e] (.setPointerCapture (.-currentTarget e) (.-pointerId e)))
           :on-pointermove
           (fn [e]
             (let [handle (.-currentTarget e)]
               (when (.hasPointerCapture handle (.-pointerId e))
                 (let [box (.getBoundingClientRect (.-parentElement handle))]
                   (dispatch! [:layout :width
                               (js/Math.round (* 100 (/ (- (.-clientX e) (.-left box))
                                                        (.-width box))))])))))
           :on-keydown (fn [e]
                         (when-let [change ({"ArrowLeft" -5 "ArrowRight" 5} (.-key e))]
                           (.preventDefault e)
                           (dispatch! [:layout :width (+ width change)])))}))

(defn- column [{:keys [tabs split? active] :as layout} selected first? dispatch! render-pane]
  (el/section {:key (if first? "first" "second") :aria-label (title selected)
               :class (str "column" (when (= selected active) " active"))}
    (el/div {:class "tab-bar"}
      (mapv #(tab layout selected % dispatch!) (if split? [selected] tabs))
      (when first?
        (el/div {:class "shell-tools"}
          (when split? (tool :swap "Swap columns" #(dispatch! [:layout :swap])))
          (tool (if split? :join :split) (if split? "Join columns" "Split columns")
                #(dispatch! [:layout :split])))))
    (el/div {:class "column-content" :key (layout/route selected)
             :on-pointerdown (fn [_]
                               (when (not= selected active)
                                 (dispatch! [:layout :open selected])))}
      (render-pane selected))))

(defn view [{:keys [layout] :as state} dispatch! render-pane]
  (let [{:keys [active width split? tabs]} layout]
    (el/div {:class "app-shell app-shell--chromeless room-desktop"}
      (sidebar state dispatch!)
      (el/main {:class (str "columns-container" (when split? " shell-split"))
                :style {:--left-width (str width "%")}}
        (column layout (if split? (first tabs) active) true dispatch! render-pane)
        (when split? (divider width dispatch!))
        (when split? (column layout (second tabs) false dispatch! render-pane))))))
