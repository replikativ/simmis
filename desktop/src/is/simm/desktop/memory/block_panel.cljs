(ns is.simm.desktop.memory.block-panel
  "One selection per document pane. Mutations name the displayed cut."
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.collections :as collections]
            [is.simm.desktop.sync.session :as session]
            [is.simm.desktop.workspace.layout :as layout]
            [org.replikativ.spindel.dom.elements :as el]))

(defn view [{:keys [pane files editor waiting directory actions]} dispatch!]
  (when-let [{:keys [id from groups basis destination before] :as block} (:block editor)]
    (let [{:keys [path sections]} (:document files)
          model (:block-model files)
          draft (when (:block? (:entity editor)) (:entity editor))
          select! #(dispatch! [:editor pane %])
          edit! #(select! (assoc editor :block %))
          busy? (boolean (or waiting (:refreshing? files) (session/changed? (:draft editor)) (:form-draft editor) (not= basis (:revision files))))
          send! #(dispatch! [:act (merge (session/file-request directory pane)
                                          {:op :edit-block :path path :basis basis} %) pane])
          link (str "[[" path "#^" id "|block]]")
          targets (distinct (mapcat :groups (remove #(some #{id} (:groups %)) sections)))
          excerpt (fn [target]
                    (let [{:keys [from to]} (some #(when (some #{target} (:groups %)) %) sections)]
                      (str/trim (subs (:text (:document files)) from (min (+ from 44) to)))))]
      (el/div {:class "memory-links block-panel"}
        (el/div {:class "file-toolbar"}
          (el/strong {} (if id "Block" "Selection"))
          (el/button {:aria-label "Close block details" :disabled (boolean draft)
                      :on-click #(select! (dissoc editor :block))} "×"))
        (when (and (:revision files) (not= basis (:revision files)))
          (el/p {:role "alert"} "This selection is from an earlier revision. Select the block again."))
        (when (and (not draft) (> (count groups) 1))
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
            (el/button {:on-click #(js/prompt "Copy revision citation"
                                               (str js/location.origin js/location.pathname
                                                    (layout/link (layout/address pane {:path path :block id
                                                                                       :revision (:revision files)}))))}
              "Cite revision")))
        (when (and path (not (:revision editor)) (session/writable? directory pane) (some #{"simmis_edit-block"} actions))
          (if-not id
            (el/button {:disabled busy? :on-click #(send! {:kind "promote" :position from})}
              (if (#{:BulletList :OrderedList} (:kind block)) "Make list a block" "Make block"))
            (if draft
              (collections/edit-record model draft #(select! (assoc editor :entity %))
                                       #(send! {:kind "properties" :identity id :text (:text %)})
                                       #(select! (dissoc editor :entity))
                                       #(dispatch! [:follow pane {:path %}]) busy?)
              (el/div {:class "memory-links"}
                (when (seq (get-in model [:record :roles]))
                  (collections/record-card model #(dispatch! [:follow pane {:path %}]) nil))
                (cond
                  (:record model)
                  (el/button {:disabled busy?
                              :on-click #(select! (assoc editor :entity
                                                         (assoc (:record model) :block? true
                                                                :title "Block properties" :basis basis)))}
                    (if (seq (:roles (:record model))) "Edit block properties" "Add block properties"))
                  (:refreshing? files) (el/span {} "Loading properties…")
                  model (el/span {} "Edit imported properties in source.")
                  :else (el/span {} "To add properties, open All files → Schemas → Set up CRM."))
                (when (and (not= :Heading (:kind block))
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
                              (el/element :option {:key target :value target :selected (= before target)}
                                (str "Before “" (excerpt target) "”"))) (remove #{id} targets))))
                  (el/button {:disabled (boolean (or busy? (str/blank? (or destination path))))
                              :on-click #(send! (cond-> {:kind "move" :identity id :destination (or destination path)}
                                                  (seq before) (assoc :before before)))}
                    "Move here"))))))))))
