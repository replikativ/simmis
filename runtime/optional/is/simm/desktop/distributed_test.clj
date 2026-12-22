(ns is.simm.desktop.distributed-test
  "In-process Spindel Distributed contract. The fixture supplies the identity
   normally installed by trusted Kabel ingress. No public listener or token."
  (:require [clojure.core.async :as a]
            [clojure.test :as test :refer [deftest is]]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.operations :as ops]
            [is.simm.intake.host :as intake]
            [is.simm.intake.room-test :as fixture]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.distributed.core :as dist]
            [superv.async :refer [S]]))

(defn- receive [port]
  (let [[v source] (a/alts!! [port (a/timeout 15000)])]
    (when-not (= source port) (throw (ex-info "RPC timeout" {})))
    v))

(def endpoint 'is.simm.desktop.distributed-test/workspace)

(defn- read-at [desk actor revision]
  (locking (:state desk)
    (if (= revision (access/revision @(:state desk) actor))
      (ops/invoke! desk actor :workspace {})
      {:error :stale})))

(defn- install! []
  (dist/register-remote-spin!
    endpoint
    (fn [_]
      (let [{:keys [desk entered resume]} (sp/get-in-world (sp/current-world) [::fixture])
            actor (get-in (dist/current-session) [:principal :sub])
            revision (access/revision @(:state desk) actor)]
        (sp/task
          (a/put! entered true)
          (sp/await-op (dist/channel-op resume))
          (read-at desk actor revision))))))

(deftest distributed-access
  (fixture/funded! {intake/unit 1M}
    (fn [control run]
      (let [owner (str (random-uuid)) actor (str (random-uuid))]
        (ops/with-workspace control run owner {owner "Reviewer" actor "Reader"} nil (constantly nil)
          (fn [desk]
            (let [world (sp/world) client (sp/world) id (random-uuid)
                  principal {:sub actor} in (a/chan 4) out (a/chan 4)
                  entered (a/chan 1) resume (a/chan 1) ready (a/promise-chan)
                  allowed? (fn [ctx]
                             (and (= id (:world-id ctx)) (= endpoint (:fn-name ctx))
                                  (= {} (:arg-map ctx))
                                  (ops/can? desk (get-in ctx [:principal :sub])
                                            (second (:workspace (ops/catalog))))))
                  grant! (fn [basis enabled]
                           (ops/invoke! desk owner :membership
                                        {:command (str (random-uuid)) :basis basis :subject actor
                                         :relation "direct" :enabled enabled}))]
              (try
                (install!)
                (sp/assoc-in-world! world [::fixture] {:desk desk :entered entered :resume resume})
                (dist/register-world! id world)
                ((dist/middleware {:principal-fn (constantly principal) :authorize allowed?
                                   :encode-error (fn [_ e] (println "fixture error" (ex-message e)) {})})
                 [S (atom {:id (random-uuid)}) [in out]])
                ((dist/middleware {:on-session #(a/put! ready %)})
                 [S (atom {:id (random-uuid)}) [out in]])
                (let [session (dist/activate-session! (receive ready) principal)
                      call (fn [during]
                             (let [task (sp/with-world client
                                          (sp/task (sp/await-op (dist/remote-op [session id] endpoint {} {:read-only? true}))))
                                   reply (a/promise-chan)]
                               (try
                                 (sp/value-async task (fn [v failed?] (a/put! reply (if failed? {:refused (:type (ex-data v)) :message (ex-message v)} v))))
                                 (when during
                                   (is (true? (receive entered)))
                                   (during)
                                   (a/put! resume true))
                                 (receive reply)
                                 (finally (sp/release! task)))))]
                  (is (contains? (call (constantly nil)) :members))
                  (is (= {:error :stale} (call #(is (:receipt (grant! 0 false))))))
                  (is (= ::dist/not-authorized (:refused (call nil))))
                  (is (nil? (a/poll! entered)))
                  (is (:receipt (grant! 1 true)))
                  (is (contains? (call (constantly nil)) :members))
                  (receive (dist/stop-session! session)))
                (finally
                  (dist/unregister-world! id)
                  (run! a/close! [in out entered resume])
                  (run! sp/release-world! [world client]))))))))))

(defn -main []
  (System/exit (if (test/successful? (test/run-tests 'is.simm.desktop.distributed-test)) 0 1)))
