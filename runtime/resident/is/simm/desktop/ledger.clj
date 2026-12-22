(ns is.simm.desktop.ledger
  "A local synthetic intake profile. Only the host provisions and funds runs."
  (:require [clojure.java.io :as io]
            [datahike.api :as dh]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.agent.run :as run]
            [dvergr.chat.schema :as chat]
            [dvergr.search.secondary :as secondary]
            [dvergr.discourse :as d]
            [dvergr.resource :as r]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as ds]
            [dvergr.runtime.ctx :as ctx]
            [hasch.core :as hasch]
            [is.simm.intake.host :as host]
            [kontor.governance :as governance]))

(defn- provision! [conn profile room-id title scratch]
  (let [chat-id (hasch/uuid [::chat profile])]
    (chat/ensure-full-schema! conn)
    (when-not (dh/entity @conn [:db/ident secondary/message-fulltext-ident])
      (secondary/declare-index! conn secondary/message-fulltext-ident [:message/content]
                                (str (get-in @conn [:config :store :path]) "-ft")))
    (when-not (dh/entity @conn [:chat/id chat-id])
      (dh/transact conn [(assoc (chat/create-chat-entity {:id chat-id :title title})
                                :room/slug (store/room-id->slug room-id) :room/type :internal)]))
    (r/install-connection! conn room-id chat-id)
    (let [room-store (assoc (checkpoint/embedded-store (ds/make conn)) ::scratch scratch)]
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

(defn- with-store
  "The caller holds the profile lock. A stable mint receipt replaces a
   separate provisioning marker, including after an interrupted first boot."
  [path folder room-id title serve]
  (let [directory (.getCanonicalPath (io/file path folder))
        profile (hasch/uuid [::profile directory])
        config {:schema-flexibility :write :keep-history? true
                ;; The profile lease excludes other writers. Existing messages
                ;; need a local backfill journal when Scriptum is installed.
                :writer {:backend :self :writer-ownership :exclusive}
                :store {:backend :file :path directory :id profile}}]
    (when-not (dh/database-exists? config) (dh/create-database config))
    (let [conn (dh/connect config)
          scratch (delay
                    (let [cfg (assoc gs/repository-options :store
                                     {:backend :file :path (str directory "-scratch")
                                      :id (hasch/uuid [::scratch profile])})]
                      (when-not (dh/database-exists? cfg) (dh/create-database cfg))
                      (dh/connect cfg)))
          ledger (volatile! nil)]
      (try
        (let [room (provision! conn profile room-id title scratch)]
          (vreset! ledger (lifecycle/ledger-of room))
          (try
            (serve room profile)
            (finally
              (try (d/close-room! room)
                   (finally (when (realized? scratch) (dh/release @scratch)))))))
        (finally
          ;; Keep the store open if any of its writers still own work.
          (when-let [stuck (and @ledger (lifecycle/drain! #{@ledger} 30000))]
            (throw (ex-info "Intake ledger did not drain" {:ledgers stuck})))
          (governance/ungovern! conn)
          (dh/release conn))))))

(defn with-profile [path serve]
  (with-store path "intake" :desktop-intake "Synthetic intake"
    (fn [room profile]
      (r/install-unit! room {:symbol host/unit :precision 0})
      (r/mint! room {:id (hasch/uuid [::initial-grant profile]) :resources {host/unit 500M}})
      (with-grant room serve))))

(defn with-studio [path serve]
  ;; Separate conversation and database. No agent wallet or intake handler.
  (with-store path "studio" :desktop-studio "Research studio"
    (fn [room _] (serve room))))

(defn with-private [path id title serve]
  ;; Opaque, host-validated identifiers only. Never derive a path from a title.
  (let [uuid (parse-uuid id)]
    (when-not (and uuid (= id (str uuid))) (throw (ex-info "Invalid room" {})))
    (with-store path (str "private-" uuid) (keyword (str "private-" uuid)) title
      (fn [room _] (serve room)))))
