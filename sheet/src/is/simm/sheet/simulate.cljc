(ns is.simm.sheet.simulate
  "What a workbook says when some of its numbers are not certain. The sheet
   \"Simulation\" lists them, with the lowest and highest value somebody expects,
   and the results to watch. It is an ordinary sheet: Excel shows it, an
   assistant can write it, and changes to it are reviewed like any other.

   | Kind      | What             | Plan            | Low | Middle | High | Below zero |
   | Uncertain | Projects a month | =Assumptions!B4 | 1   |        | 3    |            |
   | Result    | Lowest balance   | ='Cash plan'!B11 | written after a run          |

   A run draws a value for every uncertain cell and calculates the workbook
   again. The value in the plan is the most likely one. The same seed gives the
   same runs in the browser and on the server."
  (:require [clojure.string :as str]
            [is.simm.sheet.book :as b]
            [rechentafel.cell :as c]
            [rechentafel.eval :as e]))

(def sheet-name "Simulation")
(def ^:private headings ["Kind" "What" "Plan" "Low" "Middle" "High" "Below zero"])
(def max-rows 200)

(defn- number-at [book id] (let [{:keys [t v]} (b/value book id)] (when (= :num t) v)))

(defn- check "Why a line cannot be used, or nil." [{:keys [kind id plan low high]} book]
  (cond (nil? id) "The cell of this line is gone."
        (nil? plan) "This cell has no number."
        (not= :uncertain kind) nil
        (get-in book [:cells id :f]) "This cell has a formula. Mark the number it uses."
        (not (and low high)) "Enter the lowest and highest value."
        (not (<= low plan high)) "The plan must be between the lowest and highest value."
        (= low high) "The lowest and highest value are the same."))

(defn plan "The lines of the simulation sheet, or nil when the workbook has none." [book]
  (when-let [sheet (b/sheet-index book sheet-name)]
    (vec (for [r (range 1 (inc max-rows)) :let [at #(c/pack sheet r %) kind ({"uncertain" :uncertain "result" :result} (str/lower-case (b/shown book (at 0))))] :when kind
               :let [id (first (b/reference book (get-in book [:cells (at 2) :f]) sheet)) line {:row r :kind kind :what (b/shown book (at 1)) :id id :plan (when id (number-at book id)) :low (number-at book (at 3)) :high (number-at book (at 5))}]]
           (assoc line :problem (check line book))))))

;; -------------------------------------------------------- writing the lines

(defn- label "The text left of a cell, or above it." [book id]
  (let [[sheet r k] [(c/sheet id) (c/row id) (c/col id)] text (fn [r k] (let [{:keys [t v]} (b/value book (c/pack sheet r k))] (when (and (= :str t) (not (str/blank? v))) v)))
        beside (some #(text r %) (range (dec k) -1 -1)) above (some #(text % k) (range (dec r) -1 -1))]
    (or beside above (str (:name (nth (:sheets book) sheet)) " " (b/a1 r k)))))

(defn- with-sheet [book]
  (if (b/sheet-index book sheet-name) book
      (let [book (b/perform book [{:sheet sheet-name :add true}]) sheet (b/sheet-index book sheet-name)]
        (-> book
            (b/change (into {} (map-indexed (fn [k text] [(c/pack sheet 0 k) {:v text :look {:bold true}}])) headings))
            (b/perform [{:sheet sheet-name :size "B" :pixels 190}])))))

(defn mark "List a cell as uncertain, or as a result to watch. Without a range, start at a fifth below and above." [book id kind]
  (let [book (with-sheet book) sheet (b/sheet-index book sheet-name) lines (plan book) plan (number-at book id)
        row (inc (transduce (map :row) max 0 lines)) at #(c/pack sheet row %) look {:format (b/format-of book (get-in book [:cells id]))}
        near (fn [k] (let [x (+ plan (* k 0.2 (abs plan)))] (cond (and (== plan (Math/round (double plan))) (<= 5 (abs plan))) (Math/round (double x)) (== plan (Math/round (double plan))) (+ plan k) :else (b/rounded x))))]
    (some-> (cond (nil? plan) "Select a cell with a number."
                  (some #(and (= id (:id %)) (= kind (:kind %))) lines) "This cell is already listed."
                  (> row max-rows) "The simulation has no more room."
                  (= sheet (c/sheet id)) "Select a cell of the plan itself."
                  (and (= :uncertain kind) (get-in book [:cells id :f])) "This cell has a formula. Mark the number it uses.")
            b/refuse!)
    (b/change book (cond-> {(at 0) {:v (if (= :uncertain kind) "Uncertain" "Result")} (at 1) {:v (label book id)}
                            (at 2) {:f (str "=" (b/quoted (:name (nth (:sheets book) (c/sheet id)))) "!" (b/a1 (c/row id) (c/col id))) :look look}}
                     (= :uncertain kind) (assoc (at 3) {:v (near -1) :look look} (at 5) {:v (near 1) :look look})))))

(defn bound "Enter the lowest or highest value of a line." [book row side text]
  (let [sheet (b/sheet-index book sheet-name) id (c/pack sheet row (case side :low 3 :high 5))]
    (b/change book {id (b/entered text (b/format-of book (get-in book [:cells id])))})))

(defn listed
  "The book with these cells listed: `uncertain` as {:sheet :cell :low :high},
   `results` as {:sheet :cell}. A cell already listed gets the new range."
  [book {:keys [uncertain results]}]
  (let [id-of (fn [{:keys [sheet cell]}]
                (let [i (b/sheet-index book sheet) [r k r1 k1] (b/area cell)]
                  (when-not i (b/refuse! (str "There is no sheet named " sheet)))
                  (when-not (= [r k] [r1 k1]) (b/refuse! (str "Name one cell, not " cell)))
                  (c/pack i r k)))
        line-of (fn [book id kind] (first (filter #(and (= id (:id %)) (= kind (:kind %))) (plan book))))
        with (fn [book id kind] (if (line-of book id kind) book (mark book id kind)))
        ranged (fn [book {:keys [low high] :as entry}]
                 (when-not (and (number? low) (number? high)) (b/refuse! (str "Give numbers as :low and :high of " (:cell entry))))
                 (let [id (id-of entry) book (with book id :uncertain) row (:row (line-of book id :uncertain)) at #(c/pack (b/sheet-index book sheet-name) row %)]
                   (b/change book {(at 3) {:v low} (at 5) {:v high}})))]
    (reduce #(with %1 (id-of %2) :result) (reduce ranged book uncertain) results)))

(defn unmark [book row] (b/perform book [{:sheet sheet-name :delete (b/span-text :row row row)}]))

;; ------------------------------------------------------------------ running

(defn- times32 [a b] #?(:clj (unchecked-int (unchecked-multiply (long a) (long b))) :cljs (js/Math.imul a b)))
(defn- mix "Mulberry32: a state as [the next state, a number from 0 to 1]." [state]
  (let [int32 #?(:clj #(unchecked-int (long %)) :cljs #(bit-or % 0)) >>>* #?(:clj (fn [x n] (unchecked-int (unsigned-bit-shift-right (bit-and (long x) 0xFFFFFFFF) n))) :cljs (fn [x n] (bit-or (unsigned-bit-shift-right x n) 0)))
        xor #(int32 (bit-xor (int32 %1) (int32 %2))) state (int32 (+ state 1831565813))
        t (times32 (xor state (>>>* state 15)) (int32 (bit-or state 1))) t (xor t (int32 (+ t (times32 (xor t (>>>* t 7)) (int32 (bit-or t 61)))))) t (xor t (>>>* t 14))]
    [state (/ #?(:clj (double (bit-and (long t) 0xFFFFFFFF)) :cljs (unsigned-bit-shift-right t 0)) 4294967296.0)]))

(defn- drawn "A value between low and high, most often near the plan. Whole numbers stay whole." [{:keys [low plan high]} u]
  (let [span (- high low) cut (/ (- plan low) span)
        x (if (< u cut) (+ low (Math/sqrt (* u span (- plan low)))) (- high (Math/sqrt (* (- 1 u) span (- high plan)))))]
    (if (every? #(== % (Math/round (double %))) [low plan high]) (double (Math/round (double x))) x)))

(defn runner
  "A function that does runs number `from` to `to`, each {:in [drawn values]
   :out [results]}. A result that is no number is nil."
  [book lines seed]
  (let [ins (filterv #(= :uncertain (:kind %)) lines) outs (mapv :id (filter #(= :result (:kind %)) lines)) calculate (e/trials (:wb book) (mapv :id ins) outs)]
    (fn [from to]
     (mapv (fn [n]
            (let [[state] (mix (+ (* 7919 seed) (* 104729 n)))
                  [state us] (reduce (fn [[state us] _] (let [[state u] (mix state)] [state (conj us u)])) [state []] ins)
                  in (mapv drawn ins us)]
              {:in in :out (mapv (fn [{:keys [t v]}] (when (= :num t) v)) (calculate in (inc (abs (long state)))))}))
          (range from to)))))
(defn runs [book lines seed from to] ((runner book lines seed) from to))

(defn- at-part [sorted part] (nth sorted (min (dec (count sorted)) (long (* part (count sorted))))))
(defn- together "How closely two lists of numbers move together, -1 to 1." [xs ys]
  (let [n (count xs) mean #(/ (reduce + %) n) mx (mean xs) my (mean ys) sum #(reduce + (map %1 xs ys)) sx (sum (fn [x _] (* (- x mx) (- x mx)))) sy (sum (fn [_ y] (* (- y my) (- y my))))]
    (if (or (zero? sx) (zero? sy)) 0 (/ (sum (fn [x y] (* (- x mx) (- y my)))) (Math/sqrt (* sx sy))))))

(defn report "What the runs say about each result: its spread, and which uncertain cells it depends on most." [lines runs]
  (let [ins (filterv #(= :uncertain (:kind %)) lines)]
    (vec (map-indexed
          (fn [i line]
            (let [good (filterv #(nth (:out %) i) runs) values (mapv #(nth (:out %) i) good) n (count values)]
              (if (zero? n) (assoc line :runs 0 :failed (count runs))
                  (let [sorted (vec (sort values)) low (first sorted) high (peek sorted) bins 24 size (/ (- high low) bins)]
                    (assoc line :runs n :failed (- (count runs) n) :from low :to high :tenth (at-part sorted 0.1) :middle (at-part sorted 0.5) :ninetieth (at-part sorted 0.9)
                           :below (/ (count (take-while neg? sorted)) n)
                           :bins (if (zero? size) [n] (let [found (frequencies (map #(min (dec bins) (long (/ (- % low) size))) values))] (mapv #(get found % 0) (range bins))))
                           :causes (->> ins (map-indexed (fn [j {:keys [row what]}] {:row row :what what :pull (together (mapv #(nth (:in %) j) good) values)})) (sort-by #(- (abs (:pull %)))) vec))))))
          (filter #(= :result (:kind %)) lines)))))

(defn keep-results "Write the spread into the sheet." [book results]
  (let [sheet (b/sheet-index book sheet-name)]
    (b/change book (into {} (mapcat (fn [{:keys [row id tenth middle ninetieth below runs]}]
                                      (when (pos? runs)
                                        (let [look {:format (b/format-of book (get-in book [:cells id]))} at #(c/pack sheet row %)]
                                          [[(at 3) {:v (b/rounded tenth) :look look}] [(at 4) {:v (b/rounded middle) :look look}] [(at 5) {:v (b/rounded ninetieth) :look look}] [(at 6) {:v (b/rounded below) :look {:format "0%"}}]]))))
                         results))))
