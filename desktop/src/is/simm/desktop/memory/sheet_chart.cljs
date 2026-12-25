(ns is.simm.desktop.memory.sheet-chart
  "A chart of a workbook as SVG, drawn from the current values of its cells."
  (:require [clojure.string :as str]
            [is.simm.sheet.book :as b]))

(defn- svg [tag attrs & kids]
  (let [el (.createElementNS js/document "http://www.w3.org/2000/svg" tag)]
    (doseq [[k v] attrs :when (some? v)] (.setAttribute el (name k) v))
    (doseq [k (flatten kids) :when k] (.append el k)) el))
(defn- tip [el text] (.append el (svg "title" {} text)) el)
(defn- words [x y text attrs] (svg "text" (merge {:x x :y y :fill "currentColor" :font-size 11} attrs) text))
(defn- fit [text n] (if (> (count text) n) (str (subs text 0 (max 1 (dec n))) "…") text))

(defn- ticks "Round values that cover low to high." [low high n]
  (let [span (if (== low high) 1 (- high low)) raw (/ span n) power (js/Math.pow 10 (js/Math.floor (js/Math.log10 raw)))
        step (* power (let [f (/ raw power)] (cond (<= f 1) 1 (<= f 2) 2 (<= f 5) 5 :else 10))) from (js/Math.floor (/ low step)) to (js/Math.ceil (/ high step))]
    (mapv #(js/Number (.toPrecision (* % step) 12)) (range from (inc (max to (inc from)))))))

(defn- read-series [book i accents {:keys [series]}]
  (vec (map-indexed (fn [n {:keys [name name-ref categories values color type]}]
                      (let [ids (b/reference book values i) labels (when categories (b/reference book categories i)) number #(let [v (b/value book %)] (when (= :num (:t v)) (:v v)))]
                        {:name (or (some->> (when name-ref (b/reference book name-ref i)) (map #(b/shown book %)) (remove str/blank?) seq (str/join " ")) name (str "Series " (inc n)))
                         :values (mapv number ids) :shown (mapv #(b/shown book %) ids) :format (when (seq ids) (b/format-of book (get-in book [:cells (first ids)])))
                         :labels (mapv #(b/shown book %) labels) :xs (when labels (mapv number labels))
                         :color (or color (nth accents (mod n (count accents)))) :type type})) series)))

(defn- legend [entries w y]
  (let [size #(+ 24 (* 6.2 (count %))) entries (mapv (fn [[t c]] [(fit t 22) c]) entries) total (reduce + (map (comp size first) entries)) start (max 6 (/ (- w total) 2))]
    (loop [x start [[text color] & more] entries out []]
      (if (or (nil? text) (> (+ x (size text)) (+ w 4))) out
          (recur (+ x (size text)) more (conj out (svg "rect" {:x x :y (- y 8) :width 9 :height 9 :rx 2 :fill color}) (words (+ x 14) y text {})))))))

(defn- pie [{:keys [values labels shown]} accents tint hole? w top h]
  (let [total (reduce + (map #(max 0 (or % 0)) values)) r (max 10 (- (/ (min w h) 2) 10)) cx (/ w 2) cy (+ top (/ h 2))]
    (when (pos? total)
      (loop [i 0 at (- (/ js/Math.PI 2)) out []]
        (if (= i (count values)) out
            (let [v (max 0 (or (values i) 0)) part (/ v total) to (+ at (* 2 js/Math.PI part)) p (fn [a r] (str (+ cx (* r (js/Math.cos a))) " " (+ cy (* r (js/Math.sin a))))) inner (if hole? (* 0.55 r) 0) mid (/ (+ at to) 2)
                  path (if (> part 0.9999) (str "M" (p 0 r) "A" r " " r " 0 1 1 " (p js/Math.PI r) "A" r " " r " 0 1 1 " (p 0 r) "Z")
                           (str "M" (p at r) "A" r " " r " 0 " (if (> part 0.5) 1 0) " 1 " (p to r) "L" (p to inner) (when hole? (str "A" inner " " inner " 0 " (if (> part 0.5) 1 0) " 0 " (p at inner))) "Z"))]
              (recur (inc i) to
                     (cond-> out (pos? v) (conj (tip (svg "path" {:d path :fill (tint (nth accents (mod i (count accents)))) :stroke "var(--sheet-paper)" :stroke-width 2}) (str (get labels i (inc i)) ": " (get shown i) " (" (js/Math.round (* 100 part)) "%)")))
                             (> part 0.07) (conj (words (+ cx (* (if hole? 0.78 0.66) r (js/Math.cos mid))) (+ cy 4 (* (if hole? 0.78 0.66) r (js/Math.sin mid))) (str (js/Math.round (* 100 part)) "%") {:text-anchor "middle" :fill "#fff" :font-weight 600 :paint-order "stroke" :stroke "#0006" :stroke-width 2}))))))))))

(defn draw
  "`tint` adapts a colour of the file to the page, `accents` are the theme's."
  [book i {:keys [type title stacked hole] :as chart} accents tint w h]
  (let [series (read-series book i accents chart) pie? (= "pie" type) across? (= "bar" type) scatter? (= "scatter" type)
        labels (or (some #(not-empty (:labels %)) series) []) n (reduce max 0 (map (comp count :values) series))
        top (if (str/blank? title) 12 32) entries (cond pie? (map-indexed (fn [k t] [t (tint (nth accents (mod k (count accents))))]) (:labels (first series))) (next series) (map (juxt :name (comp tint :color)) series))
        bottom (if (seq entries) 26 8) root (svg "svg" {:width w :height h :viewBox (str "0 0 " w " " h) :role "img" :aria-label (str (if (str/blank? title) "Chart" title) ". " (str/join ", " (map :name series)))})
        add! (fn [& els] (doseq [e (flatten els) :when e] (.append root e)))]
    (when-not (str/blank? title) (add! (words (/ w 2) 20 (fit title (js/Math.floor (/ w 7.5))) {:text-anchor "middle" :font-size 14 :font-weight 600})))
    (when (seq entries) (add! (legend entries w (- h 9))))
    (cond
      (or (= "other" type) (not-any? some? (mapcat :values series))) (add! (words (/ w 2) (/ h 2) (if (= "other" type) "This kind of chart is not shown here" "The cells of this chart are empty, gone or not numbers") {:text-anchor "middle" :opacity 0.7}))
      pie? (add! (pie (first series) accents tint hole w top (- h top bottom)))
      :else
      (let [value (fn [s k] (or (get (:values s) k) 0))
            totals (when stacked (mapv (fn [k] (reduce + (map #(js/Math.abs (value % k)) series))) (range n)))
            series (if (= "percent" stacked) (mapv (fn [s] (assoc s :values (mapv #(let [t (totals %)] (if (zero? t) 0 (/ (value s %) t))) (range n)))) series) series)
            all (if stacked (mapcat (fn [k] [(reduce + (filter pos? (map #(value % k) series))) (reduce + (filter neg? (map #(value % k) series)))]) (range n)) (remove nil? (mapcat :values series)))
            low (reduce min all) high (reduce max all) from-zero? (not (or scatter? (and (= "line" type) (pos? low) (> low (* 0.7 high)))))
            marks (ticks (if from-zero? (min 0 low) low) (if from-zero? (max 0 high) high) 5) lo (first marks) hi (peek marks)
            fmt (if (= "percent" stacked) "0%" (:format (first series))) text #(b/shown-value {:t :num :v %} (if (or (nil? fmt) (b/date-format? fmt)) nil fmt))
            tick-texts (mapv text marks) widest (* 6.4 (reduce max 0 (map count tick-texts))) label-width (min (* 0.35 w) (* 6.4 (reduce max 1 (map count labels))))
            left (+ 14 (if across? label-width widest)) right (if across? (max 14 (+ 4 (/ (* 6.4 (count (peek tick-texts))) 2))) 14) foot 18 pw (max 20 (- w left right)) ph (max 20 (- h top bottom foot))
            at (fn [v] (if across? (+ left (* pw (/ (- v lo) (- hi lo)))) (+ top (* ph (- 1 (/ (- v lo) (- hi lo)))))))
            base (at (max lo (min hi 0))) band (/ (if across? ph pw) n) mid (fn [k] (+ (if across? top left) (* band (+ k 0.5))))
            hover (fn [s k] (str (:name s) (when-let [l (get labels k)] (str ", " l)) ": " (or (get (:shown s) k) "")))
            bars (filterv #(#{"column" "bar"} (or (:type %) type)) series)]
        (doseq [[v t] (map vector marks tick-texts)]
          (add! (if across? (svg "line" {:x1 (at v) :x2 (at v) :y1 top :y2 (+ top ph) :stroke "var(--sheet-line)"}) (svg "line" {:x1 left :x2 (+ left pw) :y1 (at v) :y2 (at v) :stroke "var(--sheet-line)"}))
                (if across? (words (at v) (+ top ph 14) t {:text-anchor "middle" :opacity 0.75}) (words (- left 6) (+ (at v) 4) t {:text-anchor "end" :opacity 0.75}))))
        (when-not scatter?
          (let [every (if across? (max 1 (js/Math.ceil (/ 13 band))) (max 1 (js/Math.ceil (/ (min 90 (* 6.6 (reduce max 1 (map count labels)))) band))))]
            (doseq [k (range 0 n every) :let [t (get labels k (str (inc k)))]]
              (add! (if across? (words (- left 6) (+ (mid k) 4) (fit t (js/Math.floor (/ label-width 6))) {:text-anchor "end" :opacity 0.75}) (words (mid k) (+ top ph 14) (fit t 14) {:text-anchor "middle" :opacity 0.75}))))))
        (doseq [[j s] (map-indexed vector bars) k (range n) :let [v (get (:values s) k)] :when (and v (not (zero? v)))]
          (let [m (if stacked 1 (count bars)) thick (max 1 (min 36 (/ (* band 0.72) m))) start (- (mid k) (/ (* thick m) 2)) under (if stacked (reduce + (filter #(= (pos? v) (pos? %)) (map #(value % k) (take j bars)))) 0)
                a (if stacked (at under) base) z (at (+ under v)) p (+ start (if stacked 0 (* j thick))) size (max 1 (js/Math.abs (- z a))) gap (if (> thick 5) 1 0)]
            (add! (tip (if across? (svg "rect" {:x (min a z) :y (+ p gap) :width size :height (max 1 (- thick gap gap)) :rx (min 2 size) :fill (tint (:color s))})
                           (svg "rect" {:x (+ p gap) :y (min a z) :width (max 1 (- thick gap gap)) :height size :rx (min 2 size) :fill (tint (:color s))})) (hover s k)))))
        (add! (if across? (svg "line" {:x1 base :x2 base :y1 top :y2 (+ top ph) :stroke "currentColor" :opacity 0.45}) (svg "line" {:x1 left :x2 (+ left pw) :y1 base :y2 base :stroke "currentColor" :opacity 0.45})))
        (when scatter?
          (let [xs (remove nil? (mapcat #(or (:xs %) (range 1 (inc (count (:values %))))) series)) marks (ticks (reduce min xs) (reduce max xs) 5) x0 (first marks) x1 (peek marks) px #(+ left (* pw (/ (- % x0) (- x1 x0))))]
            (doseq [v marks] (add! (words (px v) (+ top ph 14) (b/general v) {:text-anchor "middle" :opacity 0.75})))
            (doseq [s series k (range (count (:values s))) :let [x (if (:xs s) (get (:xs s) k) (inc k)) y (get (:values s) k)] :when (and x y)]
              (add! (tip (svg "circle" {:cx (px x) :cy (at y) :r 4 :fill (tint (:color s)) :stroke "var(--sheet-paper)" :stroke-width 1.5}) (str (:name s) ": " (get (:labels s) k (inc k)) ", " (get (:shown s) k)))))))
        (doseq [[j s] (map-indexed vector series) :let [kind (or (:type s) type)] :when (#{"line" "area"} kind)]
          (let [under (fn [k] (if stacked (reduce + (map #(value % k) (take j series))) 0)) points (for [k (range n) :let [v (get (:values s) k)] :when v] [k (mid k) (at (+ (under k) v))])
                line (fn [ps] (str/join "L" (map (fn [[_ x y]] (str x " " y)) ps)))]
            (when (seq points)
              (when (= "area" kind) (add! (svg "path" {:d (str "M" (line points) "L" (str/join "L" (map (fn [[k x]] (str x " " (if stacked (at (under k)) base))) (reverse points))) "Z") :fill (tint (:color s)) :opacity 0.35})))
              (add! (svg "path" {:d (str "M" (line points)) :fill "none" :stroke (tint (:color s)) :stroke-width 2 :stroke-linejoin "round"}))
              (doseq [[k x y] points] (add! (tip (svg "circle" {:cx x :cy y :r 3 :fill (tint (:color s))}) (hover s k)) (tip (svg "circle" {:cx x :cy y :r 9 :fill "transparent"}) (hover s k)))))))))
    root))
