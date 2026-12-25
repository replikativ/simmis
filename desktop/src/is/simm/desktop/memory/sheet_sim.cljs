(ns is.simm.desktop.memory.sheet-sim
  "The panel beside the cells that asks: what if some numbers turn out different?"
  (:require [clojure.string :as str]
            [is.simm.sheet.book :as b]
            [org.replikativ.spindel.dom.elements :as el :include-macros true]))

(defn- percent [x] (cond (zero? x) "0%" (< x 0.01) "under 1%" (< 0.99 x 1) "over 99%" :else (str (js/Math.round (* 100 x)) "%")))
(defn- number [x format] (b/shown-value {:t :num :v x} (if (contains? #{nil "General"} format) (if (< 100 (abs x)) "#,##0" "0.##") format)))

(defn- histogram [{:keys [bins from to plan runs format]}]
  (let [w 280 h 84 n (count bins) most (apply max 1 bins) step (/ w n) size (/ (- to from) n) x (fn [v] (if (== from to) (/ w 2) (* w (/ (- v from) (- to from))))) label #(number % format)]
    (el/div {:key "spread"}
     (el/svg {:viewBox (str "0 0 " w " " (inc h)) :class "sim-spread" :role "img" :aria-label (str "Results from " (label from) " to " (label to))}
      (el/element :g {}
        (into [] (map-indexed (fn [i c]
                                (let [low (+ from (* i size)) tall (if (pos? c) (max 1 (* h (/ c most))) 0)]
                                  (el/element :rect {:key i :x (+ 1 (* i step)) :y (- h tall) :width (max 1 (- step 2)) :height tall :rx 2 :class (when (neg? (+ low (/ size 2))) "bad")}
                                    (el/element :title {} (str (label low) " to " (label (+ low size)) ": " (percent (/ c runs)) " of the runs")))))) bins))
      (el/element :line {:x1 0 :x2 w :y1 h :y2 h :class "axis"})
      (when (< from plan to) (el/element :line {:x1 (x plan) :x2 (x plan) :y1 0 :y2 h :class "plan"} (el/element :title {} (str "The plan: " (label plan))))))
     (el/div {:class "sim-ends"} (el/span {} (label from)) (el/span {} (label to))))))

(defn- result [act {:keys [row what problem format runs failed tenth middle ninetieth below causes plan from] :as line} ran?]
  (el/div {:key row :class "sim-result"}
    (el/div {:class "sim-name"} (el/strong {} what) (el/span {} (str "Plan " (if plan (number plan format) "–")))
      (el/button {:type "button" :class "thread-action" :aria-label (str "Stop watching " what) :title "Stop watching" :on-click #(act [:unmark row])} "×"))
    (cond problem (el/p {:class "sheet-problem"} problem)
          (not ran?) nil
          (zero? runs) (el/p {} "None of the runs gave a number.")
          :else [(histogram line)
                 (el/p {:key "says"} (str "Half of the runs end above " (number middle format) ". Eight of ten end between " (number tenth format) " and " (number ninetieth format) "."))
                 (when (neg? from) (el/p {:key "below"} (el/strong {} (str "Below zero in " (percent below) " of the runs."))))
                 (when (pos? failed) (el/p {:key "failed"} (str failed " runs gave no number.")))
                 (let [causes (filterv #(< 0.05 (abs (:pull %))) causes)]
                   (when (seq causes)
                     (el/div {:key "causes" :class "sim-causes"}
                       (el/span {} "Depends most on")
                       (mapv (fn [{:keys [row what pull]}]
                               (el/div {:key row :title (str "When this is higher, the result is " (if (pos? pull) "higher" "lower"))}
                                 (el/span {} what) (el/i {:style {:width (str (js/Math.round (* 90 (abs pull))) "px")}}) (el/small {} (if (pos? pull) "raises it" "lowers it")))) (take 4 causes)))))])))

(defn- uncertain [act editable? {:keys [row what plan low high format problem]}]
  (let [bound (fn [side value label] (el/input {:key (name side) :class "sheet-search" :aria-label (str label " value of " what) :title (str label " value") :disabled (not editable?) :value (or value "") :on-change #(act [:bound row side (.. % -target -value)])}))]
    (el/div {:key row :class "sim-input"}
      (el/div {:class "sim-name"} (el/span {} what)
        (when editable? (el/button {:type "button" :class "thread-action" :aria-label (str "Treat " what " as certain") :title "Treat as certain" :on-click #(act [:unmark row])} "×")))
      (el/div {:class "sim-range"} (bound :low low "Lowest") (el/span {:title "The plan"} (if plan (number plan format) "–")) (bound :high high "Highest"))
      (when problem (el/p {:class "sheet-problem"} problem)))))

(defn panel [{:keys [open? editable? inputs results active progress ran? stale? runs ready?]} act]
  (el/div {:class "sheet-sim" :hidden (not open?)}
    (when open?
      [(el/div {:key "head" :class "sim-name"} (el/strong {} "What if?") (el/button {:type "button" :class "thread-action" :aria-label "Close" :title "Close" :on-click #(act [:simulate])} "×"))
       (el/p {:key "about"} "Say how far the uncertain numbers of the plan may go. The workbook is then calculated thousands of times with values from these ranges, most often close to the plan.")
       (el/h4 {:key "in"} "Uncertain")
       (el/div {:key "inputs"} (mapv #(uncertain act editable? %) inputs))
       (when editable? (el/button {:key "add-in" :type "button" :class "desk-action" :disabled (not= :number (:kind active)) :title "Select a cell with a number you typed" :on-click #(act [:mark :uncertain])}
                         (if (= :number (:kind active)) (str "Add " (:ref active)) "Select a number to add")))
       (el/h4 {:key "out"} "Results to watch")
       (el/div {:key "results"} (mapv #(result act % ran?) results))
       (when editable? (el/button {:key "add-out" :type "button" :class "desk-action" :disabled (nil? (:kind active)) :title "Select a cell with a result" :on-click #(act [:mark :result])}
                         (if (:kind active) (str "Watch " (:ref active)) "Select a result to watch")))
       (el/div {:key "run" :class "sheet-row"}
         (el/button {:type "button" :class "desk-action primary" :disabled (or (not ready?) (some? progress)) :on-click #(act [:run])}
           (cond progress (str "Running, " (js/Math.round (* 100 progress)) "%") ran? "Run again" :else (str "Run " (.toLocaleString runs "en-US") " times")))
         (when (and ran? editable?) (el/button {:type "button" :class "thread-action" :title "Write the spread into the sheet Simulation" :on-click #(act [:keep-results])} "Keep in the sheet")))
       (when (and ran? stale?) (el/p {:key "stale" :class "sheet-problem"} "The workbook changed since this run."))])))
