{:revision :sources/v1
 :initial {}
 :observe (fn [s event]
            (let [v (:value event)]
              (assoc s (:id event) (and (some? (:expected v)) (= (:expected v) (:reports v))))))
 :answer (fn [s report] (get s report))}
