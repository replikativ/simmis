(ns is.simm.examples.team-walkthrough
  "One uninterrupted run. Start at run-team! and follow the printed requests.
   The surrounding setup uses the same disposable stores as the restart tests."
  (:require [dvergr.participant :as p]
            [dvergr.participant.datahike :as pd]
            [dvergr.participant.journal :as journal]
            [dvergr.resource :as resource]
            [is.simm.examples.team-host :as team]
            [is.simm.rooms.team-host :as program]
            [is.simm.simulation.history :as history]
            [is.simm.simulation.resident-test :as resident]
            [is.simm.simulation.search :as search]
            [is.simm.simulation.search-test :as basin]))

(defn run-team! [{:keys [start! ask observed] :as bindings}]
  (start!)
  (let [actions (program/campaign! bindings (constantly false))]
    (prn :actions actions)
    (when-not (= [:done] (peek actions)) (throw (ex-info "Missing observation" {})))
    (mapv (fn [id] {:report id :water (get (observed :water) id)
                    :sources (get (observed :sources) id)
                    :audit (get (observed :audit) id)
                    :refer (ask :lead id)})
          (observed :reports))))

;; A role names an address. A program is committed code that can occupy it.
;; These are the files to read or edit when changing the team's behavior.
(def programs {:coordinator "team/coordinator" :consensus "team/consensus"
               :reviewer "reviewer" :water "team/water"
               :sources "team/sources" :auditor "team/auditor"})

(defn- example! [_root _phase repository archive room room-id]
  ;; Set up the basin and ten evaluation units. The wet-weather search spends
  ;; five. The lead can request the dry review, which spends the other five.
  (let [base (resident/seed! archive room)
        {:keys [context candidates] :as input} (basin/review-input archive room base)
        address (fn [role] [(:id room) role])
        refs (update-vals programs #(resident/commit! room repository %))
        grants (into {} (for [[role program] team/initial]
                          [(address role) (set (keep refs [program (team/upgrades role)]))]))
        store (pd/journal room room-id #(contains? (grants %1) %2))
        controller (p/controller {:rooms {(:id room) room} :speaker :host
                                  :addresses (set (keys grants))
                                  :journals (zipmap (keys grants) (repeat store))})]
    (try
      (let [tickets (into {} (for [[role program] team/initial]
                               [role (p/install! controller (address role)
                                                 {:program (refs program)})]))
            host {:controller controller :address address :tickets (atom tickets)
                  :snapshot #(journal/snapshot store room (address %)) :refs refs}]
        (prn :roles team/initial :approved-upgrades team/upgrades)
        (team/with-workload! context candidates {search/unit 10M}
          (fn [managed population]
            (let [workload (assoc input :context managed :population population)
                  balance #(get (resource/run-balance room (:payer managed)) search/unit 0M)]
              (prn :after-search (balance))
              (doseq [{:keys [report] :as vote} (run-team! (team/bind-team host workload))]
                (let [trial (:evaluates (history/read-cut archive report))
                      actor (get-in (history/read-cut archive trial) [:proposal :actor])]
                  (prn :proposal actor (dissoc vote :report))))
              (prn :after-review (balance))))))
      (finally (p/close! controller)))))

(defn -main [fresh-directory]
  (resident/run-phase! "seed" fresh-directory example!))
