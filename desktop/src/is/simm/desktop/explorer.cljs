(ns is.simm.desktop.explorer
  "One navigational state per access route. Only expanded branches subscribe."
  (:require [clojure.string :as str]
            [is.simm.desktop.layout :as layout]
            [is.simm.desktop.session :as session]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- below? [parent path]
  (or (= parent path) (str/starts-with? path (str parent "/"))))

(defn view [q pane title dispatch!]
  (let [{:keys [expanded query search focus pages] :as tree} (get-in q [:trees pane])
        requests (session/rail-requests q)
        change! #(dispatch! [:tree pane %])
        focus! #(change! (assoc tree :focus % :expanded #{} :pages {}))
        search! #(change! (assoc tree :search (not-empty (str/trim (or % ""))) :pages {}))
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
                    (mapv (fn [{:keys [path folder?]}]
                            (let [label (if search path (last (str/split path #"/")))
                                  open? (contains? expanded path)]
                              (if folder?
                                (el/div {:key path}
                                  (el/div {:class "directory-row"}
                                    (el/button {:aria-expanded (boolean open?) :on-click #(toggle! path)}
                                      (str (if open? "▾ " "▸ ") label))
                                    (el/button {:class "add-child" :aria-label (str "Focus " path)
                                                :on-click #(focus! path)} "↳"))
                                  (when open? (branch path)))
                                (el/button {:key path :title path
                                            :on-click #(dispatch! [:layout (if (.-shiftKey %) :alongside :visit)
                                                                   (layout/address pane {:path path})])}
                                  label)))) (:files data)))
                  (when (get pages folder) (el/button {:on-click #(page! nil)} "First page"))
                  (when (:next data) (el/button {:on-click #(page! (:next data))} "Next page")))))]
      (el/div {:class "memory-explorer"}
        (el/form {:class "directory-row" :on-submit (fn [e] (.preventDefault e) (search! query))}
          (el/input {:type "search" :maxlength 128 :aria-label (str "Find files in " title)
                     :placeholder "Find file… (Enter)" :value (or query "")
                     :on-input (fn [e] (let [v (.. e -target -value)]
                                         (change! (cond-> (assoc tree :query v)
                                                    (str/blank? v) (dissoc :search :pages)))))})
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
