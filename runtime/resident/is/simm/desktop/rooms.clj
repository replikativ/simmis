(ns is.simm.desktop.rooms
  "One owned Dvergr lifetime per installed private room. The directory journal
   is authoritative. Recover an interrupted installation by opening the same
   store again before publishing the room."
  (:require [is.simm.desktop.bootstrap :as bootstrap]
            [is.simm.desktop.ledger :as ledger])
  (:import [java.util.concurrent CompletableFuture]))

(defn sourced [lookup id native expected desk]
  (assoc desk :room-id id :native-id native
         :source (bootstrap/ensure! (lookup native) id expected)))

(defn- open! [path id title with-desk initialize]
  (let [ready (CompletableFuture.) stop (promise) done (CompletableFuture.)
        _ (Thread/startVirtualThread
           (fn []
             (try
               (ledger/with-private path id title
                 (fn [room]
                   (with-desk room (fn [desk] (.complete ready (initialize id desk)) @stop))))
               (.complete done nil)
               (catch Throwable error
                 (.complete ready error)
                 (.complete done error)))))]
    (let [desk (.join ready)]
      (when (instance? Throwable desk) (throw desk))
      {:desk desk :stop stop :done done})))

(defn with-registry [path with-desk initialize serve]
  (let [owners (atom {})
        install-for! (fn [id title open-desk]
                   (locking owners
                     (when-not (get @owners id)
                       (let [entry (open! path id title open-desk initialize)]
                         (swap! owners assoc id entry)))))]
    (try
      (serve {:install-for! install-for! :install! #(install-for! %1 %2 with-desk) :lookup #(get-in @owners [% :desk])})
      (finally
        (doseq [{:keys [stop]} (vals @owners)] (deliver stop true))
        (let [errors (doall (keep (fn [{:keys [done]}] (.join ^CompletableFuture done)) (vals @owners)))]
          (when (seq errors) (throw (first errors))))))))
