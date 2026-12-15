(ns is.simm.desktop.ledger
  "A local synthetic intake profile. Only the host provisions and funds runs."
  (:require [clojure.java.io :as io]
            [datahike.api :as dh]
            [dvergr.agent.run :as run]
            [dvergr.chat.schema :as chat]
            [dvergr.discourse :as d]
            [dvergr.resource :as r]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as ds]
            [dvergr.runtime.ctx :as ctx]
            [hasch.core :as hasch]
            [is.simm.intake.host :as host]
            [kontor.governance :as governance]))

(defn- provision! [conn profile]
  (let [room-id :desktop-intake
        chat-id (hasch/uuid [::chat profile])]
    (chat/ensure-full-schema! conn)
    (when-not (dh/entity @conn [:chat/id chat-id])
      (dh/transact conn [(assoc (chat/create-chat-entity {:id chat-id :title "Synthetic intake"})
                                :room/slug (store/room-id->slug room-id) :room/type :internal)]))
    (r/install-connection! conn room-id chat-id)
    (let [room-store (ds/make conn)]
      (run/reconcile-orphaned-runs! {:id room-id :store room-store})
      (d/make-room {:id room-id :ctx (ctx/world) :store room-store}))))

(defn- with-grant [room serve]
  (let [id (random-uuid)
        msg (d/message :manager :_runs "Synthetic desktop intake" nil {:role :user})]
    (d/post! room msg)
    (run/start! room :manager msg nil {:id id})
    (try
      (when-let [units (get (r/balance room) host/unit)]
        (r/allocate-run! room id nil {host/unit units}))
      (serve room id)
      (finally
        (try (run/finish! id :completed)
             (finally (lifecycle/close-wallet! room (r/run-wallet-id id))))))))

(defn with-profile
  "The caller holds the profile lock. A stable mint receipt replaces a
   separate provisioning marker, including after an interrupted first boot."
  [path serve]
  (let [directory (.getCanonicalPath (io/file path "intake"))
        profile (hasch/uuid [::profile directory])
        config {:schema-flexibility :write :keep-history? true
                :store {:backend :file :path directory :id profile}}]
    (when-not (dh/database-exists? config) (dh/create-database config))
    (let [conn (dh/connect config)
          ledger (volatile! nil)]
      (try
        (let [room (provision! conn profile)]
          (vreset! ledger (lifecycle/ledger-of room))
          (try
            (r/install-unit! room {:symbol host/unit :precision 0})
            (r/mint! room {:id (hasch/uuid [::initial-grant profile]) :resources {host/unit 500M}})
            (with-grant room serve)
            (finally (d/close-room! room))))
        (finally
          ;; Keep the store open if any of its writers still own work.
          (when-let [stuck (and @ledger (lifecycle/drain! #{@ledger} 30000))]
            (throw (ex-info "Intake ledger did not drain" {:ledgers stuck})))
          (governance/ungovern! conn)
          (dh/release conn))))))
