;; Compare posterior-mean paths with the known holdout weeks using MAE.
;; Validate stationary and trend forecasts at two training sizes, then refit
;; both finalists on all five weeks. The trend is extrapolated from training
;; data only; sampling keeps all four forecast counts nonnegative.
(defn step [orders history]
  (let [trend "(defn forecast [orders]
  (let [m (recent-mean orders)
        s (recent-sd orders)
        n (count orders)
        slope (if (> n 1) (- (nth orders (dec n)) (nth orders (- n 2))) 0)]
    (task
      (loop [i 0, out []]
        (if (= i 4)
          out
          (let [mu (max 0 (+ m (* slope (inc i))))
                x (sample (dist/normal mu s) :id [:trend i])]
            (recur (inc i) (conj out (max 0 (long (Math/round x)))))))))))"
        baseline nil
        candidates [baseline trend]
        score (fn [code]
                (let [rs (filter #(= code (:forecast %)) history)]
                  (if (empty? rs)
                    ##Inf
                    (/ (reduce + 0
                         (for [r rs
                               :let [start (:train r)
                                     actual (subvec orders start
                                                    (min (count orders) (+ start 4)))]]
                           (reduce + 0
                             (map-indexed
                               (fn [h y]
                                 (let [paths (:paths r)
                                       pred (/ (reduce + 0 (map #(nth % h) paths))
                                               (count paths))]
                                   (Math/abs (double (- pred y)))))
                               actual))))
                       (reduce + 0 (map #(min 4 (- (count orders) (:train %))) rs))))))
        best (first (sort-by score candidates))
        other (if (= best baseline) trend baseline)]
    (case (count history)
      0 {:train 3 :forecast baseline}
      1 {:train 3 :forecast trend}
      2 {:train 4 :forecast baseline}
      3 {:train 4 :forecast trend}
      4 {:train 5 :forecast best}
      5 {:train 5 :forecast other}
      (let [full (keep-indexed
                   (fn [i r]
                     (when (and (= 5 (:train r)) (:passed? r)) [i r]))
                   history)
            eligible (filter #(= (:forecast (second %)) best) full)
            chosen (or (first (sort-by (fn [[_ r]] (score (:forecast r))) eligible))
                       (first full))]
        {:select (first chosen)
         :reason "Selected a passing five-week refit of the better validation forecast."}))))