(ns is.simm.desktop.workspace.navigation
  "Present only the server-admitted paths. The same Memory may be reachable
   through several rooms, with a different ceiling at each attachment."
  (:require [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.memory.collections :as collections]
            [is.simm.desktop.ui.command-status :as status]
            [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.ui.icons :as icons]
            [is.simm.desktop.memory.explorer :as explorer]
            [clojure.string :as str]
            [is.simm.desktop.ui.routes :as routes]
            [org.replikativ.spindel.dom.elements :as el]))

(defn room-info [directory id] (some #(when (= id (:id %)) %) directory))
(defn paths [directory]
  (for [{:keys [id title memories personal?]} directory m memories]
    (assoc m :personal? personal? :room id :room-title title :pane (layout/attachment id m))))

(defn mount
  "A room in which this person can open a Memory, with its generation there. It
   is `room` if possible. One of `owned` Memories also opens without a room."
  [directory owned room memory]
  (let [in (fn [{:keys [id memories]}]
             (some #(when (= memory (:id %)) {:room id :memory memory :generation (:generation %) :pane (layout/attachment id %)})
                   memories))]
    (or (in (room-info directory room)) (some in directory)
        (some #(when (= memory (:id %)) {:memory memory :generation (:generation %) :pane (layout/attachment "owned" %)}) owned))))

(defn labels
  "The title of every place by its tab."
  [directory owned proposals]
  (into {} cat
        [(map (fn [m] [(layout/attachment "owned" m) (:title m)]) owned)
         (map (fn [{:keys [id title]}] [(layout/pane :room id) title]) directory)
         (map (fn [{:keys [pane title native? room-title]}]
                [pane (str title (cond (not native?) (str " · " room-title)
                                       (= title room-title) " · Memory"))])
              (paths directory))
         (map (fn [{:keys [memory id title]}] [(layout/proposal-tab memory id) title]) proposals)]))

(defn created-tab [names id]
  (some (fn [tab]
          (when (case (layout/kind tab)
                  :room (= id (layout/room tab))
                  :memory (and (= "owned" (layout/room tab)) (= id (second (layout/document tab))))
                  false)
            tab))
        (keys names)))

(defn- in-draft [names tab title]
  (when-let [id (layout/draft tab)]
    (str (if-let [path (:path (layout/resource tab))] (or (get names tab) (collections/file-label path)) title) " · "
         (or (some (fn [[k title]] (when (and (= :proposal (layout/kind k)) (= id (:proposal (layout/proposal k)))) title)) names)
             (if (= "new" id) "New draft" "Draft")))))

(defn label [names tab]
  (when-let [title (get names (when (vector? tab) (assoc (layout/base tab) 2 0)))]
    (str (cond (:settings (layout/resource tab)) (str title " · Settings")
               (:anchor (layout/resource tab)) (str "Message · " title)
               (:execution (layout/resource tab)) (str "Execution · " title)
               (layout/thread tab) (str "Thread · " title)
               (layout/draft tab) (in-draft names tab title)
               (:path (layout/resource tab)) (str (or (get names tab) (collections/file-label (:path (layout/resource tab))))
                                                (when (:revision (layout/resource tab)) " · history"))
               (:revision (layout/resource tab)) (str title " · " (subs (:revision (layout/resource tab)) 0 7))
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

(defn- create [dispatch! waiting op parents creating {:keys [room-model catalog]}]
  (let [room? (= op :create-room)
        label (if room? "Room name" "Memory name")]
    (el/div {:class "directory-create" :key (name op)}
      (el/button {:class "add-root" :on-click #(dispatch! [:create [op nil]])}
        (if room? "+ Add room" "+ Add memory"))
      (when (= op (first creating))
       (el/form {:key (str (second creating)) :on-submit
                (fn [e]
                  (.preventDefault e)
                  (let [form (.-currentTarget e)
                        parent (.-value (.querySelector form "select"))
                        title (str/trim (.-value (.querySelector form "input")))]
                    (when (and (seq title) (not waiting))
                      (dispatch! [:act (cond-> {:op op :title title}
                                         (seq parent) (assoc :parent parent))]))))}
        (el/element :input {:required true :maxlength 80 :placeholder label :aria-label label})
        (el/element :select {:aria-label (if room? "Parent room" "Parent Memory")}
          (el/element :option {:value "" :selected (nil? (second creating))} "Top level")
          (mapv (fn [{:keys [id title]}] (el/element :option {:key id :value id :selected (= id (second creating))} title)) parents))
        (el/span {} "Private even when nested")
        (when-let [notice (when room? (routes/notice catalog room-model))]
          (el/span {} notice))
        (el/button {:type "submit" :disabled (boolean waiting)} (if room? "Create room" "Create Memory"))
        (el/button {:type "button" :on-click #(dispatch! [:create nil])} "Cancel"))))))

(defn tree [{:keys [enquiries creating related] query :filter} dispatch! link]
  (let [{:keys [directory owned version waiting actions working? issue]} enquiries
        matches? #(str/includes? (str/lower-case %) (str/lower-case (or query "")))
        all (paths directory)
        paired (or (:pair-hover related) (:pair-focus related))
        shares (group-by :id (remove :native? all))
        roots (into (filterv :native? all) (mapv #(assoc % :pane (layout/attachment "owned" %)) owned))
        section
        (fn [title op items]
          (let [can? (and version (some #{(str "simmis_" (name op))} actions))
                render (fn [{:keys [id title pane personal? native native? room] :as item}]
                         (let [conversation? (layout/conversation-memory? item)
                               expanded (get-in enquiries [:trees pane])
                               open? (and (not conversation?) (:open? expanded))
                               peer (cond native (layout/pane :memory id)
                                          native? (layout/pane :room room))
                               self (or pane (layout/pane :room id))
                               [memory path] (or (:hover related) (:focus related))
                               target (when (and pane (= id memory))
                                        (explorer/visible-target enquiries pane path))]
                           (el/div {:key id}
                             (el/div {:class (str "directory-row" (when (or (= :root target) (= self paired)) " related-resource"))
                                      :on-pointerenter #(dispatch! [:related :pair-hover peer])
                                      :on-pointerleave #(dispatch! [:related :pair-hover nil])}
                               (when (and pane (not conversation?))
                                 (el/button {:class "branch-toggle" :aria-expanded (boolean open?)
                                             :aria-label (str "Browse " title)
                                             :on-click #(dispatch! [:tree pane (assoc expanded :open? (not open?))])}
                                   (if open? "▾" "▸")))
                               (link self title peer)
                               (when (and can? (not personal?) (not conversation?))
                                 (el/button {:class "add-child" :title (str (if pane "Add child Memory under " "Add child under ") title)
                                             :aria-label (str (if pane "Add child Memory under " "Add child under ") title)
                                             :on-click #(dispatch! [:create [op id]])} "+")))
                             (when pane
                               (el/div {:class "memory-routes"}
                                 (mapv #(link (:pane %)) (get shares id))))
                             (when open? (explorer/view enquiries pane title target dispatch!)))))]
            (group title
                   (el/div {}
                     (if (str/blank? query) (nested items render)
                         (mapv render (filterv #(or (matches? (:title %))
                                                   (some-> (:room-title %) matches?)
                                                   (some (fn [m] (and (:native? m) (matches? (:title m))))
                                                         (:memories %))) items)))
                     (when can? (create dispatch! waiting op (filterv #(not (or (:personal? %) (layout/conversation-memory? %))) items) creating (select-keys enquiries [:room-model :catalog])))))))]
    (el/div {:class "directory"}
      (when (and waiting (not working?) (#{:create-room :create-memory :rename-memory :link-memory} (:op waiting)))
        (el/button {:on-click #(dispatch! [:act :retry])} "Retry directory change"))
      (when (and issue (not waiting))
        (el/p {:role "alert"} (status/issue-label issue)))
      (section "Rooms" :create-room directory)
      (section "Memory" :create-memory roots)
      (let [other (filterv (complement (set (map :id roots))) (keys shares))]
        (when (seq other)
          (group "Shared with you" (mapv #(link (:pane %)) (into [] (mapcat shares) other))))))))

(def permissions [["read" "Read only"] ["propose" "Propose"] ["write" "Write"]])

(def permission-label (into {} permissions))

(defn access-label [{:keys [permission native? default?]}]
  (str/join " · " (remove nil? [(when native? "Project")
                                (when default? "Default")
                                (permission-label permission)])))

(defn- permission-select [label value disabled change!]
  (el/element :select
    {:aria-label label :disabled (boolean disabled)
     :on-change (fn [e]
                  (let [next (.. e -target -value)]
                    (set! (.. e -target -value) value)
                    (change! next)))}
    (mapv (fn [[k caption]]
            (el/element :option {:key k :value k :selected (= value k)} caption)) permissions)))

(defn- picker [{:keys [directory owned pane waiting editor]} attached change! dispatch!]
  (let [{:keys [query permission] :or {query "" permission "read"}} (:mount editor)
        update! #(dispatch! [:editor pane (assoc-in editor [:mount %1] %2)])
        choices (for [{:keys [id title]} (concat (filter #(and (:native? %) (:rename? %)) (paths directory)) (remove layout/conversation-memory? owned))
                      :when (and (not (attached id))
                                 (str/includes? (str/lower-case title) (str/lower-case query)))]
                  [id title])]
    (ui/add "Attach Memory"
      (el/div {:class "mount-picker"}
        (el/p {:class "memory-disclosure"}
          "Room members can read all files and history. Agents may send content to their model provider.")
        (el/div {:class "mount-search"}
          (el/input {:type "search" :placeholder "Find a Memory" :aria-label "Find a Memory"
                     :value query :on-input #(update! :query (.. % -target -value))})
          (permission-select "Attachment access" permission waiting #(update! :permission %)))
        (el/p {:class "memory-disclosure"}
          (case permission
            "write" "Members can edit files directly. Agents still need review."
            "propose" "Members can propose Markdown edits for owner review. Agents also work through proposals."
            "Members and agents can read this Memory."))
        (if (seq choices)
          (mapv (fn [[id title]]
                  (el/button {:key id :class "mount-choice" :disabled (boolean waiting)
                              :aria-label (str "Attach " title)
                              :on-click #(when (or (= "read" permission)
                                                   (js/confirm (str "Attach " title " with " (permission-label permission)
                                                                    " access for all room members?")))
                                           (change! "attach" id permission))}
                    (icons/icon :add) title)) choices)
          (el/p {} "No available Memories."))))))

(defn links [{:keys [directory pane waiting workspace] :as state} dispatch!]
  (let [id (layout/room pane)
        {:keys [memories manage-room?]} (room-info directory id)
        settings? (:settings (layout/resource pane))
        occupied? (seq (get-in workspace [:models :workspaces]))
        change! (fn [mode source permission]
                  (dispatch! [:act (cond-> {:op :link-memory :mode mode :memory source
                                            :destination id}
                                     permission (assoc :permission permission))]))]
    (el/div {:class "memory-links"}
      (if settings? (el/h3 {} "Memories") (el/strong {} "Attached memories"))
      (mapv (fn [{source :id :keys [title default? native? permission rename?] :as m}]
              ;; Its owner decides what this room may do with a Memory. The
              ;; room's owner decides what the room keeps and uses by default.
              (el/div {:class "path-row" :key source}
                (el/button {:class "path-name" :on-click #(dispatch! [:layout :open (layout/attachment id m)])}
                  (icons/icon :memory) title)
                (when native? (el/span {} "Project"))
                (when default? (el/span {} "Default"))
                (if (and settings? rename? (not native?))
                  (permission-select (str "Access to " title) permission (or waiting occupied?)
                                     #(when (js/confirm (str "Change access to " title " for everyone in this room? "
                                                             "Open attachments will close. Unsaved edits may be lost."))
                                        (change! "attach" source %)))
                  (el/span {} (permission-label permission)))
                (when (and settings? manage-room? (not default?))
                  (icons/tool :default (str "Use " title " by default") #(change! "default" source nil) waiting))
                (when (and settings? (or manage-room? rename?) (not native?))
                  (icons/tool :close (str "Detach " title)
                              #(when (js/confirm (str "Detach " title " for everyone in this room? Unsaved edits may be lost."))
                                 (change! "detach" source nil)) (or waiting occupied?)))))
            memories)
      (when settings?
        (if occupied?
          (el/p {} "Review outstanding work and refresh each agent workspace before changing attachments.")
          (picker state (set (map :id memories)) change! dispatch!))))))
