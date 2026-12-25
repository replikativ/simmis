(ns is.simm.desktop.memory.sheet-paint
  "Colours and positions of a sheet on this page."
  (:require [clojure.string :as str]
            [is.simm.sheet.book :as b]
            [is.simm.sheet.rules :as rules]
            [is.simm.sheet.session :as s]
            [rechentafel.cell :as c]))

(def head 24)
(def side 46)

(defn make [tag class & kids]
  (let [el (.createElement js/document tag)] (when class (set! (.-className el) class))
    (doseq [k (flatten kids) :when k] (.append el k)) el))
(defn css! "Set styles, numbers are pixels." [^js el styles]
  (doseq [[k v] styles :when (some? v)] (.setProperty (.-style el) (name k) (if (number? v) (str v "px") v))) el)

;; ------------------------------------------------------------------- colours

(defn- linear [x] (let [x (/ x 255)] (if (<= x 0.04045) (/ x 12.92) (js/Math.pow (/ (+ x 0.055) 1.055) 2.4))))
(defn- gamma [x] (js/Math.round (* 255 (max 0 (min 1 (if (<= x 0.0031308) (* 12.92 x) (- (* 1.055 (js/Math.pow x (/ 1 2.4))) 0.055)))))))
(defn- relight "The colour with its perceived lightness, 0 to 1, changed by `f`, and stronger by `more`." [hex f & [more]]
  (let [[r g b] (map #(linear (js/parseInt (subs hex % (+ 2 %)) 16)) [1 3 5]) cube js/Math.cbrt
        l (cube (+ (* 0.4122214708 r) (* 0.5363325363 g) (* 0.0514459929 b))) m (cube (+ (* 0.2119034982 r) (* 0.6806995451 g) (* 0.1073969566 b))) s (cube (+ (* 0.0883024619 r) (* 0.2817188376 g) (* 0.6299787005 b)))
        L (+ (* 0.2104542553 l) (* 0.7936177850 m) (* -0.0040720468 s)) A (+ (* 1.9779984951 l) (* -2.4285922050 m) (* 0.4505937099 s)) B (+ (* 0.0259040371 l) (* 0.7827717662 m) (* -0.8086757660 s))
        A (* A (or more 1)) B (* B (or more 1)) L (f L) l (js/Math.pow (+ L (* 0.3963377774 A) (* 0.2158037573 B)) 3) m (js/Math.pow (- L (* 0.1055613458 A) (* 0.0638541728 B)) 3) s (js/Math.pow (- L (* 0.0894841775 A) (* 1.2914855480 B)) 3)]
    (str "rgb(" (str/join " " (map gamma [(+ (* 4.0767416621 l) (* -3.3077115913 m) (* 0.2309699292 s)) (+ (* -1.2684380046 l) (* 2.6097574011 m) (* -0.3413193965 s)) (+ (* -0.0041960863 l) (* -0.7034186147 m) (* 1.7076147010 s))])) ")")))

(defn- grey? [hex] (let [ns (map #(js/parseInt (subs hex % (+ 2 %)) 16) [1 3 5])] (< (- (reduce max ns) (reduce min ns)) 9)))
(def night
  "A file chooses its colours for white paper. On a dark page light and dark
   change places, so that text keeps its contrast to what is behind it."
  (memoize (fn [hex] (if (grey? hex) (relight hex #(+ 0.145 (* 0.77 (- 1 %)))) (relight hex #(max 0.27 (+ 0.145 (* 0.77 (- 1 %)))) 1.5)))))
(def ^:private night-ink "Text without a fill behind it stays bright enough to read." (memoize (fn [hex] (relight hex #(max 0.72 (+ 0.145 (* 0.77 (- 1 %))))))))
(def ^:private night-mark (memoize (fn [hex] (relight hex #(max % 0.6)))))
(defn dark? [] (= "dark" (.-colorScheme (js/getComputedStyle (.-documentElement js/document)))))
(defn- hex? [x] (and (string? x) (re-matches #"#[0-9a-fA-F]{6}" x)))
(defn mark "A colour in a chart." [dark? x] (if (and dark? (hex? x)) (night-mark x) x))
(defn paper "A colour of the file for this page." [dark? x] (if (and dark? (hex? x)) (night x) x))

(defn ink "The colour of text on `fill`, or on the page." [dark? fill x] (if (and dark? (not fill) (hex? x)) (night-ink x) (paper dark? x)))

;; ------------------------------------------------------------------ geometry

(def ^:private measuring (delay (.getContext (.createElement js/document "canvas") "2d")))
(defn text-width [text {:keys [size bold italic]}]
  (let [ctx @measuring] (set! (.-font ctx) (str (when italic "italic ") (when bold "600 ") (if size (* 1.18 size) 13) "px Inter, sans-serif")) (.-width (.measureText ctx text))))

(defn- axis "Positions along one axis where most sizes are the same." [sizes default]
  (let [special (vec (sort-by key sizes)) deltas (vec (reductions (fn [d [_ s]] (+ d (- s default))) 0 special)) at (mapv key special)
        before (fn [i] (loop [lo 0 hi (count at)] (if (< lo hi) (let [mid (quot (+ lo hi) 2)] (if (< (at mid) i) (recur (inc mid) hi) (recur lo mid))) lo)))
        start (fn [i] (+ (* i default) (deltas (before i))))]
    {:start start :size (fn [i] (get sizes i default))
     :at (fn [x] (loop [lo 0 hi b/max-row] (if (< lo hi) (let [mid (js/Math.ceil (/ (+ lo hi) 2))] (if (<= (start mid) x) (recur mid hi) (recur lo (dec mid)))) lo)))}))

(defn- natural-heights "Rows without a height of their own grow with large and wrapped text." [{:keys [now sheet]} {:keys [heights height widths width merged]}]
  (reduce-kv (fn [m id cell]
               (let [r (c/row id) k (c/col id)]
                 (if (or (not= sheet (c/sheet id)) (contains? heights r)) m
                     (let [{:keys [size wrap] :as style} (b/style-of now cell) line (* 1.3 (if size (* 1.18 size) 13))]
                       (if-not (or wrap (and size (> line height))) m
                               (let [text (b/shown now id) room (max 10 (- (get widths k width) 9))
                                     n (if (and wrap (not (some #(b/inside? % r k) merged))) (reduce + (map #(max 1 (js/Math.ceil (/ (* 1.04 (text-width % style)) room))) (str/split text #"\n" -1))) 1)
                                     h (min 540 (js/Math.ceil (+ 3 (* n line))))]
                                 (if (and (not= text "") (> h (max height (get m r 0)))) (assoc m r h) m)))))))
             {} (:cells now)))

(defn geometry [^js el session]
  (let [k [(:now session) (:sheet session) (.-sizing el)]]
    (if (and (.-geo el) (every? true? (map identical? k (first (.-geo el))))) (second (.-geo el))
        (let [{:keys [widths width heights height merged frozen filtered] :as sheet} (s/current session) sizing (.-sizing el)
              widths (if (= :col (:axis sizing)) (into widths (:sizes sizing)) widths) sheet (assoc sheet :widths widths)
              heights (-> (natural-heights session sheet) (into heights) (into (when (= :row (:axis sizing)) (:sizes sizing))) (into (map #(vector % 0)) filtered))
              [fr fc] (or frozen [0 0]) rows (axis heights height) cols (axis widths width)
              geo {:rows rows :cols cols :fr fr :fc fc :fy ((:start rows) fr) :fx ((:start cols) fc) :merged merged :rules (rules/prepare (:now session) (:sheet session))}]
          (set! (.-geo el) [k geo]) geo))))

(defn merged-at [merged r k] (some #(when (b/inside? % r k) %) merged))
(defn extent "[left top width height] of an area on the whole sheet." [{:keys [rows cols]} [r0 c0 r1 c1]]
  (let [x ((:start cols) c0) y ((:start rows) r0)] [x y (- (+ ((:start cols) c1) ((:size cols) c1)) x) (- (+ ((:start rows) r1) ((:size rows) r1)) y)]))
