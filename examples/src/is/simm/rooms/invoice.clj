;; A proposal is evidence for a reviewer. The room has no adoption operation.
(require '[org.replikativ.spindel.core :as sp] '[room :as room])

(sp/task
  (loop [cursor inbox n 0]
    (if-let [[request tail] (sp/await cursor)]
      (let [change (room/checkpoint :invoice/change (:id request) request)
            evidence (room/perform :evaluate change)
            route (if (and (:passed? evidence) (every? true? (vals (:checks evidence))))
                    :review :failed)]
        (room/perform :publish [(:id request) route (:id evidence)])
        (recur tail (inc n)))
      n)))
