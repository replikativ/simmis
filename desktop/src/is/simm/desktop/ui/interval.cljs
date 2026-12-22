(ns is.simm.desktop.ui.interval
  (:require [org.replikativ.spindel.dom.elements :as el]))

(defn plot
  "A quantile interval on a shared scale centered on a reference value."
  [center radius [low median high]]
  (let [offset #(* 50 (/ (- % center) radius))
        at #(str (+ 50 (offset %)) "%")]
    (el/div {:class "profit-range" :aria-hidden "true"}
      (el/span {:style {:left (at low) :right (str (- 50 (offset high)) "%")}})
      (el/span {:style {:left (at median)}}))))
