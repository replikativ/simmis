(ns is.simm.sheet.rules
  "Conditional formatting. The server turns every kind of rule into formulas,
   written for the first cell of the first area:
     {:areas [[r0 c0 r1 c1]] :formula \"B2>100\" :look {:fill \"#ffc7ce\"} :stop true}
     {:areas […] :points [{:formula \"MIN($B$2:$B$9)\" :color \"#f8696b\"} …]}
     {:areas […] :points [low high] :bar \"#638ec6\"}"
  (:require [is.simm.sheet.book :as b]
            [rechentafel.cell :as c]
            [rechentafel.parser :as parser]
            [rechentafel.rc :as rc]))

(defn- parsed [formula [r k]] (try (rc/normalize (parser/parse formula) r k) (catch #?(:clj Exception :cljs :default) _ nil)))

(defn prepare "The rules of a sheet, ready to ask about cells of this book." [book sheet]
  (vec (for [{:keys [areas formula points] :as rule} (get-in book [:sheets sheet :rules]) :let [from (first areas) base (c/pack sheet (first from) (second from))]]
         (cond-> rule
           formula (assoc :ast (parsed formula from))
           points (assoc :points (mapv (fn [{:keys [formula color]}]
                                         {:color color :at (let [v (some->> (parsed formula from) (#(rc/resolve-at % (first from) (second from))) (b/evaluate book base))] (when (= :num (:t v)) (:v v)))}) points))))))

(defn- channels [hex] (mapv #(#?(:clj (fn [s] (Integer/parseInt s 16)) :cljs (fn [s] (js/parseInt s 16))) (subs hex % (+ 2 %))) [1 3 5]))
(defn- hex [ns] (apply str "#" (map #(let [n (Math/round (double %)) s #?(:clj (Integer/toString (int n) 16) :cljs (.toString n 16))] (if (= 1 (count s)) (str "0" s) s)) ns)))

(defn- blend [points x]
  (let [points (sort-by :at points)]
    (cond (<= x (:at (first points))) (:color (first points))
          (>= x (:at (last points))) (:color (last points))
          :else (some (fn [[a z]] (when (<= (:at a) x (:at z))
                                    (let [t (if (== (:at a) (:at z)) 0 (/ (- x (:at a)) (- (:at z) (:at a))))]
                                      (hex (map (fn [p q] (+ p (* t (- q p)))) (channels (:color a)) (channels (:color z))))))) (partition 2 1 points)))))

(defn look "What the prepared rules add to the style of a cell, the first rule wins." [book rules id]
  (let [r (c/row id) k (c/col id)]
    (reduce (fn [style {:keys [areas ast look points bar stop]}]
              (if-not (some #(b/inside? % r k) areas) style
                (if points
                  (let [{:keys [t v]} (b/value book id)]
                    (cond (or (not= :num t) (some (comp nil? :at) points)) style
                          bar (let [[low high] (map :at points)] (merge {:bar {:color bar :part (max 0 (min 1 (if (== low high) 1 (/ (- v low) (- high low)))))}} style))
                          :else (merge {:fill (blend points v)} style)))
                  (let [{:keys [t v]} (when ast (b/evaluate book id (rc/resolve-at ast r k)))]
                    (if (or (and (= :bool t) v) (and (= :num t) (not (zero? v))))
                      (cond-> (merge look style) stop reduced) style)))))
            {} rules)))
