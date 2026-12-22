;; Assumes a linear weekly trend with independent normal noise; five observations cannot identify seasonality or campaign effects, and forecasts may understate structural change.
(defn forecast [orders]
  (task
    (let [n (count orders)
          level (sample (dist/normal (double (first orders)) 60.0) :id :level)
          slope (sample (dist/normal 20.0 25.0) :id :slope)]
      (loop [i 0]
        (if (< i n)
          (do
            (observe (dist/normal (+ level (* slope i)) 25.0)
                     (double (nth orders i))
                     :id [:obs i])
            (recur (inc i)))
          (loop [h 1
                 result []]
            (if (> h 4)
              result
              (let [draw (sample (dist/normal (+ level (* slope (+ n h -1))) 25.0)
                                 :id [:future h])
                    count (max 0 (long (Math/round draw)))]
                (recur (inc h) (conj result count))))))))))
