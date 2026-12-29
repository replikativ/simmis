(ns is.simm.desktop.mcp
  "A Dvergr protocol session scoped to one signed-in local principal."
  (:require [dvergr.mcp.json-rpc :as rpc]
            [clojure.string :as str]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.room-client :as client]
            [jsonista.core :as json]))

(def ^:private prefix "simmis_")
(defn- tool-name [op] (str prefix (name op)))

(defn- context [discover names invoke]
  {:session (atom (rpc/create-session {:server-info {:name "simmis-local" :version "1"}}))
   :discover discover
   :tool-defs (atom (discover))
   :resource-defs (atom {:resources [] :templates []})
   :tool-handlers
   (atom (into {} (for [tool names]
                    [tool (fn [_ args]
                            (let [result (invoke tool args)]
                              {:isError (boolean (:error result))
                               :content [{:type "text" :text (json/write-value-as-string result)}]}))])))})

(defn session [host actor]
  (context #(into [] (remove (comp (into #{} (map tool-name) contract/by-hand-ops) :name)) (ops/available-tools host actor))
           (map tool-name (remove contract/by-hand-ops (keys (ops/catalog))))
           #(ops/invoke! host actor (keyword (subs %1 (count prefix))) %2)))

(defn limited [host path]
  (context (constantly client/tools) (map :name client/tools)
           (partial client/invoke host path)))

(defn slow?
  "Whether a message calls one of the operations that `ops/slow?` names."
  [{:keys [method params]}]
  (let [tool (:name params)]
    (and (= "tools/call" method) (string? tool) (str/starts-with? tool prefix)
         (ops/slow? (keyword (subs tool (count prefix))) (:arguments params)))))

(defn handle! [context message]
  (when (= "tools/list" (:method message))
    (reset! (:tool-defs context) ((:discover context))))
  (rpc/handle-message context message))
