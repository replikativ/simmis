(ns is.simm.desktop.ledger
  "The Dvergr room behind each desktop room. Only the host provisions one."
  (:require [clojure.java.io :as io]
            [datahike.api :as dh]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.systems :as systems]
            [dvergr.chat.schema :as chat]
            [dvergr.search.secondary :as secondary]
            [dvergr.discourse :as d]
            [dvergr.resource :as r]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as ds]
            [dvergr.runtime.ctx :as ctx]
            [hasch.core :as hasch]
            [is.simm.desktop.memory-mount :as mount]
            [kontor.governance :as governance]))

(defn- provision! [w conn profile room-id title scratch directory incarnation host]
  (let [chat-id (hasch/uuid [::chat profile])]
    (chat/ensure-full-schema! conn)
    (when-not (dh/entity @conn [:db/ident secondary/message-fulltext-ident])
      (secondary/declare-index! conn secondary/message-fulltext-ident [:message/content]
                                (str (get-in @conn [:config :store :path]) "-ft")))
    (when-not (dh/entity @conn [:chat/id chat-id])
      (dh/transact conn [(assoc (chat/create-chat-entity {:id chat-id :title title})
                                :room/slug (store/room-id->slug room-id) :room/type :internal)]))
    (r/install-connection! conn room-id chat-id)
    (let [room-store (checkpoint/embedded-store (ds/make conn))
          spec (mount/world-spec! w incarnation room-id (str directory "-world") @scratch conn host)]
      (d/make-room {:id room-id :ctx w :store room-store :world-spec spec}))))

(defn- finish-room! [room-id room w conn scratch]
  ;; The registry joins this owner before files/with-stores can release a
  ;; borrowed Memory. Close, drain and unload each resume their own shutdown
  ;; state. Never repeat the body, a completed stage, or a native release.
  (let [interrupted (volatile! (Thread/interrupted))
        join! (fn [stage f]
                (loop [pause 100]
                  (when-let [pending (try (f)
                                          (catch InterruptedException _
                                            (vreset! interrupted true)
                                            :interrupted)
                                          (catch Exception e
                                            (or (:type (ex-data e)) (.getSimpleName (class e)))))]
                    (binding [*out* *err*]
                      (println "Waiting for room shutdown" room-id stage pending))
                    (try (Thread/sleep pause)
                         (catch InterruptedException _ (vreset! interrupted true)))
                    (recur (min (* 2 pause) 5000)))))]
    (try
      (when room
        (let [ledger (lifecycle/ledger-of room)]
          (join! :close #(some-> (d/close-room! room) :status))
          (when ledger
            (join! :drain #(when (lifecycle/drain! #{ledger} 30000) :writers)))))
      (join! :unload #(do (systems/unload! w) nil))
      (when (realized? scratch) (dh/release @scratch))
      (governance/ungovern! conn)
      (dh/release conn)
      (finally (when @interrupted (.interrupt (Thread/currentThread)))))))

(defn- with-store
  "The caller holds the profile lock. A stable mint receipt replaces a
   separate provisioning marker, including after an interrupted first boot."
  [path folder room-id title incarnation host serve]
  (let [directory (.getCanonicalPath (io/file path folder))
        ;; From the room, not its place on disk, so an instance can be moved.
        profile (hasch/uuid [::profile (name room-id)])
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
          w (ctx/world (cond-> {:slice-ms 5}
                         (:room-executor! host) (assoc :executor ((:room-executor! host)))))
          room (volatile! nil)]
      (try
        (vreset! room (provision! w conn profile room-id title scratch directory incarnation host))
        (serve @room profile)
        (finally (finish-room! room-id @room w conn scratch))))))

(defn with-room
  "Each room has its own database and wallet. The path comes only from the id
   the organization assigned, never from a title."
  ([path id title serve] (with-room path id title nil serve))
  ([path id title host serve]
   (let [uuid (parse-uuid id)]
     (when-not (and uuid (= id (str uuid))) (throw (ex-info "Invalid room" {})))
     (with-store path (str "private-" uuid) (keyword (str "private-" uuid)) title uuid host
       (fn [room _] (serve room))))))
