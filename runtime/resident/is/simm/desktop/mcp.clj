(ns is.simm.desktop.mcp
  "A Dvergr protocol session scoped to one signed-in local principal."
  (:require [dvergr.mcp.json-rpc :as rpc]
            [is.simm.desktop.operations :as ops]
            [jsonista.core :as json]))

(defn session [host actor]
  (let [tools (vec (ops/available-tools host actor))
        handler (fn [op]
                  (fn [_ args]
                    (let [result (ops/invoke! host actor op args)]
                      {:isError (boolean (:error result))
                       :content [{:type "text" :text (json/write-value-as-string result)}]})))]
    {:session (atom (rpc/create-session {:server-info {:name "simmis-local" :version "1"}}))
     :discover #(vec (ops/available-tools host actor))
     :tool-defs (atom tools)
     :resource-defs (atom {:resources [] :templates []})
     :tool-handlers (atom (into {} (map (fn [op] [(str "simmis_" (name op)) (handler op)]))
                                 (keys (ops/catalog))))}))

(defn handle! [context message]
  (when (= "tools/list" (:method message))
    (reset! (:tool-defs context) ((:discover context))))
  (rpc/handle-message context message))
