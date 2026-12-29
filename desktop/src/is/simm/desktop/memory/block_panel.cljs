(ns is.simm.desktop.memory.block-panel
  "One selection per document pane. Mutations name the displayed cut."
  (:require [clojure.string :as str]
            [is.simm.desktop.sync.session :as session]
            [is.simm.desktop.workspace.layout :as layout]
            [org.replikativ.spindel.dom.elements :as el]))

(defn view [{:keys [pane files editor waiting directory actions] :as state} dispatch!]
  (when-let [{:keys [from groups items item basis destination before] :as block}
             (some-> (:block editor) (session/follow-block (:revision files) (get-in files [:document :sections])))]
    (let [{:keys [path sections]} (:document files)
          ;; Of a list one can choose an item, otherwise it is the whole list.
          chosen (some #(when (= item (:from %)) %) items)
          id (if chosen (:id chosen) (:id block))
          select! #(dispatch! [:editor pane %])
          edit! #(select! (assoc editor :block %))
          busy? (boolean (or waiting (:refreshing? files) (session/changed? (:draft editor)) (not= basis (:revision files))))
          send! #(dispatch! [:act (merge (session/file-request directory pane)
                                          {:op :edit-block :path path :basis basis} %) pane])
          link (str "[[" path "#^" id "|block]]")
          targets (if chosen
                    (remove #(< (dec (:from chosen)) (:from %) (:to chosen)) (filter :id (mapcat :items sections)))
                    (vals (reduce (fn [m {:keys [groups] :as section}]
                                    (reduce #(if (or (= id %2) (contains? %1 %2)) %1 (assoc %1 %2 (assoc section :id %2))) m groups))
                                  {} (remove #(some #{id} (:groups %)) sections))))
          excerpt (fn [{:keys [from to]}]
                    (-> (subs (:text (:document files)) from to) str/split-lines first
                        (str/replace #"[ \t]+\^[0-9a-f-]{36}$" "") (as-> line (subs line 0 (min 44 (count line))))))]
      (el/div {:class "memory-links block-panel"}
        (el/div {:class "file-toolbar"}
          (el/strong {} (if id "Block" "Selection"))
          (el/button {:aria-label "Close block details"
                      :on-click #(select! (dissoc editor :block))} "×"))
        (when (and (:revision files) (not= basis (:revision files)))
          (el/p {:role "alert"} "This selection is from an earlier revision. Select the block again."))
        (when (seq items)
          (el/element :select {:aria-label "Part of the list"
                               :on-input #(edit! (-> (dissoc block :before)
                                                     (assoc :item (parse-long (.. % -target -value)))))}
            (el/element :option {:value "" :selected (nil? chosen)} "The whole list")
            (mapv (fn [{:keys [from] :as entry}]
                    (el/element :option {:key from :value from :selected (= from item)} (excerpt entry))) items)))
        (when (and (not chosen) (> (count groups) 1))
          (mapv (fn [i group]
                  (el/button {:key group :aria-pressed (= group id)
                              :on-click #(edit! (assoc block :id group))}
                    (str "Level " (inc i) " · " (subs group 0 8)))) (range) groups))
        (when id
          (el/div {:class "memory-links"}
            (el/button {:disabled (boolean (or (not path) (:revision editor) (re-find #"[#|\[\]]" path)))
                        :on-click #(if-let [clipboard (.-clipboard js/navigator)]
                                     (-> (.writeText clipboard link)
                                         (.catch (fn [] (js/prompt "Copy block reference" link))))
                                     (js/prompt "Copy block reference" link))}
              "Copy block reference")
            (when-not (layout/draft pane)
              (el/button {:on-click #(js/prompt "Copy revision citation"
                                                 (str js/location.origin js/location.pathname
                                                      (layout/link (layout/address pane {:path path :block id
                                                                                         :revision (:revision files)}))))}
                "Cite revision"))))
        (when (and path (not (:revision editor)) (session/writable? state pane) (some #{"simmis_edit-block"} actions))
          (if-not id
            (el/button {:disabled busy? :on-click #(send! {:kind "promote" :position (if chosen item from)})}
              (cond chosen "Make item a block" (seq items) "Make list a block"
                    (= :Heading (:kind block)) "Make section a block" :else "Make block"))
            (el/div {:class "memory-links"}
              (when (and (not chosen) (not= :Heading (:kind block))
                         (> (count (filter #(some #{id} (:groups %)) sections)) 1))
                (el/button {:disabled busy? :on-click #(send! {:kind "promote" :position from})}
                  "Make nested block"))
              (el/details {}
                (el/summary {} "Move block")
                (el/input {:aria-label "Destination file" :placeholder "Existing Markdown path"
                           :value (or destination path)
                           :on-input #(edit! (assoc block :destination (.. % -target -value) :before nil))})
                (when (= path (or destination path))
                  (el/element :select {:aria-label "Insert before"
                                       :on-input #(edit! (assoc block :before (.. % -target -value)))}
                    (el/element :option {:value ""} "End of document")
                    (mapv (fn [target]
                            (el/element :option {:key (:id target) :value (:id target) :selected (= before (:id target))}
                              (str "Before “" (excerpt target) "”"))) targets)))
                (el/button {:disabled (boolean (or busy? (str/blank? (or destination path))))
                            :on-click #(send! (cond-> {:kind "move" :identity id :destination (or destination path)}
                                                (seq before) (assoc :before before)))}
                  "Move here")))))))))
