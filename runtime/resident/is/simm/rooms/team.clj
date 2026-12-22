;; Each inbox event is a fresh assignment from the current lead. Keep the
;; trace across assignments, including changes to who coordinates the team.
(require '[org.replikativ.spindel.core :as sp] '[room :as room])

(sp/task
  (loop [cursor inbox actions initial]
    (when-let [[event tail] (sp/await cursor)]
      (let [id (:id event)
            request (room/checkpoint :team/assignment id (:request event))
            trace (conj actions (vec (take 2 request)))
            status (case (first request)
                     :done :done
                     :wait :wait
                     (let [result (room/perform :execute request)]
                       (when (= :completed result)
                         (room/perform :ack request))
                       result))]
        (room/commit id trace status)
        (recur tail trace)))))
