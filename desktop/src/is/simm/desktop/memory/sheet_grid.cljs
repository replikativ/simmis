(ns is.simm.desktop.memory.sheet-grid
  "The cells and headings of a sheet. What is visible is computed as plain data,
   Spindel brings the page in line with it, part by part."
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.sheet-chart :as chart]
            [is.simm.desktop.memory.sheet-paint :as paint :refer [extent head merged-at side]]
            [is.simm.sheet.book :as b]
            [is.simm.sheet.rules :as rules]
            [is.simm.sheet.session :as s]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.dom.elements :as el :include-macros true]
            [org.replikativ.spindel.dom.foreach :refer [ifor-each]]
            [org.replikativ.spindel.incremental.interval :as iv]
            [rechentafel.cell :as c]))

(defn- px [styles] (into {} (keep (fn [[k v]] (when (some? v) [k (if (number? v) (str v "px") v)]))) styles))

;; -------------------------------------------------------------- what is shown

(defn- fitted "A number that does not fit loses decimals, or shows as ####." [text format width style]
  (if (<= (paint/text-width text style) (- width 5)) text
      (let [n (js/Number text) places (when (and (contains? #{nil "General"} format) (js/isFinite n)) (- (js/Math.floor (/ (- width 8) 7.6)) (count (str (js/Math.trunc n))) 1))]
        (if (and places (>= places 0)) (str (js/Number (.toFixed n (min 20 places)))) "####"))))

(defn- cell [session {:keys [cols merged rules] :as geo} dark? r k x0 y0]
  (let [{:keys [now sheet]} session id (c/pack sheet r k) cell (get-in now [:cells id]) joined (merged-at merged r k) [x y w h] (extent geo (or joined [r k r k]))]
    (when (and (or cell joined (seq rules)) (pos? w) (pos? h) (or (nil? joined) (= [r k] (take 2 joined))))
      (let [{:keys [t] :as value} (b/value now id) {:keys [bold italic underline strike size fill align valign wrap format bar] :as style} (merge (b/style-of now cell) (rules/look now rules id))
            text (b/shown now id) {:keys [link note]} cell ink (or (b/ink format value) (:ink style)) align (or align (case t :num "right" (:bool :err) "center" "left"))
            wide (if (and (= t :str) (not wrap) (not joined) (not= align "center")) (+ 9 (paint/text-width text style)) 0)
            free? #(= "" (b/shown now (c/pack sheet r %)))
            ;; Text runs over empty neighbours, numbers never do.
            [x w] (cond (<= wide w) [x w]
                        (= align "right") (loop [j (dec k) x x w w] (if (and (<= 0 j) (< w wide) (free? j)) (let [n ((:size cols) j)] (recur (dec j) (- x n) (+ w n))) [x w]))
                        :else (loop [j (inc k) w w] (if (and (< (- j k) 20) (< w wide) (free? j)) (recur (inc j) (+ w ((:size cols) j))) [x w])))
            text (if (= t :num) (fitted text format w style) text)
            look #(b/style-of now (get-in now [:cells (c/pack sheet %1 %2)]))
            ;; Two cells side by side may both have the line between them.
            edges (filter #(and (style %) (not (case % :left (and (pos? k) (:right (look r (dec k)))) :top (and (pos? r) (:bottom (look (dec r) k))) nil))) [:top :bottom :left :right])]
        (when (or (not= "" text) fill bar (some style [:top :bottom :left :right]) joined note)
          {:id k :text text :note? (some? note)
           :title (when (or note link) (str/join "\n" (remove nil? [note (when link (str link "\nCtrl+click opens it"))])))
           :class (str "sheet-cell" (when (= t :err) " sheet-error") (when wrap " wrap") (when link " sheet-link"))
           :style (into (px {:left (- x x0) :top (- y y0) :width (if (:right style) w (dec w)) :height (if (:bottom style) h (dec h)) :text-align align :justify-content (case valign "top" "flex-start" "center" "center" nil)
                             :font-weight (when bold "600") :font-style (when italic "italic") :font-size (when size (* 1.18 size))
                             :text-decoration (when (or underline strike) (str (when underline "underline ") (when strike "line-through")))
                             :color (when (and ink (not link)) (paint/ink dark? fill ink)) :background-color (cond fill (paint/paper dark? fill) joined "var(--sheet-paper)")
                             :background-image (when bar (let [p (str (js/Math.round (* 100 (:part bar))) "%") color (str "color-mix(in srgb, " (:color bar) " 45%, transparent)")] (str "linear-gradient(90deg," color " " p ",transparent " p ")")))})
                        (map (fn [e] [(keyword (str "border-" (name e))) "1px solid var(--sheet-edge)"])) edges)})))))

(defn- row "The cells of a row between two columns. Scrolling and selecting ask for the same ones again." [^js el session geo dark? part r k0 k1 x0 y0]
  (let [basis [(:now session) geo dark?] ^js seen (.-rows el)
        ^js rows (if (and seen (every? true? (map identical? basis (.-basis seen)))) (.-rows seen) (let [m (js/Map.)] (set! (.-rows el) #js {:basis basis :rows m}) m))
        k (str part " " r " " k0 " " k1)]
    (or (.get rows k)
        (let [v {:id r :cells (into [] (keep #(cell session geo dark? r % x0 y0)) (range k0 (inc k1)))}]
          (.set rows k v) v))))

(defn- lines [{:keys [rows cols]} [r0 r1] [c0 c1] x0 y0]
  (into (into [] (comp (filter #(pos? ((:size cols) %))) (map (fn [k] {:id (str "c" k) :class "sheet-line down" :style (px {:left (- (+ ((:start cols) k) ((:size cols) k)) x0 1)})}))) (range c0 (inc c1)))
        (comp (filter #(pos? ((:size rows) %))) (map (fn [r] {:id (str "r" r) :class "sheet-line across" :style (px {:top (- (+ ((:start rows) r) ((:size rows) r)) y0 1)})}))) (range r0 (inc r1))))

(defn- box [class geo area x0 y0]
  (let [[x y w h] (extent geo area)] {:id class :class class :style (px {:left (- x x0 1) :top (- y y0 1) :width (inc w) :height (inc h)})}))

(defn- drawings "Charts and pictures that reach into a part of the view." [^js el session {:keys [rows cols]} dark? part [r0 r1] [c0 c1] x0 y0]
  (let [{:keys [now sheet]} session {:keys [charts pictures]} (s/current session) tint #(paint/mark dark? %)]
    (when-not (.-drawn el) (set! (.-drawn el) (js/Map.)))
    (for [[kind i {[a ay b* bx d dy e ex] :at :as it}] (concat (map-indexed #(vector :picture %1 %2) pictures) (map-indexed #(vector :chart %1 %2) charts))
          :when (and a (<= a r1) (>= d r0) (<= b* c1) (>= e c0))
          :let [x (+ ((:start cols) b*) bx) y (+ ((:start rows) a) ay) w (max 20 (- (+ ((:start cols) e) ex) x)) h (max 20 (- (+ ((:start rows) d) dy) y))
                chart? (= :chart kind) k (str part kind i) basis [it w h dark? sheet (when chart? (:wb now))] [seen version node] (.get (.-drawn el) k)
                same? (and seen (every? true? (map #(or (identical? %1 %2) (= %1 %2)) (butlast seen) (butlast basis))) (identical? (last seen) (last basis)))
                version (if same? version (inc (or version 0)))
                node (cond same? node chart? (chart/draw now sheet it (:accents now) tint w h))]]
      (do (when-not same? (.set (.-drawn el) k [basis version node]))
          ;; A chart that changed is another element.
          {:id (str k "-" version) :kind kind :node node :src (:src it) :index i
           :class (str "sheet-drawing" (when chart? " sheet-chart") (when (and chart? (= i (.-chart el))) " on"))
           :style (px {:left (- x x0) :top (- y y0) :width w :height h})}))))

(defn- heads "Row numbers or column letters." [{:keys [rows cols]} [r0 c0 r1 c1] [a z] column? offset grips? margin]
  (into [] (for [i (range a (inc z)) :let [ax (if column? cols rows) size ((:size ax) i) from (+ offset ((:start ax) i))] :when (pos? size)]
             {:id (str (if column? "c" "r") i) :text (if column? (b/column i) (str (inc i))) :index i :grip (when grips? (if column? "col" "row"))
              :class (str "sheet-head" (when (if column? (<= c0 i c1) (<= r0 i r1)) " on"))
              :style (px (if column? {:left from :width size :height head :top 0 :margin-left margin} {:top from :height size :width side :left 0 :line-height size :margin-top margin}))})))

(defn frame "Everything the page shows of a sheet now." [^js el]
  (let [{:keys [scroll editor]} (.-parts el) session @(.-session el) {:keys [rows cols fr fc fx fy merged] :as geo} (paint/geometry el session) dark? (paint/dark?)
        {:keys [sheet]} session {:keys [filter plain choices]} (s/current session) edit? (not (.-readonly el))
        [x y w h] (if scroll [(.-scrollLeft scroll) (.-scrollTop scroll) (.-clientWidth scroll) (.-clientHeight scroll)] [0 0 0 0]) [ur uc] (s/used session) [cr cc] (:cursor session)
        rows-n (min b/max-row (max 60 (+ 30 ur) (+ 10 (if (= cr b/max-row) 0 cr)) (+ 20 ((:at rows) (+ y h))))) cols-n (min b/max-col (max 26 (+ 6 uc) (+ 3 (if (= cc b/max-col) 0 cc))))
        [r0 c0 r1 c1 :as area] (let [[a b c d] (s/rect session)] [a b (min c rows-n) (min d cols-n)]) [ar ac] (:anchor session) active (or (merged-at merged ar ac) [ar ac ar ac])
        visible (fn [{:keys [at]} from to last] [(at from) (min last (at to))]) vr (visible rows (+ fy y) (+ y h) rows-n) vc (visible cols (+ fx x) (+ x w) cols-n)
        around (fn [[a z] m0 m1] (reduce (fn [[a z] mg] (if (and (<= (nth mg m0) z) (>= (nth mg m1) a)) [(min a (nth mg m0)) z] [a z])) [a z] merged))
        choice? (and edit? (some (fn [{:keys [areas]}] (some #(b/inside? % ar ac) areas)) choices))
        arrow (fn [kind r k x0 y0 label on?]
                (let [[cx cy cw ch] (extent geo [r k r k])]
                  {:id (str kind k) :kind :arrow :label label :index k :class (str "sheet-arrow " kind (when on? " on"))
                   :style (px {:left (- (+ cx cw) x0 (if (= kind "choose") 0 18)) :top (- (+ cy (max 0 (/ (- ch 18) 2))) y0)})}))
        layer (fn [part rs cs x0 y0]
                (when (and (<= (first rs) (second rs)) (<= (first cs) (second cs)))
                  (let [rs* (around rs 0 2) cs* (around cs 1 3) main? (= part :main)
                        ;; Text may run in from cells to the left of the view.
                        k0 (max (if main? fc 0) (- (first cs*) (if (= cs vc) 8 0)))]
                    {:lines (if plain [] (lines geo rs cs x0 y0))
                     :rows (into [] (map #(row el session geo dark? part % k0 (second cs*) x0 y0)) (range (if main? (max fr (first rs*)) (first rs*)) (inc (second rs*))))
                     :over (into [] (remove nil?)
                                 (concat (when-let [[a b* _ d] (:area filter)]
                                           (when (and (<= (first rs) a (second rs)) edit?) (for [k (range (max b* (first cs)) (inc (min d (second cs))))] (arrow "filter" a k x0 y0 "Filter this column" (contains? (:shown filter) k)))))
                                         (drawings el session geo dark? part rs cs x0 y0)
                                         [(when (not= (take 2 area) (drop 2 area)) (box "sheet-area" geo area x0 y0))
                                          (when-let [cut (.-cutting el)] (when (= sheet (:sheet cut)) (assoc (box "sheet-filling" geo (:rect cut) x0 y0) :id "cut")))
                                          (box "sheet-cursor" geo active x0 y0)
                                          (when-let [[a b*] (.-filling el)] (box "sheet-filling" geo [(min r0 a) (min c0 b*) (max r1 a) (max c1 b*)] x0 y0))
                                          (when choice? (arrow "choose" ar ac x0 y0 "Choose a value" false))
                                          (when edit? {:id "handle" :class "sheet-handle" :style (px {:left (- (+ ((:start cols) c1) ((:size cols) c1)) x0 4) :top (- (+ ((:start rows) r1) ((:size rows) r1)) y0 4)})})]))})))
        total-w ((:start cols) (inc cols-n)) total-h ((:start rows) (inc rows-n))
        ;; The editor floats over the cell it belongs to.
        at (when-let [[r k] (.-editing el)]
             (let [[cx cy cw ch] (extent geo (or (merged-at merged r k) [r k r k]))] {:left (+ side cx (if (< k fc) x 0) -1) :top (+ head cy (if (< r fr) y 0) -1) :min-width (inc cw) :min-height (inc ch)}))
        parts {:main (layer :main vr vc fx fy) :top (layer :top [0 (dec fr)] vc fx 0) :left (layer :left vr [0 (dec fc)] 0 fy) :corner (layer :corner [0 (dec fr)] [0 (dec fc)] 0 0)}
        {:keys [main top left corner]} (update-vals parts #(dissoc % :over)) over #(or (:over (parts %)) [])]
    {:canvas {:class (str "sheet-canvas" (when (pos? fr) " frozen-rows") (when (pos? fc) " frozen-columns"))
              :style {:grid-template-columns (str (+ side fx) "px " (- total-w fx) "px") :grid-template-rows (str (+ head fy) "px " (- total-h fy) "px")}}
     :main main :top top :left left :corner corner
     ;; Selecting changes only what lies over the cells.
     :main-over (over :main) :top-over (over :top) :left-over (over :left) :corner-over (over :corner)
     :top-heads (heads geo area vc true (- fx) edit? nil) :left-heads (heads geo area vr false (- fy) edit? nil)
     :corner-heads (into (heads geo area [0 (dec fc)] true 0 edit? side) (heads geo area [0 (dec fr)] false 0 edit? head))
     :typing (when at (merge {:editor (px at) :below (px {:left (:left at) :top (+ (:top at) (max (dec (:min-height at)) (if editor (.-offsetHeight editor) 0)) 2)})}
                             (select-keys (.-suggested el) [:names :at])))}))

;; ----------------------------------------------------------------- the page

(defn- cell-view [{:keys [id class style text title note?]}]
  (el/div {:key id :class class :style style :title title} text (when note? (el/i {:class "sheet-note"}))))
(defn- line-view [{:keys [id class style]}] (el/i {:key id :class class :style style}))
(defn- over-view [{:keys [id kind class style label index node src]}]
  (case kind
    :arrow (el/button {:key id :type "button" :class class :style style :tabindex "-1" :aria-label label :data-column index} "▾")
    :picture (el/img {:key id :class class :style style :src src :alt "Picture in the workbook" :data-index index})
    :chart (el/div {:key id :class class :style style :data-index index :ref (fn [^js host] (when host (.replaceChildren host node)))})
    (el/div {:key id :class class :style style})))
(defn- head-view [{:keys [id class style text grip index]}]
  (el/div {:key id :class class :style style} text (when grip (el/i {:class "sheet-grip" :data-axis grip :data-index index}))))

(defn- row-view [{:keys [id cells]}] (el/div {:key id} (mapv cell-view cells)))

(defn- listed [world part source view]
  (sp/with-world world (sp/spin (let [items (iv/get-new (sp/track source))] (el/div {:key part} (ifor-each :id items view))))))

(defn- layer "The cells of one part of the sheet." [world part class style source over]
  (sp/with-world world
    (sp/spin (let [{:keys [lines rows]} (iv/get-new (sp/track source))]
               (el/div {:key part :class class :style style}
                 (el/div {} (ifor-each :id (or lines []) line-view))
                 (el/div {} (ifor-each :id (or rows []) row-view))
                 (sp/await over))))))



(defn- typing "What is being typed belongs to the text area. Here is only where it floats." [world source]
  (sp/with-world world
    (sp/spin (let [{:keys [editor names at below]} (iv/get-new (sp/track source))]
               (el/div {:class "sheet-typing"}
                 (el/textarea {:class "sheet-editor" :aria-label "Cell" :spellcheck "false" :rows "1" :hidden (nil? editor) :style (or editor {})})
                 (el/div {:class "sheet-suggest" :hidden (empty? names) :style (or below {})}
                   (ifor-each :id (into [] (map-indexed (fn [i n] {:id n :on? (= i at)})) names)
                     (fn [{:keys [id on?]}] (el/div {:key id :class (when on? "on") :data-name id} id)))))))))

(defn canvas "The sheet as spins of `world`, the first one holds the others." [world sources]
  (let [overs (into {} (for [k [:main :top :left :corner]] [k (listed world (str (name k) "-over") (sources (keyword (str (name k) "-over"))) over-view)]))
        part (fn [k class style] (layer world (name k) class style (sources k) (overs k))) headings (fn [k] (listed world (name k) (sources k) head-view))
        main (part :main "sheet-main" {}) top (part :top "sheet-layer" (px {:top head})) left (part :left "sheet-layer" (px {:left side})) corner (part :corner "sheet-layer" (px {:top head :left side}))
        top-heads (headings :top-heads) left-heads (headings :left-heads) corner-heads (headings :corner-heads) editor (typing world (:typing sources))]
    [(sp/with-world world
       (sp/spin (let [{:keys [class style]} (iv/get-new (sp/track (:canvas sources)))]
                  (el/div {:class class :style style}
                    (el/div {:class "sheet-corner"} (sp/await corner) (el/div {:class "sheet-head sheet-origin" :aria-label "Select everything"}) (sp/await corner-heads))
                    (el/div {:class "sheet-top"} (sp/await top) (sp/await top-heads))
                    (el/div {:class "sheet-left"} (sp/await left) (sp/await left-heads))
                    (sp/await main)
                    (sp/await editor)))))
     main top left corner top-heads left-heads corner-heads editor (overs :main) (overs :top) (overs :left) (overs :corner)]))
