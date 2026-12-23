(ns is.simm.desktop.memory.office
  "A bounded, read-only view. No document markup is interpreted."
  (:require [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(defn upload [revision paths locked? write!]
  (el/details {:class "property-designer"}
    (el/summary {} "Import Office file")
    (el/element :label {}
      "Excel or Word · up to 1 MiB"
      (el/element :input
        {:type "file" :accept ".xlsx,.docx" :disabled locked?
         :on-change
         (fn [event]
           (let [input (.-target event)
                 file (aget (.-files input) 0)]
             (set! (.-value input) "")
             (when file
               (let [path (.-name file)]
                 (cond
                   (or (> (.-size file) 1048576) (not (re-find #"\.(xlsx|docx)$" (str/lower-case path))))
                   (js/alert "Choose an .xlsx or .docx file up to 1 MiB.")
                   (or (not (paths path)) (js/confirm (str "Replace " path " with a new revision?")))
                   (let [reader (js/FileReader.)]
                     (set! (.-onerror reader) #(js/alert "Could not read the file."))
                     (set! (.-onload reader)
                           #(when (.-isConnected input)
                              (write! {:op :save-file :path path :basis revision
                                       :base64 (last (str/split (.-result reader) #","))})))
                     (.readAsDataURL reader file)))))))}))))

(defn- grid [columns rows]
  (el/element :table {:class "office-table"}
    (el/element :thead {}
      (el/element :tr {} (mapv #(el/element :th {:key %} %) columns)))
    (el/element :tbody {}
      (mapv (fn [i row]
              (el/element :tr {:key i}
                (mapv (fn [column value] (el/element :td {:key column} (or value "—"))) columns row)))
            (range) rows))))

(defn preview [{:keys [path office base64]} prepare!]
  (let [{:keys [rows total]} office]
    (el/div {:class "file-editor"}
      (el/div {:class "file-toolbar"}
        (el/span {} (str "Preview · " (count rows) " of " total " entries · formulas shown as written"))
        (if base64
          (el/element :a {:download (last (str/split path #"/"))
                          :href (str "data:application/octet-stream;base64," base64)} "Save original")
          (el/button {:on-click prepare!} "Prepare download")))
      (grid ["Location" "Content"] (map (juxt :name :text) rows)))))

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
