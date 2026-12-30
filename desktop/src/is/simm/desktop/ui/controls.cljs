(ns is.simm.desktop.ui.controls
  "Shared, keyboard-operable settings controls."
  (:require [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.ui.icons :as icons]
            [org.replikativ.spindel.dom.elements :as el]))

(defn choice [label value choices choose!]
  (el/element :select {:aria-label label :on-change #(choose! (.. % -target -value))}
    (mapv (fn [[id title]]
            (el/element :option {:key id :value id :selected (= id value)} title)) choices)))

(defn jump [dispatch! tab label]
  (el/a {:href (layout/link tab) :title "Shift-click to open alongside"
         :on-click (fn [e]
                     (when-not (or (.-ctrlKey e) (.-metaKey e) (.-altKey e))
                       (.preventDefault e)
                       (dispatch! [:layout (if (.-shiftKey e) :alongside :open) tab])))}
    label))

(defn search-draft
  "Restore the submitted value on mount or reset. Unrelated commits keep the
   unsubmitted text and caret in the native search field."
  [value]
  (let [text (or value "")]
    (fn [^js box]
      (when (not= (.-simmisQuery box) text)
        (set! (.-simmisQuery box) text)
        (when (not= (.-value box) text) (set! (.-value box) text)))
      nil)))

(defn heading [title & [back]]
  (el/div {:class "preferences-heading"}
    back
    (el/h2 {} title)))

(defn slots [children]
  ;; Spindel accepts one sequence per child slot. Splice sibling lists
  ;; supplied to variadic components before passing them to the DOM.
  (into [] (mapcat #(if (sequential? %) % [%])) children))

(defn row [id & children]
  (el/div {:key id :class "settings-row"} (slots children)))

(defn add [label body]
  (el/details {:class "settings-add"}
    (el/summary {:title label} (icons/icon :add) (el/span {} label))
    body))

(defn allowed? [state op]
  (some #{(str "simmis_" (name op))} (:actions state)))

(defn action [dispatch! title event disabled]
  (el/button {:class "btn desk-action" :disabled (boolean disabled)
              :on-click (fn [_] (dispatch! event))} title))

(defn open-tab [dispatch! label destination]
  (action dispatch! label [:layout :open destination] false))
