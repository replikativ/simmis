(ns is.simm.desktop.mcp
  "A Dvergr protocol session scoped to one signed-in local principal."
  (:require [dvergr.mcp.json-rpc :as rpc]
            [clojure.string :as str]
            [is.simm.desktop.operations :as ops]
            [jsonista.core :as json]))

(def ^:private prefix "simmis_")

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
     :tool-handlers (atom (into {} (map (fn [op] [(str prefix (name op)) (handler op)]))
                                 (keys (ops/catalog))))}))

(defn slow?
  "Whether a message calls one of the operations that `ops/slow?` names."
  [{:keys [method params]}]
  (let [tool (:name params)]
    (and (= "tools/call" method) (string? tool) (str/starts-with? tool prefix)
         (ops/slow? (keyword (subs tool (count prefix)))))))

(defn handle! [context message]
  (when (= "tools/list" (:method message))
    (reset! (:tool-defs context) ((:discover context))))
  (rpc/handle-message context message))
