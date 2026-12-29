;; Trusted host events for human review or a single evaluated assignment.
;; The program cannot start an agent, write files or accept a proposal.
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

;; A measured result is separate from a reviewer's acknowledgement and verdict.
;; One approved assignment per workflow. The host can dispatch only after
;; committing the claim. The optional simulation uses the approved settings.
(sp/task
  (loop [cursor inbox state initial]
    (when-let [[event tail] (sp/await cursor)]
      (let [{:keys [id op basis]} event
            phase (:phase state)
            [next-state result]
            (cond
              (not (:evaluation state)) (decide state event)

              (and (= :ready phase) (= :claim op))
              [(assoc state :phase :claimed :command (str id) :basis basis) :claimed]

              (and (#{:claimed :running} phase) (= :advance op))
              (let [seen (room/perform :observe-run (select-keys state [:command :basis :run]))
                    next (if (and (:experiment state) (= :checking (:phase seen)))
                           :batch-ready (:phase seen))]
                [(assoc (merge state seen) :phase next) next])

              (and (#{:batch-ready :batch-busy :sampling :batch-stopped} phase) (= :advance op))
              (let [seen (room/perform :sample (select-keys state [:command :basis :run :output :job]))]
                [(merge state seen) (:phase seen)])

              (and (= :checking phase) (= :advance op))
              (let [score (room/perform :check-draft (select-keys state [:command :basis :run :output]))
                    verdict (or (:error score)
                                (if (= (:passed score) (:cases state)) :matched :mismatch))]
                [(assoc state :phase verdict :score score) verdict])

              :else [state :closed])]
        (room/commit id next-state result)
        (recur tail next-state)))))
