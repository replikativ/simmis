;; One review across many bounded Runs. The trusted host supplies events
;; from authorized assignments and Run records. This program has no effects
;; beyond committing the current decision. An answer cannot publish a file.
(require '[org.replikativ.spindel.core :as sp] '[room :as room])

(defn decide [state {:keys [id op basis run request verdict]}]
  (cond
    (= :cancel op) [{:phase :cancelled} :cancelled]
    (= :cancelled (:phase state)) [state :closed]

    ;; The request ID names an exact revision, even if the same reviewer
    ;; receives a correction before finishing. Supersession is conditional.
    (= :assign op)
    (if (and (uuid? id) (uuid? run) (some? basis) (= request (:request state)))
      [{:phase :assigned :request id :run run :basis basis} :assigned]
      [state :stale])

    (or (nil? request) (not= request (:request state)) (not= run (:run state))
        (not= basis (:basis state)))
    [state :stale]

    (and (= :ack op) (= :assigned (:phase state)))
    [(assoc state :phase :acknowledged) :acknowledged]

    (and (= :verdict op) (= :acknowledged (:phase state)) (#{:pass :revise} verdict))
    [(assoc state :phase verdict) verdict]

    :else [state :out-of-order]))

(sp/task
  (loop [cursor inbox state initial]
    (when-let [[event tail] (sp/await cursor)]
      (let [[next-state result] (decide state event)]
        (room/commit (:id event) next-state result)
        (recur tail next-state)))))
