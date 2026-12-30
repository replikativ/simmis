(ns is.simm.desktop.memory.explorer
  "One navigational state per access route. Only expanded branches subscribe."
  (:require [is.simm.desktop.memory.transfer :as transfer]
            [clojure.string :as str]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.ui.icons :as icons]
            [is.simm.desktop.sync.session :as session]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- below? [parent path]
  (or (= parent path) (str/starts-with? path (str parent "/"))))

(defn visible-target
  "Follow only currently displayed listings. Hover never opens or fetches a branch."
  [q pane path]
  (let [{:keys [open? focus search expanded]} (get-in q [:trees pane])
        requests (:rail q)]
    (loop [folder (if search :search (or focus "/")) best :root]
      (let [k (session/rail-key pane folder)
            {:keys [request data]} (get-in q [:browsers k])
            row (when (and open? request (= request (requests k)))
                  (some #(when (if (:folder? %) (below? (:path %) path) (= (:path %) path)) %)
                        (:files data)))]
        (cond
          (nil? row) best
          (and (:folder? row) (contains? expanded (:path row)) (not= folder (:path row)))
          (recur (:path row) (:path row))
          :else (:path row))))))

(defn view [q pane title target dispatch!]
  (let [{:keys [expanded query search focus pages] :as tree} (get-in q [:trees pane])
        requests (:rail q)
        change! #(dispatch! [:tree pane %])
        focus! #(change! (assoc tree :focus % :expanded #{} :pages {}))
        search! #(change! (assoc tree :query % :search (not-empty (str/trim %)) :pages {}))
        toggle! (fn [path]
                  (change! (assoc tree :expanded
                                  (if (contains? expanded path)
                                    (set (remove #(below? path %) expanded))
                                    (conj (or expanded #{}) path)))))
        crumbs (when (and focus (not= focus "/")) (str/split focus #"/"))]
    (letfn [(branch [folder]
              (let [key (session/rail-key pane folder)
                    {:keys [request data]} (get-in q [:browsers key])
                    page! #(change! (assoc tree :pages {folder %} :expanded
                                          (set (remove (fn [p] (and (not= p folder)
                                                                     (or (= "/" folder) (below? folder p)))) expanded))))]
                (el/div {:class "file-tree"}
                  (cond
                    (or (nil? data) (not= request (get requests key))) (el/span {:role "status"} "Loading…")
                    (:error data) (el/span {:role "alert"} "Files unavailable")
                    (empty? (:files data)) (el/span {} (if search "No matching files" "Empty folder"))
                    :else
                    (mapv (fn [{:keys [path folder? title]}]
                            (let [label (if search path (last (str/split path #"/")))
                                  open? (contains? expanded path)]
                              (if folder?
                                (el/div {:key path}
                                  (el/div {:class "directory-row"}
                                    (el/button {:class (when (= target path) "related-resource") :aria-expanded (boolean open?) :on-click #(toggle! path)}
                                      (str (if open? "▾ " "▸ ") label))
                                    (el/button {:class "add-child" :aria-label (str "Focus " path)
                                                :on-click #(focus! path)} "↳"))
                                  (when open? (branch path)))
                                (el/button {:draggable "true" :on-dragstart (transfer/drag-start (assoc (session/file-request (:directory q) pane)
                                                                                                   :revision (:revision data) :path path)
                                                                                            #(dispatch! [:ticket %1 %2]))
                                            :on-dragend transfer/end! :key path :data-file path :title (if title path label) :class (when (= target path) "related-resource")
                                            :on-click #(dispatch! [:layout (if (.-shiftKey %) :alongside :visit)
                                                                   (layout/address pane {:path path})])}
                                  (icons/file path) (el/span {} (or title label))))))
                          ;; Folders first, then names regardless of case, within the page.
                          (sort-by (juxt (complement :folder?) (comp str/lower-case :path) :path) (:files data))))
                  (when (get pages folder) (el/button {:on-click #(page! nil)} "First page"))
                  (when (:next data) (el/button {:on-click #(page! (:next data))} "Next page")))))]
      (el/div {:class "memory-explorer" :data-memory-scope (pr-str (session/file-request (:directory q) pane))}
        (el/form {:class "directory-row"
                  :on-submit (fn [e]
                               (.preventDefault e)
                               (search! (.-value (.querySelector (.-currentTarget e) "input"))))}
          (el/input {:type "search" :maxlength 128 :aria-label (str "Find files in " title)
                     :placeholder "Find file… (Enter)"
                     ;; Keep the unsubmitted field native. Remember it on blur
                     ;; for reopening this branch. Only Enter starts a search.
                     :on-commit (ui/search-draft query)
                     :on-blur (fn [e]
                                (let [v (.. e -target -value)]
                                  (when (not= v (or query "")) (change! (assoc tree :query v)))))
                     :on-input #(when (and (or search (seq query)) (empty? (.. % -target -value)))
                                  (change! (dissoc tree :query :search :pages)))})
          (when (or search (seq query))
            (el/button {:type "button" :aria-label "Clear file search"
                        :on-click #(change! (dissoc tree :query :search :pages))} "×")))
        (when (and (not search) crumbs)
          (el/div {:class "breadcrumbs"}
            (el/button {:on-click #(focus! "/")} "/")
            (mapv (fn [i label]
                    (el/button {:key i :on-click #(focus! (str/join "/" (take (inc i) crumbs)))} label))
                  (range) crumbs)))
        (branch (if search :search (or focus "/")))))))
