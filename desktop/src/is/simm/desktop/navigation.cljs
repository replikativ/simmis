(ns is.simm.desktop.navigation
  "Present only the server-admitted paths. The same Memory may be reachable
   through several rooms, with a different ceiling at each attachment."
  (:require [is.simm.desktop.layout :as layout]
            [is.simm.desktop.explorer :as explorer]
            [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(defn room-info [directory id] (some #(when (= id (:id %)) %) directory))
(defn paths [directory]
  (for [{:keys [id title memories personal?]} directory m memories]
    (assoc m :personal? personal? :room id :room-title title :pane (layout/attachment id m))))

(defn labels [directory owned]
  (into (into (into {} (map (fn [m] [(layout/attachment "owned" m) (:title m)]) owned)) (map (fn [{:keys [id title]}] [(layout/pane :room id) title])) directory)
        (map (fn [{:keys [pane title read-only? room-title]}]
               [pane (str title (when read-only? (str " · " room-title)))]))
        (paths directory)))

(defn created-tab [names id]
  (some (fn [tab]
          (when (case (layout/kind tab)
                  :room (= id (layout/room tab))
                  :memory (and (= "owned" (layout/room tab)) (= id (second (layout/document tab))))
                  false)
            tab))
        (keys names)))

(defn label [names tab]
  (when-let [title (and (layout/room tab) (get names (assoc (layout/base tab) 2 0)))]
    (str (cond (:anchor (layout/resource tab)) (str "Message · " title)
               (:execution (layout/resource tab)) (str "Execution · " title)
               (layout/thread tab) (str "Thread · " title)
               (:path (layout/resource tab)) (str (last (str/split (:path (layout/resource tab)) #"/"))
                                                (when (:revision (layout/resource tab)) " · history"))
               :else title) (when (pos? (nth tab 2)) (str " · " (inc (nth tab 2)))))))

(defn- group [label items]
  (el/details {:class "directory-group" :open true :key label}
    (el/summary {} label)
    items))

(defn- nested [items render]
  (let [children (group-by :parent items)]
    (letfn [(branch [{:keys [id] :as item}]
              (el/div {:key id}
                (render item)
                (when-let [sub (children id)]
                  (el/div {:class "room-children"} (mapv branch sub)))))]
      (mapv branch (children nil)))))

(defn- create [dispatch! version waiting op parents creating]
  (let [room? (= op :create-room)
        label (if room? "Room name" "Memory name")]
    (el/div {:class "directory-create" :key (name op)}
      (el/button {:class "add-root" :on-click #(dispatch! [:create [op nil]])}
        (if room? "+ Add team" "+ Add memory"))
      (when (= op (first creating))
       (el/form {:key (str (second creating)) :on-submit
                (fn [e]
                  (.preventDefault e)
                  (let [form (.-currentTarget e)
                        parent (.-value (.querySelector form "select"))
                        title (str/trim (.-value (.querySelector form "input")))]
                    (when (and (seq title) (not waiting))
                      (dispatch! [:act (cond-> {:op op :title title :basis version}
                                         (seq parent) (assoc :parent parent))]))))}
        (el/element :input {:required true :maxlength 80 :placeholder label :aria-label label})
        (el/element :select {:aria-label (if room? "Parent room" "Parent Memory")}
          (el/element :option {:value "" :selected (nil? (second creating))} "Top level")
          (mapv (fn [{:keys [id title]}] (el/element :option {:key id :value id :selected (= id (second creating))} title)) parents))
        (el/span {} "Private even when nested")
        (el/button {:type "submit" :disabled (boolean waiting)} (if room? "Create room" "Create Memory"))
        (el/button {:type "button" :on-click #(dispatch! [:create nil])} "Cancel"))))))

(defn tree [{:keys [enquiries creating] query :filter} dispatch! link]
  (let [{:keys [directory owned version waiting actions working? issue]} enquiries
        matches? #(str/includes? (str/lower-case %) (str/lower-case (or query "")))
        all (paths directory)
        shares (group-by :id (filter :read-only? all))
        roots (into (filterv :native? all) (mapv #(assoc % :pane (layout/attachment "owned" %)) owned))
        section
        (fn [title op items]
          (let [can? (and version (some #{(str "simmis_" (name op))} actions))
                render (fn [{:keys [id title pane personal?]}]
                         (let [expanded (get-in enquiries [:trees pane])
                               open? (:open? expanded)]
                           (el/div {:key id}
                             (el/div {:class "directory-row"}
                               (when pane
                                 (el/button {:class "branch-toggle" :aria-expanded (boolean open?)
                                             :aria-label (str "Browse " title)
                                             :on-click #(dispatch! [:tree pane (assoc expanded :open? (not open?))])}
                                   (if open? "▾" "▸")))
                               (link (or pane (layout/pane :room id)))
                               (when (and can? (not personal?))
                                 (el/button {:class "add-child" :title (str "Add child under " title)
                                             :aria-label (str "Add child under " title)
                                             :on-click #(dispatch! [:create [op id]])} "+")))
                             (when pane
                               (el/div {:class "memory-routes"}
                                 (mapv #(link (:pane %)) (get shares id))))
                             (when open? (explorer/view enquiries pane title dispatch!)))))]
            (group title
                   (el/div {}
                     (if (str/blank? query) (nested items render)
                         (mapv render (filterv #(matches? (:title %)) items)))
                     (when can? (create dispatch! version waiting op (remove :personal? items) creating))))))]
    (el/div {:class "directory"}
      (el/element :input {:type "search" :placeholder "Find a team or memory" :aria-label "Find a room or memory"
                          :value (or query "") :on-input #(dispatch! [:filter (.. % -target -value)])})
      (when (and waiting (not working?) (#{:create-room :create-memory :link-memory} (:op waiting)))
        (el/button {:on-click #(dispatch! [:act :retry])} "Retry directory change"))
      (when (and issue (not waiting))
        (el/p {:role "alert"} (str "Action refused · " (name issue))))
      (section "Teams" :create-room directory)
      (section "Memory" :create-memory roots)
      (let [other (filterv (complement (set (map :id roots))) (keys shares))]
        (when (seq other)
          (group "Shared with you" (mapv #(link (:pane %)) (into [] (mapcat shares) other))))))))

(defn links [{:keys [directory owned pane version waiting]} dispatch!]
  (let [id (layout/room pane)
        {:keys [memories]} (room-info directory id)
        editable? (and (not (:personal? (room-info directory id))) version (not= id "team"))
        change (fn [mode m label]
                 (el/button {:class "path-action" :disabled (boolean waiting)
                             :on-click #(dispatch! [:act {:op :link-memory :mode mode :memory m
                                                          :destination id :basis version}])} label))]
    (el/div {:class "memory-links"}
      (el/strong {} "Attached memories")
      (mapv (fn [{source :id :keys [title default? read-only?] :as m}]
              (el/div {:class "path-row" :key source}
                (el/button {:class "path-name" :on-click #(dispatch! [:layout :open (layout/attachment id m)])}
                  title)
                (when default? (el/span {} "Default"))
                (when read-only? (el/span {} "Read only"))
                (when (and editable? (not default?)) (change "default" source (str "Use " title " by default")))
                (when (and editable? read-only?) (change "detach" source (str "Detach " title)))))
            memories)
      (when editable?
        (el/p {:class "memory-disclosure"}
          "Agents in this room can read attached memories and send what they read, including titles and folder names, to their model provider."))
      (when editable?
        (mapv (fn [{source :native :keys [title]}]
                (when-not (some #(= source (:id %)) memories)
                  (change "attach" source (str "Attach from " title " · read only"))))
              (concat (remove :personal? directory) (map #(assoc % :native (:id %)) owned)))))))
