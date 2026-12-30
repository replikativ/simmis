(ns is.simm.desktop.memory.forms
  "Inputs for the kinds of properties. Only the host can validate a value.
   Labels, options and values are always plain text."
  (:require [org.replikativ.spindel.dom.elements :as el]))

(defn shown
  "A value as people read it."
  [type value]
  (if (= "boolean" type) (get {"true" "Yes" "false" "No"} (str value) value) value))

(defn control
  "A single field. The caller owns the text being edited and decides when to submit."
  [{:keys [label type required choices many targets min max]} value disabled? change! candidates]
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
      ;; The selected attribute initializes options. After a user edit only
      ;; the select's live value reliably follows a reset or a newer reading.
      (el/element :select {:aria-label label :value value :required required? :disabled disabled? :on-input input!}
        (el/element :option {:value "" :selected (empty? value)} "Choose…")
        (mapv #(el/element :option {:key (str %) :value (str %) :selected (= value (str %))} (shown type (str %))) options))
      :else
      (el/input {:aria-label label :required required? :disabled disabled? :on-input input!
                 :type (case type ("integer" "decimal") "number" "date" "date" "text")
                 :min min :max max :step (when (= type "decimal") "any")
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
