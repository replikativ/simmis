(ns is.simm.desktop.rooms
  "One owned Dvergr lifetime per open room. The organization is authoritative.
   Recover an interrupted installation by opening the same store again before
   publishing the room."
  (:require [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.scheduling :as scheduling])
  (:import [java.util.concurrent CompletableFuture]))

(defn- open! [path host {:keys [id title] :as room} with-desk]
  (let [ready (CompletableFuture.) stop (promise) done (CompletableFuture.)
        _ (Thread/startVirtualThread
           (fn []
             (try
               (ledger/with-room path id title host
                 (fn [control]
                   (with-desk control room (fn [desk] (.complete ready desk) @stop))))
               (.complete done nil)
               (catch Throwable error
                 (.complete ready error)
                 (.complete done error)))))]
    (let [desk (.join ready)]
      (when (instance? Throwable desk) (throw desk))
      {:desk desk :stop stop :done done})))

(defn- with-owners
  "Serve {:open! :lookup :desks}. `open!` takes a room of the organization and
   is idempotent. `with-desk` receives its Dvergr room, the room and a ready
   callback, and holds everything open until that callback returns."
  [path host with-desk serve]
  (let [owners (atom {}) closed? (atom false)
        open-room! (fn [{:keys [id] :as room}]
                     ;; Admission on the owner thread takes the host fence.
                     ;; Waiting here while holding it would deadlock both.
                     (when (and (:fence host) (Thread/holdsLock (:fence host)))
                       (throw (ex-info "Room admission needs the host fence" {:reason :unavailable})))
                     (locking owners
                       (when @closed? (throw (ex-info "The instance is closing" {:reason :unavailable})))
                       (when-not (get @owners id)
                         (swap! owners assoc id (open! path host room with-desk)))
                       (get-in @owners [id :desk])))]
    (try
      (serve {:open! open-room!
              :lookup #(get-in @owners [% :desk])
              :desks #(into {} (map (fn [[id entry]] [id (:desk entry)])) @owners)})
      (finally
        ;; Wait for a room that is still opening, then admit no more.
        (locking owners (reset! closed? true))
        (doseq [{:keys [stop]} (vals @owners)] (deliver stop true))
        (let [errors (doall (keep (fn [{:keys [done]}] (.join ^CompletableFuture done)) (vals @owners)))]
          (when (seq errors) (throw (first errors))))))))

(defn with-registry
  "Keep the optional dispatcher open until every room owner has joined."
  [path host with-desk serve]
  (if (:room-dispatch? host)
    (scheduling/with-dispatcher
     (fn [{:keys [executor! stats]}]
       (with-owners path (assoc host :room-executor! executor!) with-desk
         #(serve (assoc % :dispatch-stats stats)))))
    (with-owners path host with-desk serve)))
