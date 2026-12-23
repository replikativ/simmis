(ns is.simm.desktop.memory.office
  "Document layout runs in an opaque frame. Edits target the original revision."
  (:require [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- grid [columns rows]
  (el/element :table {:class "office-table"}
    (el/element :thead {}
      (el/element :tr {} (mapv #(el/element :th {:key %} %) columns)))
    (el/element :tbody {}
      (mapv (fn [i row]
              (el/element :tr {:key i}
                (mapv (fn [column value] (el/element :td {:key column} (or value "—"))) columns row)))
            (range) rows))))

(defn- corrections [runs path revision write! locked? editor select!]
  (let [edit (:correction editor)
        cancel! #(select! (dissoc editor :correction))]
    (el/details {:class "office-corrections"}
      (el/summary {} "Corrections")
      (if edit
        (el/div {}
          (el/textarea {:aria-label "Replacement text" :maxlength 8192 :value (:replacement edit)
                        :on-input #(select! (assoc-in editor [:correction :replacement] (.. % -target -value)))})
          (when (not= revision (:basis edit))
            (el/p {:role "alert"} "The file changed. Cancel and select the text again."))
          (el/button {:disabled (or locked? (not= revision (:basis edit)) (= (:text edit) (:replacement edit)))
                      :on-click #(write! {:op :save-file :path path :basis revision
                                          :correction (dissoc edit :basis)})} "Save correction")
          (el/button {:on-click cancel!} "Cancel"))
        (mapv (fn [{:keys [part index text] :as run}]
                (el/button {:key (str part index) :disabled locked? :title (str part " · " index)
                            :on-click #(select! (assoc editor :correction (assoc run :basis revision :replacement text)))}
                  text)) runs)))))

(defn- word-layout [{:keys [path revision side] :as target} dispatch!]
  (el/element :iframe
    {:key (str revision path side) :sandbox "allow-scripts" :title "Word layout" :class "word-layout"
     :data-revision revision
     :on-load (fn [event]
                (let [frame (.-currentTarget event)]
                  (when-not (.hasAttribute frame "data-requested")
                    (.setAttribute frame "data-requested" "true")
                    (dispatch! [:word-layout target frame]))))
     :src (str "/docx-preview.html#" revision)}))

(defn review-layout [room revision {:keys [path before after]} visible? toggle! dispatch!]
  (when (str/ends-with? (str/lower-case path) ".docx")
    (el/div {}
      (el/button {:class "thread-action" :aria-expanded (str (boolean visible?)) :on-click toggle!}
                 (if visible? "Hide pages" "Compare pages"))
      (when visible?
        (el/div {:class "word-comparison"}
          (mapv (fn [[side label]]
                  (el/div {:key side}
                    (el/strong {} label)
                    (word-layout {:room room :path path :revision revision :side side} dispatch!)))
                (cond-> [] before (conj ["before" "Original"]) after (conj ["after" "Proposed"]))))))))

(defn preview [{:keys [office path revision]} target pane dispatch! write! locked? editor select!]
  (let [{:keys [rows total format runs]} office
        correct (when (and write! (seq runs))
                  (corrections runs path revision write! locked? editor select!))]
    (if (= format :docx)
      (el/div {:class "file-editor word-document"}
        (el/div {:class "word-actions"}
          (el/span {} "Word preview")
          (when write!
            (el/button {:disabled (or locked? (boolean (:correction editor)))
                        :on-click #(dispatch! [:edit-word pane (assoc target :path path :revision revision)])}
                       "Edit document")))
        (word-layout (assoc target :path path :revision revision) dispatch!)
        correct
        (el/details {}
          (el/summary {} "Extracted text")
          (grid ["Location" "Content"] (map (juxt :name :text) rows))))
      (el/div {:class "file-editor"}
        correct
        (el/span {} (str "Preview · " (count rows) " of " total " entries"
                         (when (#{:xlsx :ods} format) " · formulas shown as written")))
        (grid ["Location" "Content"] (map (juxt :name :text) rows))))))

(defn review [{:keys [changes affected moves parts]} current]
  (el/div {}
    (when (#{:changed :unavailable} (:state current))
      (el/p {} "The current file differs from the review base or cannot be verified."))
    (when (seq moves)
      (el/p {} (str/join " · " (map (fn [{:keys [sheet inserted deleted]}]
                                      (str sheet (if inserted " inserted " " deleted ") (or inserted deleted))) moves))))
    (if (seq changes)
      (grid ["Location" "Base" "Proposed"]
            (mapv (fn [{:keys [name was before after]}]
                    [(if (and was name) (str was " → " name) (or name was)) before after])
                  changes))
      (el/p {} "No changes to indexed content."))
    (when (seq affected)
      (el/div {}
        (el/h3 {} "Affected formulas · not recalculated")
        (grid ["Location" "Formula"] (map (juxt :name :text) affected))))
    (when (seq parts)
      (el/details {}
        (el/summary {} "Changed package parts")
        (el/p {} (str/join ", " parts))))
    (el/p {} "Approval adopts the entire file, including formatting and embedded content.")))
