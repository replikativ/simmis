(ns is.simm.desktop.ui.date-picker
  "UTC civil days. The open month belongs to the pane, outside its server request."
  (:require [is.simm.desktop.ui.icons :as icons]
            [org.replikativ.spindel.dom.elements :as el]))

(defn day [ms] (subs (.toISOString (js/Date. ms)) 0 10))

(defn- shift [month months days]
  (let [d (js/Date. (str month "-01T00:00:00Z"))]
    (.setUTCMonth d (+ months (.getUTCMonth d)))
    (.setUTCDate d (inc days))
    d))

(defn field [label value picker browse! choose! & [current-day]]
  (let [open? (= label (:label picker))
        today (or current-day (day (js/Date.now)))
        month (if open? (:month picker) (subs (or value today) 0 7))
        browse #(browse! {:label label :month %})
        move (fn [n] (browse (subs (day (shift month n 0)) 0 7)))
        close! #(browse! nil)]
    (el/div {:class "date-field" :on-keydown #(when (and open? (= "Escape" (.-key %)))
                                                (.stopPropagation %) (close!))}
      (el/div {:class "date-control"}
        (el/input {:type "date" :aria-label label :value (or value "")
                   :min "0001-01-01" :max "9999-12-31"
                   :on-change #(let [input (.-target %)]
                                 (when (.. input -validity -valid)
                                   (choose! (not-empty (.-value input)))))})
        (el/button {:class "thread-action" :aria-label (str "Choose " label) :aria-expanded open?
                    :on-click #(if open? (close!) (browse month))}
          (icons/icon :calendar)))
      (when open?
        (let [start (shift month 0 0)
              blanks (mod (+ 6 (.getUTCDay start)) 7)
              length (.getUTCDate (shift month 1 -1))]
          (el/div {:class "date-panel" :role "group" :aria-label (str label " calendar")}
            (el/div {:class "date-month"}
              (el/button {:aria-label "Previous month" :disabled (= month "0001-01") :on-click #(move -1)} "‹")
              (el/strong {:aria-live "polite"}
                (.toLocaleDateString start "en" #js {:month "long" :year "numeric" :timeZone "UTC"}))
              (el/button {:aria-label "Next month" :disabled (= month "9999-12") :on-click #(move 1)} "›"))
            (el/div {:class "date-days"}
              (mapv #(el/span {:key %} %) ["Mo" "Tu" "We" "Th" "Fr" "Sa" "Su"])
              (mapv #(el/span {:key %} "") (range blanks))
              (mapv (fn [i]
                      (let [date (day (shift month 0 i))]
                        (el/button {:key date :aria-label date :aria-pressed (= date value)
                                    :class (when (= date value) "selected")
                                    :on-click #(choose! date)} (str (inc i)))))
                    (range length)))
            (el/div {:class "date-month"}
              (el/button {:on-click #(choose! today)} "Today")
              (el/button {:on-click #(choose! nil)} "Clear")
              (el/button {:on-click close!} "Close"))))))))
