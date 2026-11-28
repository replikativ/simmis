(ns is.simm.simulation.invoice-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dvergr.agent.experiment :as experiment]
            [is.simm.examples.invoice :as invoice]
            [is.simm.examples.invoice.mcp :as mcp]
            [jsonista.core :as json])
  (:import [java.io StringReader StringWriter]))

(def authored-source
  "(ns invoice.policy) (defn requires-approval? [amount-cents] (not (< amount-cents 25000)))")

(defn- mcp-calls [company team]
  (let [calls [{:id 1 :method "initialize" :params {:protocolVersion "2025-11-25"
                                                    :clientInfo {:name "test" :version "1"} :capabilities {}}}
               {:method "notifications/initialized"}
               {:id 2 :method "tools/list"}
               {:id 3 :method "tools/call" :params {:name "invoice_propose" :arguments {:thresholdCents 25000 :proposedSource authored-source}}}
               {:id 4 :method "tools/call" :params {:name "invoice_adopt" :arguments {}}}
               {:id 5 :method "tools/call" :params {:name "invoice_propose"
                                                    :arguments {:thresholdCents 25000 :company "beta"}}}]
        input (str/join "\n" (map #(json/write-value-as-string (assoc % :jsonrpc "2.0")) calls))
        output (StringWriter.)
        mapper (json/object-mapper {:decode-key-fn true})]
    (mcp/serve! company team (StringReader. input) output)
    (mapv #(json/read-value % mapper) (str/split-lines (str output)))))

(defn- exercise-review [a b]
  (let [team (invoice/default-coder)
        bad (invoice/coder (str/replace (slurp (io/resource "is/simm/examples/invoice/coder.clj"))
                                        "(str \">= amount-cents" "(str \"> amount-cents"))
        wrong (invoice/propose! a bad 25000)
        stale (invoice/propose! a team 20000)
        [init listed called denied extra] (mcp-calls a team)
        wire (json/read-value (get-in called [:result :content 0 :text]))
        approved (get-in @(:state a) [:pending (parse-uuid (get wire "id"))])]
    (is (= {:below true :at false :above true} (:checks wrong)))
    (is (= 0.0 (:reward wrong)))
    (is (thrown? Exception (invoice/decide! a (:id wrong) :adopt)))
    (is (= :discard (invoice/decide! a (:id wrong) :discard)))
    (is (= "simmis-invoice" (get-in init [:result :serverInfo :name])))
    (is (= ["invoice_propose"] (mapv :name (get-in listed [:result :tools]))))
    (is (some? (:error denied)))
    (is (true? (get-in extra [:result :isError])))
    (is (= {:below true :at true :above true} (:checks approved)))
    (is (= 1.0 (:reward approved)))
    (is (= authored-source (get-in approved [:diff :after])))
    (is (= (get-in approved [:diff :before]) (:source @(:state a))))
    (is (thrown? Exception (invoice/decide! b (:id approved) :adopt)))
    (is (= :adopt (invoice/decide! a (:id approved) :adopt)))
    (is (= (get-in approved [:diff :after]) (:source @(:state a))))
    (is (thrown? Exception (invoice/decide! a (:id stale) :adopt)))
    (invoice/decide! a (:id stale) :discard)
    (is (empty? (:pending @(:state a))))
    (is (false? (invoice/requires-approval? (:source @(:state a)) 24999)))
    (is (true? (invoice/requires-approval? (:source @(:state b)) 24999)))
    (is (= (:scorecard approved)
           (:scorecard/content-id (experiment/scorecard (:room a) (:scorecard approved)))))))

(deftest edit-review-and-adopt-without-restarting
  (invoice/with-demo-company
    (fn [a] (invoice/with-demo-company (fn [b] (exercise-review a b))))))
