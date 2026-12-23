(ns is.simm.examples.invoice.mcp
  "A stdio MCP capability scoped by the embedding host to one company and coder."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [dvergr.mcp.json-rpc :as rpc]
            [is.simm.examples.invoice :as invoice]
            [jsonista.core :as json]))

(def ^:private tool
  {:name "invoice_propose"
   :description "Simulate an invoice approval threshold change or test a caller-authored Clojure policy, and return the scored source diff for host review."
   :inputSchema {:type "object" :additionalProperties false :required ["thresholdCents"]
                 :properties {:thresholdCents {:type "integer" :minimum 1 :maximum 1000000000}
                              :proposedSource {:type "string" :minLength 1 :maxLength 16384}}}})

(defn serve! [company team reader writer]
  (let [handler (fn [_ args]
                  (when-not (and (contains? args :thresholdCents) (every? #{:thresholdCents :proposedSource} (keys args))
                                 (or (not (contains? args :proposedSource)) (string? (:proposedSource args))))
                    (throw (ex-info "Expected thresholdCents and optional proposedSource" {})))
                  (let [result (invoice/propose! company team (:thresholdCents args) (:proposedSource args))]
                    {:content [{:type "text" :text (json/write-value-as-string result)}]}))
        context {:session (atom (rpc/create-session {:server-info {:name "simmis-invoice" :version "1"}}))
                 :tool-defs (atom [tool]) :tool-handlers (atom {(:name tool) handler})}
        mapper (json/object-mapper {:decode-key-fn true})]
    (doseq [line (line-seq (io/reader reader))]
      (let [response (try
                       (rpc/handle-message context (json/read-value line mapper))
                       (catch com.fasterxml.jackson.core.JsonProcessingException _
                         {:jsonrpc "2.0" :id nil :error {:code -32700 :message "Parse error"}}))]
        (when response
          (.write ^java.io.Writer writer (str (json/write-value-as-string response) "\n"))
          (.flush ^java.io.Writer writer))))))

(defn -main [& [host-config]]
  (let [output *out*]
    (binding [*out* *err*]
      (try (let [serve #(serve! % (invoice/default-coder) *in* output)]
             (if host-config
               (let [{:keys [database company-id]} (edn/read-string (slurp host-config))]
                 (when-not (and (map? database) (keyword? company-id))
                   (throw (ex-info "Expected host :database and :company-id" {})))
                 (invoice/with-stored-company database company-id serve))
               (invoice/with-demo-company serve)))
           (finally (shutdown-agents))))))
