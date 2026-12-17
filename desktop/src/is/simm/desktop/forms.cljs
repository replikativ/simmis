(ns is.simm.desktop.forms
  "Only the host can validate a form. Schema labels, options and values are
   always plain text. Both schemas and records use the normal file command."
  (:require [org.replikativ.spindel.dom.elements :as el]))

(defn- source [data]
  (str "```json\n" (js/JSON.stringify (clj->js data) nil 2) "\n```\n"))

(defn example []
  {:path "Types/matter.md"
   :text (source {:title "Matter"
                  :fields [{:id "client" :type "text" :label "Client" :required true}
                           {:id "stage" :type "choice" :label "Stage" :required true
                            :choices ["New" "In review" "Closed"]}
                           {:id "notes" :type "text" :label "Notes"}]})})

(defn- field [{:keys [id label required choices]} value disabled? change!]
  (let [on-input (fn [e] (when change! (change! id (.. e -target -value))))]
    (el/label {:class "intake-field" :key id}
      (el/span {} (str label (when required " *")))
      (if choices
        (el/element :select {:name id :aria-label label :disabled disabled? :required required :on-input on-input}
          (el/element :option {:value "" :selected (= value "")} "Choose…")
          (mapv #(el/element :option {:key % :value % :selected (= value %)} %) choices))
        (el/element :input {:name id :aria-label label :disabled disabled? :required required
                            :on-input on-input :type "text" :maxlength 2000 :value value})))))

(defn view
  ([document read-only? busy? save!]
   (view document read-only? busy? save! nil nil))
  ([document read-only? busy? save! draft edit!]
   (when-let [{:keys [title fields values schema schema-revision stale? record]} (:form document)]
     (let [basis (or (:basis draft) (:revision document))
           stale? (or stale? (not= basis (:revision document)))
           fields (or (:fields draft) fields)
           disabled? (boolean (or read-only? busy? stale?))
           values (or (:values draft) values)
           change! (when edit!
                     (fn [id value] (edit! {:basis basis :fields fields :values (assoc values id value)})))
           submit! (fn [e]
                     (.preventDefault e)
                     (when-not disabled?
                       (let [data (js/FormData. (.-currentTarget e))
                             values (into {} (for [{:keys [id]} fields] [id (.get data id)]))]
                         (save! {:path (or record (str "Records/" (random-uuid) ".md"))
                                 :basis basis
                                 :text (source {:schema schema :schema-revision schema-revision
                                                :values values})}))))]
       (el/form {:key (str (:path document) "/" basis) :class "team-stack" :on-submit submit!}
         (el/strong {} title)
         (mapv #(field % (get values (:id %) "") disabled? change!) fields)
         (when stale? (el/p {:role "alert"} "The type or Memory changed. Review the current revision."))
         (el/div {:class "file-toolbar"}
           (when-not read-only?
             (el/button {:type "submit" :disabled disabled?} (if record "Save record" "Create record")))
           (when (and edit! draft)
             (el/button {:type "button" :disabled (boolean busy?) :on-click #(edit! nil)}
                        "Discard form changes"))))))))
