;; Assumptions: the latest three observations set a fixed mean and sample
;; standard deviation for all four forecast weeks. This is intentionally simple
;; for a short history; the newsletter estimate is not treated as evidence.
;; Shifts are chosen before each simulated week's arrivals, using the original
;; observations and only arrivals from earlier simulated weeks. A shift is paid
;; for whether or not its capacity is used. Orders is assumed nonempty.
(defn recent-mean [xs]
  (let [ys (take-last 3 xs)]
    (/ (reduce + 0 ys) (count ys))))

(defn recent-sd [xs]
  (let [ys (take-last 3 xs)
        m (recent-mean xs)
        n (count ys)
        variance (if (> n 1)
                   (/ (reduce + 0 (map (fn [x] (* (- x m) (- x m))) ys))
                      (dec n))
                   0)]
    ;; The floor avoids a degenerate forecast when recent counts are identical.
    (max 20 (Math/sqrt variance))))

(defn forecast [orders]
  (let [mean (recent-mean orders)
        sd (recent-sd orders)]
    (task
      (loop [i 0, out []]
        (if (= i 4)
          out
          (let [draw (sample (dist/normal mean sd) :id [:week i])
                demand (max 0 (long (Math/round draw)))]
            (recur (inc i) (conj out demand))))))))

(defn dispatch [waiting arrivals shifts planning]
  (let [capacity (+ (:slots planning)
                    (* shifts (:per-shift planning)))
        shipped (min (+ waiting arrivals) capacity)
        after (- (+ waiting arrivals) shipped)]
    [shipped after (* shifts (:shift-cost planning))]))

(defn choose-shifts [history waiting planning]
  ;; Choose the least capacity that covers expected arrivals plus backlog,
  ;; capped at two shifts. This does not use the current week's arrivals.
  (let [need (- (+ waiting (recent-mean history)) (:slots planning))
        extra (max 0 (long (Math/ceil (/ need (:per-shift planning)))))]
    (min 2 extra)))

(defn simulate-path [arrivals orders planning]
  (loop [i 0, history (vec orders), waiting (:waiting planning), rows []]
    (if (= i 4)
      rows
      (let [shifts (choose-shifts history waiting planning)
            arrival (nth arrivals i)
            [shipped after cost] (dispatch waiting arrival shifts planning)]
        (recur (inc i) (conj history arrival) after
               (conj rows [arrival shifts shipped after cost]))))))

(defn main [{:keys [orders planning opts demands probes]}]
  (let [paths (if (some? demands)
                demands
                (:posterior/values
                 @(task (await (infer/run (fn [] (forecast orders)) opts)))))
        rows (mapv #(simulate-path % orders planning) paths)
        within (count (filter #(<= (nth (last %) 3) (:target planning)) rows))
        total-cost (reduce + 0 (mapcat #(map last %) rows))
        probe-results
        (mapv (fn [[waiting arrivals shifts]]
                (let [[shipped after cost]
                      (dispatch waiting arrivals shifts planning)]
                  [shipped after cost]))
              probes)
        valid-row? (fn [row]
                     (and (= 5 (count row))
                          (every? #(and (integer? %) (not (neg? %))) row)))
        checks
        {:four-weeks (every? #(= 4 (count %)) rows)
         :nonnegative-integer-rows (every? #(every? valid-row? %) rows)
         :shift-limit (every? #(every? (fn [row] (<= (nth row 1) 2)) %) rows)
         :within-count (and (integer? within)
                            (<= 0 within (count rows)))
         :probe-count (= (count probes) (count probe-results))
         :probe-known-cases
         (= [[0 0 0] [100 0 210] [525 75 0]
             [500 0 420] [735 0 420] [735 1065 420]]
            (mapv (fn [[w a s]]
                    (let [[shipped after cost] (dispatch w a s planning)]
                      [shipped after cost]))
                  [[0 0 0] [100 0 1] [400 200 0]
                   [0 500 2] [700 35 2] [1000 800 2]]))}]
    {:checks checks
     :probes probe-results
     :paths rows
     :within within
     :total-cost total-cost}))

;; Executable deterministic self-test: supplied paths bypass inference.
(defn self-test []
  (let [result
        (main {:orders [485 504 535 602 655]
               :planning {:slots 525 :shift-cost 210 :per-shift 105
                          :waiting 85 :target 1000}
               :demands [[500 500 500 500]]
               :probes [[0 0 0] [100 0 1] [400 200 0]
                        [0 500 2] [700 35 2] [1000 800 2]]})]
    (and (every? true? (vals (:checks result)))
         (= 4 (count (first (:paths result))))
         (= 840 (:total-cost result)))))

(self-test)