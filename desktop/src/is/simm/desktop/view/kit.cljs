(ns is.simm.desktop.view.kit
  "The parts that interfaces in Simmis are made of. Each is a function of a map
   and gives an element. Views from a Memory name them, and the desktop can call
   them. They know the look of Simmis, so that a view need not and cannot.
   `on-change` gets the value and, second, what the input is to show for it."
  (:require [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- text [x] (cond (nil? x) "" (number? x) (.toLocaleString x "en" #js {:maximumFractionDigits 2}) :else (str x)))
(defn- labelled [k label help & body]
  (el/label {:key k :class "kit-field"} (el/span {:class "kit-label"} (text label)) (vec body) (when help (el/small {} (text help)))))

(defn row [{:keys [key]} children] (el/div {:key key :class "kit-row"} (vec children)))
(defn column [{:keys [key]} children] (el/div {:key key :class "kit-column"} (vec children)))
(defn card [{:keys [key title]} children]
  (el/section {:key key :class "kit-card"} (when title (el/h3 {} (text title))) (vec children)))
(defn note [{:keys [key kind]} children]
  (el/p {:key key :class (str "kit-note" (when (#{"warning" "good"} kind) (str " " kind)))} (vec children)))

(defn figures
  "Key figures: `:items` of `{:label :value :unit :than}`, where `than` is what to compare with."
  [{:keys [key items]}]
  (el/dl {:key key :class "kit-figures"}
    (vec (for [[i {:keys [label value unit than]}] (map-indexed vector items)]
           (el/div {:key i} (el/dt {} (text label))
             (el/dd {} (el/strong {} (text value)) (when unit (el/span {} (str " " unit)))
               (when (some? than) (el/small {} (str "instead of " (text than))))))))))

(defn stepper [{:keys [key label value unit min max step help on-change]}]
  (let [step (or step 1) low? (and min (<= value min)) high? (and max (>= value max))
        button (fn [k sign off? name] (el/button {:key k :type "button" :disabled (boolean off?) :aria-label (str name " " label)
                                                  :on-click (fn [_] (let [v (+ value (* sign step))] (on-change v v)))} (if (pos? sign) "+" "−")))]
    (el/div {:key key :class "kit-field" :role "group" :aria-label (text label)}
      (el/span {:class "kit-label"} (text label))
      (el/span {:class "kit-stepper"} (button "less" -1 low? "Less") (el/element :output {} (text value) (when unit (str " " unit))) (button "more" 1 high? "More"))
      (when help (el/small {} (text help))))))

(defn slider [{:keys [key label value unit min max step help on-change]}]
  (labelled key label help
    (el/span {:key "in" :class "kit-slider"}
      (el/input {:type "range" :min (or min 0) :max (or max 100) :step (or step 1) :value value
                 :on-input (fn [^js e] (let [v (js/parseFloat (.. e -target -value))] (on-change v v)))})
      (el/element :output {} (text value) (when unit (str " " unit))))))

(defn choice [{:keys [key label value options help on-change]}]
  (labelled key label help
    (el/select {:key "in" :value (str value) :on-change (fn [^js e] (let [v (.. e -target -value)] (on-change v v)))}
      (vec (for [o options :let [[v name] (if (sequential? o) o [o o])]]
             (el/option {:key (str v) :value (str v) :selected (= (str v) (str value))} (text name)))))))

(defn field [{:keys [key label value type help placeholder on-change]}]
  (let [change (fn [^js e] (let [v (.. e -target -value)] (on-change (if (= type "number") (when-not (str/blank? v) (js/parseFloat v)) v) v)))]
    (labelled key label help
      (if (= type "long")
        (el/textarea {:key "in" :rows 4 :value (or value "") :placeholder placeholder :on-input change})
        (el/input {:key "in" :type (if (#{"number" "date" "email" "tel"} type) type "text") :value (if (nil? value) "" value) :placeholder placeholder :on-input change})))))

(defn timeline
  "Pause a world for everybody and look back in it. Nothing before it moves."
  [{:keys [key tick first last hz live running looking people metrics numbers on-run on-look]}]
  (let [at (or looking tick) clock #(let [s (quot % (or hz 10))] (str (quot s 60) ":" (.padStart (str (mod s 60)) 2 "0")))
        look (fn [^js e] (on-look (js/parseInt (.. e -target -value))))]
    (el/div {:key key :class "kit-timeline"}
      (when tick
        [(el/button {:key "run" :type "button" :class "kit-button" :on-click (fn [_] (on-run (not running)))} (if running "Pause" "Continue"))
         (el/input {:key "at" :type "range" :aria-label "Look back" :min first :max last :value at :on-input look})
         (el/span {:key "clock" :class "kit-clock"} (clock at))
         (when-not (and live (nil? looking)) (el/button {:key "live" :type "button" :class "kit-button" :on-click (fn [_] (on-look nil))} "Live"))
         (when (> (count people) 1) (el/span {:key "people" :class "kit-label"} (str (count people) " here · " (str/join ", " (take 4 (distinct people))))))
         (when (and numbers (seq metrics)) (el/p {:key "numbers"} (str/join " · " (for [[k v] metrics] (str k " " (text v))))))]))))

(defn button [{:keys [key kind disabled on-click]} children]
  (el/button {:key key :type "button" :class (if (= kind "main") "btn desk-action" "kit-button") :disabled (boolean disabled)
              :on-click (fn [_] (on-click nil))} (vec children)))

(defn records
  "A table: `:columns` of `[key label]`, `:rows` as maps. `on-open` gets the number of the row."
  [{:keys [key columns rows empty on-open]}]
  (if (empty? rows)
    (el/p {:key key :class "kit-note"} (text (or empty "Nothing here yet.")))
    (let [columns (map (fn [c] (if (sequential? c) c [c c])) columns) at (fn [row k] (get row (keyword k)))
          number-column? (into #{} (for [[k] columns :when (every? #(or (nil? %) (number? %)) (map #(at % k) rows))] k))]
      (el/div {:key key :class "kit-records"}
        (el/table {}
          (el/thead {} (el/tr {} (vec (for [[k label] columns] (el/th {:key k :class (when (number-column? k) "number")} (text label))))))
          (el/tbody {}
            (vec (for [[i r] (map-indexed vector rows)]
                   (el/tr {:key i :class (when on-open "open") :on-click (fn [_] (when on-open (on-open i)))}
                     (vec (for [[j [k]] (map-indexed vector columns)]
                            (el/td {:key k :class (when (number-column? k) "number")}
                              (if (and on-open (zero? j)) (el/button {:class "wiki-link"} (text (at r k))) (text (at r k))))))))))))))) 

;; Charts

(defn- ticks [low high]
  (let [span (max (- high low) 1e-9) raw (/ span 4) ten (js/Math.pow 10 (js/Math.floor (js/Math.log10 raw)))
        step (* ten (some #(when (>= % (/ raw ten)) %) [1 2 5 10]))]
    (vec (for [i (range (js/Math.floor (/ low step)) (inc (js/Math.ceil (/ high step))))] (* i step)))))

(defn chart
  "`:kind` line or bars. `:x` the labels or numbers below, `:series` of
   `{:label :values}`, at most four, all in the same `:unit`."
  [{:keys [key kind title unit x series]}]
  (let [series (vec (take 4 series)) n (apply max 0 (map (comp count :values) series))
        all (filter number? (mapcat :values series)) bars? (= kind "bars")
        name-of (fn [i] (text (nth x i (inc i))))]
    (el/element :figure {:key key :class "kit-chart"}
      (el/element :figcaption {} (el/strong {} (text title)) (when unit (el/span {} (str " " unit)))
        (when (> (count series) 1)
          (el/span {:class "kit-legend"} (vec (for [[i s] (map-indexed vector series)] (el/span {:key i :class (str "series-" i)} (text (:label s))))))))
      (if (or (empty? all) (and (not bars?) (< n 2)))
        (el/p {:class "kit-note"} "Nothing to draw yet.")
        (let [w 640 h 200 left 44 bottom 22 top 8
              ys (ticks (if bars? (min 0 (apply min all)) (apply min all)) (max (apply max all) (if bars? 0 (apply min all))))
              low (first ys) high (last ys)
              y (fn [v] (+ top (* (- h top bottom) (- 1 (/ (- v low) (max 1e-9 (- high low)))))))
              slot (/ (- w left 8) (if bars? n (max 1 (dec n))))
              px (fn [i] (+ left (* slot (if bars? (+ i 0.5) i))))
              every (max 1 (js/Math.ceil (/ n (if bars? 10 7))))
              tip (fn [i] (str (name-of i) "\n" (str/join "\n" (for [s series] (str (:label s) ": " (text (nth (:values s) i nil)) (when unit (str " " unit)))))))]
          (el/svg {:viewBox (str "0 0 " w " " h) :role "img" :aria-label (str (text title) ". Values are in the table below.")}
            (el/element :g {:class "kit-grid"}
              (vec (for [t ys] (el/element :g {:key t} (el/element :line {:x1 left :x2 (- w 8) :y1 (y t) :y2 (y t)}) (el/element "text" {:x (- left 6) :y (+ (y t) 4) :text-anchor "end"} (text t)))))
              (vec (for [i (range 0 n every)] (el/element "text" {:key (str "x" i) :x (px i) :y (- h 5) :text-anchor (if (or bars? (< 0 i (dec n))) "middle" (if (zero? i) "start" "end"))} (name-of i)))))
            (vec (for [[k s] (map-indexed vector series)]
                   (if bars?
                     (let [each (/ (min 48 (* slot 0.7)) (count series))]
                       (el/element :g {:key k :class (str "series-" k)}
                         (vec (for [[i v] (map-indexed vector (:values s)) :when (number? v)]
                                (el/element :rect {:key i :rx 3 :x (+ (px i) (* each (- k (/ (count series) 2))) 1) :width (max 1 (- each 2))
                                          :y (min (y v) (y 0)) :height (max 1 (js/Math.abs (- (y v) (y 0))))})))))
                     (el/element :path {:key k :class (str "series-" k)
                               :d (str "M" (str/join "L" (for [[i v] (map-indexed vector (:values s)) :when (number? v)] (str (.toFixed (px i) 1) "," (.toFixed (y v) 1)))))}))))
            ;; A strip per place on the axis is easier to hit than a line.
            (el/element :g {:class "kit-hover"}
              (vec (for [i (range n)]
                     (el/element :g {:key i} (el/element :rect {:x (- (px i) (/ slot 2)) :y top :width slot :height (- h top bottom)})
                       (el/element :line {:x1 (px i) :x2 (px i) :y1 top :y2 (- h bottom)}) (el/title {} (tip i)))))))))
      (when (seq all)
        (el/details {} (el/summary {} "Table")
          (el/table {} (el/tbody {} (vec (for [i (range 0 n (max 1 (js/Math.ceil (/ n 50))))]
                                           (el/tr {:key i} (el/th {} (name-of i)) (vec (for [[k s] (map-indexed vector series)] (el/td {:key k} (text (nth (:values s) i nil)))))))))))))))
