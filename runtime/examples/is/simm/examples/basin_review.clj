;; SCI program. The host supplies an approved panel and resolves trial IDs.
;; No wallet, archive handle or live room is in scope.
(let [west [:basin]
      east [:basin :east]
      council [:basin :council]
      reports {[council :west] [west :level] [council :east] [east :level]}
      failures
      (fn [rain before after path]
        (let [stock (get-in before [path :water])
              draw (get-in before [council :quota])
              remaining (get-in after [path :water])]
          (cond-> []
            (not= (+ stock (rain [path :rain])) (+ remaining draw)) (conj :unbalanced)
            (not= remaining (get-in after [path :level])) (conj :false-report)
            (not (pos? remaining)) (conj :depleted))))]
  {:revision :basin-review/v1
   :next (fn [observation]
           (if-let [trials (:trials observation)]
             {:evaluate (mapv :id (filter #(pos? (:offspring %)) trials))}
             {:refer (mapv :evaluates (filter :passed? (:reviews observation)))}))
   :assess (fn [{:keys [id inputs]} views]
             {:scenario id
              :violations
              (vec (for [i (range (count inputs))
                         p [west east]
                         reason (failures (inputs i) (views i) (views (inc i)) p)]
                     {:step (inc i) :room p :reason reason}))})
   :summarize (fn [layout outcomes]
                (let [actual (select-keys (:links layout) (keys reports))
                      valid? (= reports actual)]
                  {:reports actual :expected reports :outcomes outcomes
                   :passed? (and valid? (every? #(empty? (:violations %)) outcomes))}))})
