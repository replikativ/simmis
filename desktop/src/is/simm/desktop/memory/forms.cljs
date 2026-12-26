(ns is.simm.desktop.memory.forms
  "Only the host can validate a form. Schema labels, options and values are
   always plain text. Both schemas and records use the normal file command."
  (:require [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- source [data]
  (str "```json\n" (js/JSON.stringify (clj->js data) nil 2) "\n```\n"))

(defn example []
  {:path "Types/matter.md"
   :text (source {:title "Matter"
                  :fields [{:id "client" :type "text" :label "Client" :required true}
                           {:id "stage" :type "choice" :label "Stage" :required true
                            :choices ["New" "In review" "Closed"]}
                           {:id "notes" :type "text" :label "Notes"}]})})

(defn shown
  "A value as people read it."
  [type value]
  (if (= "boolean" type) (get {"true" "Yes" "false" "No"} (str value) value) value))

(defn- control [{:keys [label type required choices many targets]} value disabled? change! candidates]
  (let [options (case type "boolean" ["true" "false"] "choice" choices nil)
        required? (and required (not many))
        input! #(change! (.. % -target -value))]
    (cond
      targets
      (el/element :select {:aria-label label :required required? :disabled disabled? :on-input input!}
        (el/element :option {:value "" :selected (empty? value)} "Choose…")
        (when (and (seq value) (not (some #(= value (:id %)) (take 100 targets))))
          (el/element :option {:value value :selected true} value))
        (mapv (fn [{:keys [id title]}]
                (el/element :option {:key id :value id :selected (= id value)}
                  (str title " · " (subs id 0 6)))) (take 100 targets)))
      options
      (el/element :select {:aria-label label :required required? :disabled disabled? :on-input input!}
        (el/element :option {:value "" :selected (empty? value)} "Choose…")
        (mapv #(el/element :option {:key % :value % :selected (= value %)} (shown type %)) options))
      :else
      (el/input {:aria-label label :required required? :disabled disabled? :on-input input!
                 :type (case type ("integer" "decimal") "number" "date" "date" "text")
                 :step (when (= type "decimal") "any")
                 :maxlength 2000 :value value
                 :list (when (#{"ref" "file"} type) candidates)
                 :placeholder (when (#{"ref" "file"} type) "Path in this Memory")}))))

(defn property-input [{:keys [id label required many type] :as field} values disabled? change! candidates open!]
  (let [v (get values id)
        xs (if many (vec v) [v])
        rows (if (seq xs) xs [""])]
    (el/div {:class "property-input" :key id}
      (el/strong {} (str label (when required " *")))
      (mapv (fn [i x]
              (el/div {:class "property-row" :key i}
                (control field (str x) disabled?
                         #(change! id (if many (assoc rows i %) %)) candidates)
                (when (and (#{"ref" "file"} type) (seq x))
                  (el/button {:type "button" :on-click #(open! x)} "Open"))
                (when (and many (not disabled?))
                  (el/button {:type "button" :aria-label (str "Remove " label)
                              :on-click #(change! id (into (subvec rows 0 i) (subvec rows (inc i))))} "−"))))
            (range) rows)
      (when (and many (not disabled?) (< (count rows) 64))
        (el/button {:type "button" :on-click #(change! id (conj rows ""))} (str "+ Add " label))))))

(defn- typed-values [fields values]
  (into {}
        (keep (fn [{:keys [id type many]}]
                (let [raw (get values id)
                      xs (remove #(or (nil? %) (= "" %)) (if many raw [raw]))
                      convert #(case type "boolean" (= "true" (str %)) "integer" (js/Number %) %)]
                  (when (seq xs) [id (if many (mapv convert xs) (convert (first xs)))]))))
        fields))

(defn view [document read-only? busy? save! draft edit! open! pane-id]
  (when-let [{:keys [title fields values schema schema-revision stale? record body assigning?]} (:form document)]
    (let [basis (or (:basis draft) (:revision document))
          stale? (or stale? (not= basis (:revision document)))
          fields (or (:fields draft) fields)
          disabled? (boolean (or read-only? busy? stale?))
          values (or (:values draft) values)
          candidates (str "targets-" (js/encodeURIComponent pane-id))
          change! (fn [id value] (edit! {:basis basis :fields fields :values (assoc values id value)}))
          submit! (fn [e]
                    (.preventDefault e)
                    (when-not disabled?
                      (let [data {:schema schema :schema-revision schema-revision
                                  :values (typed-values fields values)}]
                        (save! {:path (or record (str "Records/" (random-uuid) ".md"))
                                :basis basis
                                :text (if (some? body)
                                        (str "```simmis\n" (js/JSON.stringify (clj->js data)) "\n```\n" body)
                                        (source data))}))))]
      (el/form {:class "property-form" :on-submit submit!}
        (el/strong {} (if record title (str "New " title)))
        (when (seq (:candidates document))
          (el/element :datalist {:id candidates}
            (mapv #(el/element :option {:key % :value %}) (:candidates document))))
        (mapv #(property-input % values disabled? change! candidates open!) fields)
        (when stale? (el/p {:role "alert"} "The type or Memory changed. Review the current revision."))
        (el/div {:class "file-toolbar"}
          (when-not read-only?
            (el/button {:type "submit" :disabled disabled?}
              (cond assigning? "Apply properties" (some? body) "Save properties" record "Save record" :else "Create record")))
          (when draft (el/button {:type "button" :disabled (boolean busy?) :on-click #(edit! nil)}
                         "Discard form changes")))))))

(defn new-type [paths revision save!]
  (el/details {:class "property-designer"}
    (el/summary {} "New type")
    (el/form {:class "property-form"
              :on-submit (fn [e]
                           (.preventDefault e)
                           (let [data (js/FormData. (.-currentTarget e))
                                 path (str "Types/" (.get data "id") ".md")]
                             (if (paths path)
                               (js/alert "This type already exists.")
                               (save! {:path path :basis revision
                                       :text (source {:title (.get data "title")
                                                      :fields [{:id "name" :type "text" :label "Name" :required true}]})}))))}
      (el/input {:name "title" :aria-label "Type name" :placeholder "Project" :required true :maxlength 100})
      (el/input {:name "id" :aria-label "Type key" :placeholder "project" :pattern "[a-z][a-z0-9-]{0,63}" :required true})
      (el/button {:type "submit"} "Create type"))))

(defn add-property [document save!]
  (let [{:keys [schema fields title]} (:form document)]
    (el/details {:class "property-designer" :key (str schema (:revision document))}
      (el/summary {} "+ Add property")
      (el/form {:class "property-form"
                :on-submit (fn [e]
                             (.preventDefault e)
                             (let [data (js/FormData. (.-currentTarget e))
                                   kind (.get data "kind")
                                   target (.get data "target")
                                   property (cond-> {:id (.get data "key") :label (.get data "label")
                                                     :type kind :many (.has data "many")}
                                              (= kind "choice") (assoc :choices (mapv str/trim (str/split (.get data "choices") #",")))
                                              (and (= kind "ref") (seq target)) (assoc :target target))]
                               (save! {:path schema :basis (:revision document)
                                       :text (source {:title title :fields (conj fields property)})})))}
        (el/input {:name "label" :aria-label "Property label" :placeholder "Due date" :maxlength 100 :required true})
        (el/input {:name "key" :aria-label "Property key" :placeholder "due-date" :pattern "[a-z][a-z0-9-]{0,63}" :required true})
        (el/element :select {:name "kind" :aria-label "Property kind"}
          (mapv (fn [[id label]] (el/element :option {:key id :value id} label))
                [["text" "Text"] ["integer" "Integer"] ["date" "Date"] ["boolean" "Yes / no"]
                 ["choice" "Choice"] ["ref" "Page or record"]]))
        (el/input {:name "choices" :aria-label "Choices" :placeholder "Choices, comma separated"})
        (el/input {:name "target" :aria-label "Target type" :placeholder "Optional target · Types/project.md"})
        (el/label {} (el/input {:name "many" :type "checkbox"}) " Allow multiple values")
        (el/button {:type "submit"} "Add property")))))

(defn table [document editor select! open! locked?]
  (when-let [{:keys [rows next]} (:table document)]
    (let [fields (get-in document [:form :fields])
          request! #(select! (merge (dissoc editor :property :equals :after-path) %))]
      (el/div {:class "property-table"}
        (el/strong {} "Pages and records")
        (el/form {:class "file-toolbar"
                  :on-submit (fn [e]
                               (.preventDefault e)
                               (let [data (js/FormData. (.-currentTarget e))]
                                 (request! {:property (.get data "property") :equals (.get data "equals")})))}
          (el/element :select {:name "property" :aria-label "Filter property"}
            (mapv (fn [{:keys [id label]}] (el/element :option {:key id :value id :selected (= id (:property editor))} label)) fields))
          (el/input {:name "equals" :aria-label "Filter value" :placeholder "Exact value" :required true
                     :value (or (:equals editor) "")})
          (el/button {:type "submit" :disabled locked?} "Filter")
          (when (or (:property editor) (:after-path editor))
            (el/button {:type "button" :disabled locked? :on-click #(request! {})} "Show all")))
        (if (seq rows)
          (el/element :table {}
            (el/element :thead {}
              (el/element :tr {} (el/element :th {} "File")
                (mapv #(el/element :th {:key (:id %)} (:label %)) fields)))
            (el/element :tbody {}
              (mapv (fn [{:keys [path values incompatible?]}]
                      (el/element :tr {:key path}
                        (el/element :td {} (el/button {:on-click #(open! path)} path)
                          (when incompatible? (el/span {} " Earlier property definition")))
                        (mapv (fn [{:keys [id type]}]
                                (el/element :td {:key id}
                                  (if (= type "ref")
                                    (mapv (fn [v] (el/button {:key v :on-click #(open! v)} v)) (values id))
                                    (str/join ", " (values id))))) fields))) rows)))
          (el/p {} "No matching pages or records."))
        (when next (el/button {:disabled locked? :on-click #(select! (assoc editor :after-path next))} "Next 100"))))))
