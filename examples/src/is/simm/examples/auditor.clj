;; Reinterpret the same evidence, surfacing failed reports for investigation.
{:revision :auditor/v1
 :initial {:evaluate [] :refer [] :investigate []}
 :observe (fn [state event]
            (let [v (:value event)]
              (if (= :trial (:kind v))
                (update state :evaluate conj (:id v))
                (if (= :report (:kind v))
                  (if (= true (:passed? v))
                    (update state :refer conj (:evaluates v))
                    (update state :investigate conj (:id v)))
                  state))))
 :answer (fn [state question] (get state question))}
