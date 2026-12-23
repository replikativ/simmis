;; Demand is a noisy recent level plus a sampled, decaying trend; negative forecasts are floored at zero.
;; Shifts minimize the expected backlog above target, subject to the two-shift limit.
(defn forecast [orders]
  (task
    (let [n (count orders)
          recent (vec (take-last (min 4 n) orders))
          level (/ (reduce + recent) (double (count recent)))
          diffs (map - (rest recent) recent)
          trend (if (seq diffs)
                  (/ (reduce + diffs) (double (count diffs)))
                  0.0)
          variability (if (> n 1)
                        (/ (reduce + (map #(Math/abs (double %))
                                          (map - (rest orders) (butlast orders))))
                           (double (dec n)))
                        0.0)
          sd (max 20.0 (* 0.7 variability))
          latent-trend (sample (dist/normal trend (max 8.0 (* 0.5 sd)))
                               :id [:site :trend])]
      (loop [i 0, level level, drift latent-trend, result []]
        (if (= i 4)
          result
          (let [demand (sample (dist/normal (+ level drift) sd)
                               :id [:site i])
                count (max 0 (int (+ demand 0.5)))]
            (recur (inc i)
                   (+ level drift)
                   (* 0.65 drift)
                   (conj result count))))))))

(defn decide [planning past waiting]
  (let [recent (take-last (min 3 (count past)) past)
        expected (if (seq recent)
                   (/ (reduce + recent) (double (count recent)))
                   0.0)
        slots (:slots planning)
        per-shift (:per-shift planning)
        target (:target planning)
        required (max 0.0 (- (+ waiting expected) slots target))
        shifts (if (pos? per-shift)
                 (int (Math/ceil (/ required per-shift)))
                 0)]
    (min 2 shifts)))

(defn dispatch [planning waiting arrivals shifts]
  (let [available (+ (:slots planning)
                     (* (max 0 shifts) (:per-shift planning)))
        work (max 0 (+ waiting arrivals))
        shipped (min work (max 0 available))]
    [shipped
     (- work shipped)
     (* (max 0 shifts) (:shift-cost planning))]))

(defn checks []
  (let [p {:slots 525 :per-shift 105 :shift-cost 210 :target 1000}]
    {:no-extra-shift (zero? (decide p [500 500 500] 0))
     :one-shift (=
                 1
                 (decide p [700 700 700] 900))
     :two-shift-cap (=
                     2
                     (decide p [900 900 900] 1200))
     :idle-when-empty (= [0 0 210] (dispatch p 0 0 1))
     :ship-up-to-capacity (= [630 0 210] (dispatch p 600 30 1))
     :retain-backlog (= [525 75 0] (dispatch p 500 100 0))}))