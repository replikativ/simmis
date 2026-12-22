(ns is.simm.examples.team-host
  "Capability bindings for one basin campaign. The lead chooses actions.
   Only the host resolves evidence, posts charges and approves code."
  (:require [dvergr.participant :as p]
            [hasch.core :as hasch]
            [is.simm.examples.funding :as funding]
            [is.simm.rooms.evolution-host :as evolution]
            [is.simm.examples.review-host :as review]
            [is.simm.simulation.history :as history]))

(def initial {:lead :coordinator :evaluator :reviewer :water :water :sources :sources})
(def upgrades {:lead :consensus :sources :auditor})

(defn- evidence [role body]
  (when-not (seq (:outcomes body)) (throw (ex-info "Missing review evidence" {})))
  (let [violations (mapcat :violations (:outcomes body))]
    (case role
      :water {:violations (filterv #(#{:depleted :unbalanced} (:reason %)) violations)}
      :sources (assoc (select-keys body [:expected :reports])
                      :misreports (filterv #(= :false-report (:reason %)) violations)))))

(defn with-workload!
  "Run search and the lead's independent review on a single delegated grant.
   A restarted demonstration can only recover retained, paid batches."
  [{:keys [control base] :as context} candidates grant body]
  (let [campaign {:id base :candidates candidates}
        execute (fn [payer]
                  (evolution/with-campaign! context campaign :review payer
                    (fn [managed [population]] (body managed population))))]
    (if (= :replay grant)
      (execute :replay)
      (funding/with-run! control nil grant
        (fn [parent] (funding/with-run! control parent grant execute))))))

(defn bind-team
  [{:keys [controller address tickets snapshot refs]}
   {:keys [population context panel program]}]
  (when-not (and (:execution context) (:ticket context) (:grant context) (fn? (:batch! context)))
    (throw (ex-info "Managed campaign required" {})))
  (let [selected (vec (distinct (:parents population)))
        ask (fn [role q] (p/ask! controller (address role) q))
        notify (fn [slot role data]
                 (p/tell! controller (address :lead) slot
                          {:slot slot :data data :role role
                           :program (:program (@tickets role))}))
        observed (fn [slot] (some #(when (= slot (:id %)) (get-in % [:value :data]))
                                  (:events (snapshot :lead))))
        evaluate (fn [ids]
                   (when-not (= selected ids) (throw (ex-info "Unknown assignment" {})))
                   (doseq [id ids]
                     (p/tell! controller (address :evaluator) id {:id id :kind :trial}))
                   (let [requested (ask :evaluator :evaluate)]
                     (when-not (= ids requested) (throw (ex-info "Changed assignment" {})))
                     (review/review! context population panel program requested)))
        consult (fn [role]
                  (let [reports (observed :reports)]
                    (when-not (and (#{:water :sources} role) (seq reports))
                      (throw (ex-info "Invalid consultation" {})))
                    (let [vote (fn [id]
                                 (p/tell! controller (address role) id
                                          (evidence role (history/read-cut (:archive context) id)))
                                 [id (ask role id)])
                          slot (if (= (:auditor refs) (:program (@tickets role))) :audit role)]
                      (notify slot role (into {} (map vote reports))))))
        upgrade (fn [role target]
                  (when-not (and (contains? upgrades role) (= target (upgrades role)))
                    (throw (ex-info "Unapproved transition" {})))
                  (let [old (@tickets role) ref (refs target)]
                    (if (= ref (:program old))
                      :current
                      (let [ticket (p/replace! controller old {:program ref})]
                        (swap! tickets assoc role ticket)
                        :installed))))]
    {:assignment (fn []
                   (let [request (ask :lead :next)]
                     [(hasch/uuid [(get-in context [:grant :scope]) (:position (snapshot :lead)) request])
                      request]))
     :grant (:grant context)
     :start! #(notify :selected :host selected)
     :observed observed
     :ask ask
     :step! (fn [[op role arg]]
              (case op
                :delegate (do
                            (when-not (= :evaluator role) (throw (ex-info "Unknown delegate" {})))
                            (let [result (evaluate arg)]
                              (notify :reports role (mapv :id (:reviews result)))
                              (get-in result [:receipt :status])))
                :consult (consult role)
                :replace (upgrade role arg)))
     :ack! (fn [[op role target]]
             (when (= [:replace :sources :auditor] [op role target])
               (when-not (= (:auditor refs) (:program (@tickets role)))
                 (throw (ex-info "Missing installation" {})))
               (notify :auditor-installed role true)))}))
