;; The host delivers selected trials and independent reports by stable ID.
{:revision :reviewer/v1
 :initial {:evaluate [] :refer []}
 :observe (fn [state event]
            (let [v (:value event)]
              (if (= :trial (:kind v))
                (update state :evaluate conj (:id v))
                (if (and (= :report (:kind v)) (= true (:passed? v)))
                  (update state :refer conj (:evaluates v))
                  state))))
 :answer (fn [state question] (get state question))}
