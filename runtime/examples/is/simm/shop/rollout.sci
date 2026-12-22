(ns shop.rollout)
(defn main [{:keys [plans weeks initial]}]
  (mapv (fn [{:keys [arrivals capacity]}]
          (loop [waiting initial remaining weeks result []]
            (if (zero? remaining)
              result
              (let [sent (first (shop.model/main [[waiting arrivals capacity]]))
                    left (- (+ waiting arrivals) sent)]
                (recur left (dec remaining) (conj result [sent left]))))))
        plans))
