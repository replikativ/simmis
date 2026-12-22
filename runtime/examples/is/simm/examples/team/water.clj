{:revision :water/v1
 :initial {}
 :observe (fn [s event]
            (let [v (:value event)]
              (assoc s (:id event) (and (vector? (:violations v)) (empty? (:violations v))))))
 :answer (fn [s report] (get s report))}
