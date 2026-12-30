(ns is.simm.simulation.world-fixture
  "Private simulation control plane. A reopened run gets a fresh authority
   over the same two application stores, independent of the history archive."
  (:require [datahike.api :as dh]
            [dvergr.chat.schema :as chat]
            [dvergr.discourse :as d]
            [dvergr.resource :as budget]
            [dvergr.room.store.datahike :as control]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [hasch.core :as hasch]
            [kontor.governance :as governance]
            [yggdrasil.adapters.datahike :as dy])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- with-control [config id git kb f]
  (let [dir (.toFile (Files/createTempDirectory "simulation-" (make-array FileAttribute 0)))
        w (ctx/world)
        incarnation (random-uuid)
        chat-id (hasch/uuid [::chat id])
        ledger (dh/connect config)
        mount (fn [conn] {:system-id (get-in @conn [:config :store :id]) :owned? false :release! (fn [_])})
        inventory (cond-> {"code" (mount git)} kb (assoc "facts" (mount kb)))
        spec {:registry ledger :incarnation incarnation :directory dir
              :registrations inventory
              :with-fence! (fn [run] (locking ledger (run)))
              :quiescent? (constantly false)
              :authorize (fn [_ room sid system _]
                           (when (and (= incarnation (:incarnation room))
                                      (= system (get-in inventory [sid :system-id])))
                             {:revision incarnation}))}]
    (try
      (chat/ensure-full-schema! ledger)
      (when-not (dh/entity @ledger [:chat/id chat-id])
        (dh/transact ledger [(assoc (chat/create-chat-entity {:id chat-id :title "Simulation"})
                                    :room/slug (name id) :room/type :internal)]))
      (budget/install-connection! ledger id chat-id)
      (gs/register! w "code" git)
      (gs/select-workspace! w "code")
      (when kb (systems/register! w (dy/create kb {:system-name "facts"}) :kb {:id "facts"}))
      (let [room (d/make-room {:id id :ctx w :store (control/make ledger) :world-spec spec})]
        (try (f room) (finally (d/close-room! room))))
      (finally
        (systems/unload! w)
        (governance/ungovern! ledger)
        (dh/release ledger)
        (run! #(.delete %) (reverse (file-seq dir)))))))

(defn- with-ledger [config f]
  (if config
    (f config)
    (let [cfg {:schema-flexibility :write :store {:backend :memory :id (random-uuid)}}]
      (dh/create-database cfg)
      (try (f cfg) (finally (dh/delete-database cfg))))))

(defn with-root [git kb f]
  (with-ledger nil #(with-control % (keyword (str "simulation-" (random-uuid))) git kb f)))

(defn with-experiment
  "Keep the evidence store across attempts. Every experiment gets its own
   admitted scratch repository. The caller can inspect cleanup before close."
  [config id f]
  (let [cfg (assoc gs/repository-options :store {:backend :memory :id (random-uuid)})]
    (dh/create-database cfg)
    (let [repo (dh/connect cfg)]
      (try
        (repo/init! repo {:name "Experiment scratch"})
        (repo/commit-files! repo {"README" (.getBytes "Experiment scratch" "UTF-8")}
                            {:message "Initialize experiment workspace"})
        (with-ledger config #(with-control % id repo nil (fn [room] (f room repo))))
        (finally
          (dh/release repo)
          (dh/delete-database cfg))))))

(defn seed! [git source]
  (repo/commit-files! git {"policy.clj" (.getBytes ^String source "UTF-8")} {:message "policy"})
  :ok)

(defn write! [room source]
  (gs/edit-workspace! (gs/workspace-by-id! (:ctx room) "code") #(seed! % source)))

(defn fact! [room label]
  (systems/edit! (:ctx room) "facts" #(do (dh/transact % [{:case/name label}]) :ok)))
