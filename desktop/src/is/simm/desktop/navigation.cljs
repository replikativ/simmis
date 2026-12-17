(ns is.simm.desktop.navigation
  "Present only the server-admitted paths. The same Memory may be reachable
   through several rooms, with a different ceiling at each attachment."
  (:require [is.simm.desktop.layout :as layout]
            [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(defn room-info [directory id] (some #(when (= id (:id %)) %) directory))
(defn paths [directory]
  (for [{:keys [id title memories]} directory m memories]
    (assoc m :room id :room-title title :pane (layout/attachment id m))))

(defn labels [directory owned]
  (into (into (into {} (map (fn [m] [(layout/attachment "owned" m) (:title m)]) owned)) (map (fn [{:keys [id title]}] [(layout/pane :room id) title])) directory)
        (map (fn [{:keys [pane title read-only? room-title]}]
               [pane (str title (when read-only? (str " · " room-title)))]))
        (paths directory)))

(defn label [names tab]
  (when-let [title (and (layout/room tab) (get names (assoc tab 2 0)))]
    (str title (when (pos? (nth tab 2)) (str " · " (inc (nth tab 2)))))))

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

(defn- create [dispatch! version waiting op parents]
  (let [room? (= op :create-room)
        label (if room? "Room name" "Memory name")]
    (el/details {:class "directory-create" :key (name op)}
      (el/summary {} (if room? "+ New private room" "+ New Memory"))
      (el/form {:on-submit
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
          (el/element :option {:value ""} "Top level")
          (mapv (fn [{:keys [id title]}] (el/element :option {:key id :value id} title)) parents))
        (el/span {} "Private even when nested")
        (el/button {:type "submit" :disabled (boolean waiting)} (if room? "Create room" "Create Memory"))))))

(defn tree [{:keys [enquiries] query :filter} dispatch! link]
  (let [{:keys [directory owned names version waiting actions working? issue]} enquiries
        matches? #(str/includes? (str/lower-case %) (str/lower-case (or query "")))
        rooms (for [{:keys [id title]} directory :when (matches? title)]
                (link (layout/pane :room id)))]
    (el/div {:class "directory"}
      (el/element :input {:type "search" :placeholder "Find a room or memory" :aria-label "Find a room or memory"
                          :value (or query "") :on-input #(dispatch! [:filter (.. % -target -value)])})
      (when (and waiting (not working?) (#{:create-room :create-memory :link-memory} (:op waiting)))
        (el/button {:on-click #(dispatch! [:act :retry])} "Retry directory change"))
      (when (and issue (not waiting))
        (el/p {:role "alert"} (str "Action refused · " (name issue))))
      (group "Rooms" (if (str/blank? query) (nested directory #(link (layout/pane :room (:id %)))) (vec rooms)))
      (let [roots (into (filterv :native? (paths directory))
                        (mapv #(assoc % :pane (layout/attachment "owned" %)) owned))]
        (group "Memories"
               (if (str/blank? query)
                 (nested roots #(link (:pane %)))
                 (mapv #(link (:pane %)) (filterv #(matches? (:title %)) roots)))))
      (let [shares (filterv #(and (:read-only? %) (matches? (label names (:pane %)))) (paths directory))]
        (when (seq shares) (group "Room links" (mapv #(link (:pane %)) shares))))
      (when (and version (some #{"simmis_create-room"} actions))
        (create dispatch! version waiting :create-room directory))
      (when (and version (some #{"simmis_create-memory"} actions))
        (create dispatch! version waiting :create-memory
                (concat owned (filter :native? (paths directory))))))))

(defn links [{:keys [directory owned pane version waiting]} dispatch!]
  (let [id (layout/room pane)
        {:keys [memories]} (room-info directory id)
        editable? (and version (not= id "team"))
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
        (mapv (fn [{source :native :keys [title]}]
                (when-not (some #(= source (:id %)) memories)
                  (change "attach" source (str "Attach from " title " · read only"))))
              (concat directory (map #(assoc % :native (:id %)) owned)))))))
