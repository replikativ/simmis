;; One generation per admission. Only the selected parents retained by
;; the resident can supply children for the next generation.
(require '[org.replikativ.spindel.core :as sp] '[room :as room])

(def strategy (sp/spin (latest (sp/track preference))))

(defn offspring [campaign parents]
  (let [board (:board campaign)
        revision (-> (:policy campaign)
                     (assoc-in [:dynamics :schedules 0 :every] 2)
                     (update :speakers conj {:address :auditor :reads [:quota]
                                             :subscriptions [:agent/reply] :rule :read/v1}))]
    (mapv (fn [parent actor]
            {:parent parent :actor actor :changes {board revision}})
          parents [:editor :reviewer])))

(sp/task
  (loop [cursor inbox state initial]
    (when-let [[event tail] (sp/await cursor)]
      (let [campaign (:campaign event)
            generation (:generation state)
            proposals (case generation
                        0 (:candidates campaign)
                        1 (offspring campaign (:parents state)))
            approved (room/checkpoint :evolution/proposals [(:id campaign) generation] proposals)
            parents (room/perform :generation [generation approved])
            next-state {:generation (inc generation) :parents parents}
            status (if (and (zero? generation) (= :add-auditor (sp/await strategy)))
                     :advance :done)]
        (room/commit (:id event) next-state status)
        (recur tail next-state)))))
