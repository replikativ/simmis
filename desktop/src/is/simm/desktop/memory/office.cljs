(ns is.simm.desktop.memory.office
  "A bounded, read-only view. No document markup is interpreted."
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

(defn preview [{:keys [office]}]
  (let [{:keys [rows total]} office]
    (el/div {:class "file-editor"}
      (el/span {} (str "Preview · " (count rows) " of " total " entries · formulas shown as written"))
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
