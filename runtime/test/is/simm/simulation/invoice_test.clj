(ns is.simm.simulation.invoice-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as db]
            [dvergr.agent.roster :as roster]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.tool-schema :as tool-schema]
            [dvergr.discourse :as discourse]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.providers :as providers]
            [dvergr.runtime.preparation :as preparation]
            [is.simm.simulation :as simulation]
            [is.simm.examples.invoice.review-ui :as ui]
            [clojure.test :refer [deftest is]]
            [dvergr.agent.experiment :as experiment]
            [is.simm.examples.invoice :as invoice]
            [is.simm.examples.invoice.mcp :as mcp]
            [jsonista.core :as json]
            [konserve.memory :as memory])
  (:import [java.io StringReader StringWriter]))

(def authored-source
  "(ns invoice.policy) (defn requires-approval? [amount-cents] (not (< amount-cents 25000)))")

(defn- mcp-calls [company team source]
  (let [calls [{:id 1 :method "initialize" :params {:protocolVersion "2025-11-25"
                                                    :clientInfo {:name "test" :version "1"} :capabilities {}}}
               {:method "notifications/initialized"}
               {:id 2 :method "tools/list"}
               {:id 3 :method "tools/call" :params {:name "invoice_propose" :arguments {:thresholdCents 25000 :proposedSource source}}}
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
        [init listed called denied extra] (mcp-calls a team authored-source)
        wire (json/read-value (get-in called [:result :content 0 :text]))
        approved (invoice/proposal a (parse-uuid (get wire "id")))]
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
    (is (= (get-in approved [:diff :before]) (:source (invoice/active-policy a))))
    (is (thrown? Exception (invoice/decide! b (:id approved) :adopt)))
    (is (= :adopt (invoice/decide! a (:id approved) :adopt)))
    (is (= (get-in approved [:diff :after]) (:source (invoice/active-policy a))))
    (is (thrown? Exception (invoice/decide! a (:id stale) :adopt)))
    (invoice/decide! a (:id stale) :discard)
    (is (= :discard (:status (invoice/proposal a (:id stale)))))
    (is (false? (invoice/requires-approval? (:source (invoice/active-policy a)) 24999)))
    (is (true? (invoice/requires-approval? (:source (invoice/active-policy b)) 24999)))
    (is (= (:scorecard approved)
           (:scorecard/content-id (experiment/scorecard (:room a) (:scorecard approved)))))))

(deftest edit-review-and-adopt-without-restarting
  (invoice/with-demo-company
    (fn [a] (invoice/with-demo-company (fn [b] (exercise-review a b))))))

(deftest review-the-mcp-proposal-after-reopening-the-company
  (let [dir (java.nio.file.Files/createTempDirectory "invoice-review-" (make-array java.nio.file.attribute.FileAttribute 0))
        cfg {:store {:backend :file :id (random-uuid) :path (str dir "/db")}
             :schema-flexibility :write :keep-history? false :value-caps :default}
        source (str authored-source "\n;; <script> " (apply str (repeat 5000 \x)))
        token (str (random-uuid))]
    (try
      (db/create-database cfg)
      (try
        (let [p (invoice/with-stored-company
                  cfg :acme
                  (fn [company]
                    (let [wire (nth (mcp-calls company (invoice/default-coder) source) 2)
                          id (parse-uuid (get (json/read-value (get-in wire [:result :content 0 :text])) "id"))]
                      (invoice/proposal company id))))
              id (:id p)
              post {:request-method :post :form-params {"csrf" token "proposal" (str id) "decision" "adopt"}}]
          (invoice/with-stored-company cfg :other
            (fn [other] (is (= 404 (:status (ui/review other id token post))))))
          (invoice/with-stored-company cfg :acme
            (fn [company]
              (is (= [id] (vec (invoice/pending-ids company))))
              (is (= p (invoice/proposal company id)))
              (let [page (ui/review company id token {:request-method :get})]
                (is (= 200 (:status page)))
                (is (str/includes? (:body page) (str (:scorecard p))))
                (is (str/includes? (:body page) "25000"))
                (is (str/includes? (:body page) "&lt;script&gt;")))
              (is (= 403 (:status (ui/review company id token (update post :form-params dissoc "csrf")))))
              (let [start (promise)
                    submit #(future @start (:status (ui/review company id token post)))
                    requests [(submit) (submit)]]
                (deliver start true)
                (is (= [200 200] (mapv #(deref % 30000 ::timeout) requests))))
              (is (= 409 (:status (ui/review company id token (assoc-in post [:form-params "decision"] "discard")))))))
          (invoice/with-stored-company cfg :acme
            (fn [company]
              (is (= {:revision id :source source} (invoice/active-policy company)))
              (is (empty? (invoice/pending-ids company)))
              (is (= :adopt (:status (invoice/proposal company id)))))))
        (finally (db/delete-database cfg)))
      (finally (doseq [f (reverse (file-seq (.toFile dir)))] (io/delete-file f))))))

(deftest coding-transcript-and-failing-check-survive-reopen
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :schema-flexibility :write :keep-history? false :max-string-length 0}
        team (roster/make-agent (roster/make-roster)
                                {:id :coder :tools #{:clojure_eval}
                                 :model-policy {:provider :test :model "stub"}
                                 :program {:kind :llm :max-model-steps 2 :auto-compact? false}})
        ;; Deliberately mishandle equality so the recipient can diagnose a zero.
        source "(ns invoice.policy) (defn requires-approval? [cents] (> cents 25000))"
        code (str "(spit \"/out/policy.clj\" " (pr-str source) ")")
        calls (atom 0)]
    (db/create-database cfg)
    (try
      (let [{:keys [id scorecard]}
            (with-redefs [providers/ensure-initialized! (constantly nil)
                          chat-agent/messages->api-format (fn [messages _ _] messages)
                          model-chat/chat (fn [_ _]
                                            (if (= 1 (swap! calls inc))
                                              {:tool-calls [{:id "edit" :name "clojure_eval" :input {:code code}}]
                                               :content "" :usage {:input-tokens 1 :output-tokens 1} :stop-reason :tool-use}
                                              {:content "Saved policy." :usage {:input-tokens 1 :output-tokens 1}
                                               :stop-reason :end-turn}))]
              (invoice/with-stored-company cfg :acme #(invoice/propose! % team 25000)))]
        (is (= 2 @calls))
        (invoice/with-stored-company cfg :other
          #(is (nil? (simulation/attempt-review (:room %) scorecard id))))
        (invoice/with-stored-company cfg :acme
          (fn [{:keys [room]}]
            (is (nil? (simulation/attempt-review room scorecard (random-uuid))))
            (let [{:keys [entry evidence trajectory]} (simulation/attempt-review room scorecard id)
                  messages (:messages trajectory)]
              (is (= 0.0 (:reward entry)))
              (is (= {:below true :at false :above true} (:checks trajectory)))
              (is (= source (:source evidence)))
              (is (= "Saved policy." (:content (last messages))))
              (is (some #(= "edit" (:tool-use-id %)) messages))
              (let [edit (first (filter #(= "clojure_eval" (:tool-use/name %)) (mapcat :tool-uses messages)))]
                (is (= code (:code (tool-schema/input-entity->args (:tool-use/input edit))))))))))
      (finally (db/delete-database cfg)))))

(deftest host-releases-its-temporary-workspace
  (let [stores #(set (keys @memory/memory-store-registry))
        before (stores)]
    (invoice/with-demo-company (constantly nil))
    (is (= before (stores)))
    (is (thrown-with-msg? Exception #"stop" (invoice/with-demo-company (fn [_] (throw (ex-info "stop" {}))))))
    (is (= before (stores)))))

(deftest host-retains-both-stores-until-room-close-recovers
  (let [stores #(set (keys @memory/memory-store-registry))
        before (stores)
        entered (promise)
        unblock (promise)
        worker (atom nil)
        close! discourse/close-room!
        expected-stores (atom nil)
        policy (atom nil)
        body-error (ex-info "stop serving" {})
        failure (try
                  (with-redefs [discourse/close-room! (fn [room] (close! room {:deadline-ms 10}))]
                    (invoice/with-demo-company
                      (fn [{:keys [room] :as company}]
                        (reset! expected-stores (stores))
                        (reset! policy (invoice/active-policy company))
                        (reset! worker
                                (future
                                  (preparation/with-host-operation!
                                    room
                                    (fn [_]
                                      (deliver entered true)
                                      (loop []
                                        (when (= ::interrupted
                                                 (try (deref unblock 10000 nil)
                                                      (catch InterruptedException _ ::interrupted)))
                                          (recur)))
                                      (invoice/active-policy company)))))
                        (is (true? (deref entered 5000 false)))
                        (throw body-error))))
                  (catch clojure.lang.ExceptionInfo e e))
        {:keys [type report retry-close!]} (ex-data failure)]
    (try
      (is (= ::invoice/close-pending type))
      (is (= :stuck (:status report)))
      (is (= [body-error] (vec (.getSuppressed failure))))
      (is (= @expected-stores (stores)))
      (is (= 2 (count (remove before (stores)))))
      (finally
        (deliver unblock true)
        (is (= @policy (deref @worker 10000 ::timeout)))
        (when retry-close! (retry-close!))))
    (is (= before (stores)))
    (when retry-close! (retry-close!))
    (is (= before (stores)))))

(deftest host-retries-disposal-from-the-failed-step
  (let [stores #(set (keys @memory/memory-store-registry))
        before (stores)
        delete! db/delete-database
        attempted (atom [])
        protected (atom #{})
        failure (ex-info "workspace deletion unavailable" {})]
    (with-redefs [db/delete-database
                  (fn [cfg]
                    (let [id (get-in cfg [:store :id])]
                      (when (contains? @protected id)
                        (swap! attempted conj id)
                        (when (= 1 (count @attempted)) (throw failure)))
                      (delete! cfg)))]
      (let [pending (try
                      (invoice/with-demo-company
                        (fn [_] (reset! protected (set (remove before (stores))))))
                      (catch clojure.lang.ExceptionInfo e e))
            retry-close! (:retry-close! (ex-data pending))]
        (is (identical? failure (ex-cause pending)))
        (is (= @protected (set (remove before (stores)))))
        (when retry-close! (retry-close!))
        (is (= 3 (count @attempted)))
        (is (= (first @attempted) (second @attempted)))
        (is (= @protected (set @attempted)))
        (is (= before (stores)))))))
