(ns is.simm.desktop.ui.report
  "Read-only components. Only the host supplies links on a record line."
  (:require [org.replikativ.spindel.dom.elements :as el]))

(defn line [id label content]
  (el/div {:key id :class "record-field"}
    (el/span {} label)
    (el/div {:class "collection-values"} content)))

(defn- value-card [{:keys [title rows]}]
  (el/div {:class "collection-card"}
    (el/strong {} title)
    (mapv (fn [[label value]] (line label label value)) rows)))

(defn- report-view [{:keys [kind columns rows]}]
  (let [peak (when (= kind :bars) (apply max (map second rows)))
        cell (fn [n value]
               (el/element :td {:key (str n)}
                 (when (and peak (number? value))
                   (el/div {:class "report-track" :aria-hidden "true"}
                     (el/div {:style {:width (str (if (pos? peak) (* 100 (/ value peak)) 0) "%")}})))
                 (if (nil? value) "—" (str value))))]
    (el/div {:class "property-table report-table"}
      (el/element :table {}
        (el/element :thead {}
          (el/element :tr {} (into [] (map-indexed (fn [n title] (el/element :th {:key (str n) :scope "col"} title))) columns)))
        (el/element :tbody {}
          (into [] (map-indexed (fn [n row] (el/element :tr {:key (str n)} (into [] (map-indexed cell) row)))) rows))))))

(defn- component [item]
  (case (:kind item)
    :card (value-card item)
    (:bars :table) (report-view item)
    nil))

(defn view [report]
  (if (= :stack (:kind report))
    (el/div {:class "report-stack"} (mapv component (:items report)))
    (component report)))
