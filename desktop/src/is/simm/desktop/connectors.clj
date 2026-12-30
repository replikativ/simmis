(ns is.simm.desktop.connectors
  "The host offers a client per provider and permission. Addresses and
   credentials belong to individual people."
  (:require [is.simm.desktop.dropbox-connection :as dropbox]
            [is.simm.desktop.google-connection :as google]
            [is.simm.desktop.graph-connection :as graph]
            [is.simm.desktop.private-store :as private]))

(defn offers [file]
  (when file
    (try
      (let [configs (private/credential file)]
        (when-not (and (vector? configs) (seq configs)
                       (apply distinct? (map (juxt :provider :permission) configs)))
          (throw (ex-info "Invalid offers" {})))
        (mapv (fn [{:keys [provider] :as config}]
                (case provider
                  :dropbox (dropbox/client (dissoc config :provider))
                  :microsoft (graph/client (dissoc config :provider))
                  :google (google/client (dissoc config :provider))))
              configs))
      (catch Exception _
        (throw (ex-info "Invalid private connector configuration" {}))))))
