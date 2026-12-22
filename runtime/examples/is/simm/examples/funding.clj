(ns is.simm.examples.funding
  "Trusted fixture supervisor. Every grant comes from an existing balance."
  (:require [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.resource :as r]
            [dvergr.resource.lifecycle :as lifecycle]))

(defn seed!
  "Provision a fresh simulation ledger. Keep synthetic units separate from money."
  [room units microdollars]
  (r/mint! room {:id (random-uuid) :resources units})
  (r/pay-in! room {:id (random-uuid) :who "Simmis fixture supervisor"
                   :why "Synthetic simulation budget" :microdollars microdollars}))

(defn with-run! [room parent grant body]
  (let [id (random-uuid)
        wallet (r/run-wallet-id id)
        msg (d/message :manager :_runs "Room program" nil {:role :user})
        allocated? (volatile! false)
        failure (volatile! nil)]
    (d/post! room msg)
    (run/start! room :manager msg nil {:id id :parent parent})
    (try
      (r/allocate-run! room id parent grant)
      (vreset! allocated? true)
      (body id)
      (catch Throwable e
        (vreset! failure e)
        (throw e))
      (finally
        (let [status (cond (run/cancel-requested? id) :cancelled @failure :failed :else :completed)]
          (try
            (try
              (lifecycle/close-wallet! room wallet)
              (let [{:keys [state]} (lifecycle/await-closed! room wallet 10000)]
                (when-not (or (= :sealed state) (and (not @allocated?) (= :absent state)))
                  (throw (ex-info "Unsettled grant" {:wallet wallet :state state}))))
              (finally (run/finish! id status)))
            (catch Throwable cleanup
              (if-let [original @failure]
                (.addSuppressed ^Throwable original cleanup)
                (throw cleanup)))))))))
