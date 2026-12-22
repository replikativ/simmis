(ns is.simm.desktop.ui.separator
  "Keyboard and pointer geometry for column boundaries and context footers."
  (:require [org.replikativ.spindel.dom.elements :as el]))

(defn control [label vertical? value low high change!]
  (el/div {:class (if vertical? "shell-divider" "context-divider")
           :role "separator" :tabindex 0 :aria-label label
           :aria-orientation (if vertical? "vertical" "horizontal")
           :aria-valuenow value :aria-valuemin low :aria-valuemax high
           :on-pointerdown (fn [e] (.setPointerCapture (.-currentTarget e) (.-pointerId e)))
           :on-pointermove
           (fn [e]
             (let [handle (.-currentTarget e)]
               (when (.hasPointerCapture handle (.-pointerId e))
                 (let [box (.getBoundingClientRect
                             (.closest handle (if vertical? ".columns-container" ".pane-frame")))
                       fraction (if vertical?
                                  (/ (- (.-clientX e) (.-left box)) (.-width box))
                                  (/ (- (.-bottom box) (.-clientY e)) (.-height box)))]
                   (change! (js/Math.round (* 100 fraction)))))))
           :on-keydown
           (fn [e]
             (when-let [delta ((if vertical? {"ArrowLeft" -5 "ArrowRight" 5}
                                          {"ArrowDown" -5 "ArrowUp" 5}) (.-key e))]
               (.preventDefault e)
               (change! (+ value delta))))}))
