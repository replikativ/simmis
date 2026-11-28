(ns is.simm.examples.invoice
  "An embedded invoice-policy simulation. The host owns a company's active
   policy and review decisions. Dvergr owns the scored attempts in its room."
  (:require [clojure.java.io :as io]
            [datahike.api :as db]
            [dvergr.discourse :as discourse]
            [dvergr.room.store.datahike :as datahike]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.roster :as roster]
            [dvergr.catalog.checker :as checker]
            [dvergr.catalog.workspace :as workspace]
            [is.simm.simulation :as simulation]
            [org.replikativ.spindel.blocking]
            [org.replikativ.spindel.v2.core :as v2]))

(defn company [room]
  {:room room
   :state (atom {:revision (random-uuid)
                 :source (slurp (io/resource "is/simm/examples/invoice/policy.clj"))
                 :pending {}})})

(defn with-demo-company
  "Run f with a company and one owned in-memory Datahike store for both
   attempts and chat traces. Embedders can pass a persistent room to company."
  [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :keep-history? false :schema-flexibility :write :value-caps :default}]
    (db/create-database cfg)
    (try
      (let [conn (db/connect cfg)]
        (try
          (let [room (discourse/make-room {:id (keyword (str "invoice-" (random-uuid)))
                                           :ctx (ctx/world) :store (datahike/make conn)})]
            (try (f (company room))
                 (finally (discourse/close-room! room))))
          (finally (db/release conn))))
      (finally (db/delete-database cfg)))))

(defn coder [source]
  (roster/make-agent (roster/make-roster {:id :invoice/team})
                     {:id :coder :tools #{} :sandbox #{}
                      :program {:kind :sci :source source :entrypoint 'invoice.coder/main
                                :args [] :timeout-ms 30000}}))

(defn default-coder []
  (coder (slurp (io/resource "is/simm/examples/invoice/coder.clj"))))

(defn requires-approval?
  "Execute a captured policy in Dvergr's bounded checker SCI context."
  [source amount-cents]
  (let [runner "\n(defn check [amount] {:checks {:approval (requires-approval? amount)} :reward 0})"
        verdict (checker/run-checker (str source runner) amount-cents)]
    (get-in verdict [:checks :approval])))

(defn- evaluator [threshold]
  (evaluation/make-evaluator
   {:id :invoice/threshold :version 1
    :basis [:invoice/approval-boundary-v1 threshold]
    :capture (fn [{room :world/room}]
               (get (workspace/read-tree room "/out" {:strict? true}) "/out/policy.clj"))
    :observe (fn [{:keys [default result] source :execution/evidence}]
               (assoc default :source source :completed? (= :completed (:run/status result))))
    :verify (fn [_ {:keys [source completed?]}]
              (let [passes? (fn [amount expected]
                              (and completed? (string? source)
                                   (try (= expected (requires-approval? source amount))
                                        (catch Exception _ false))))
                    checks {:below (passes? (dec threshold) false)
                            :at (passes? threshold true)
                            :above (passes? (inc threshold) true)}]
                {:checks checks :reward (if (every? true? (vals checks)) 1.0 0.0)}))}))

(defn propose!
  "Run the host-selected coding agent on a snapshot. The receipt identifies
   the exact source available for host review, even if another proposal wins."
  ([company team threshold] (propose! company team threshold nil))
  ([{:keys [room state]} team threshold proposed-source]
   (when-not (and (integer? threshold) (<= 1 threshold 1000000000))
     (throw (ex-info "threshold-cents must be an integer between 1 and 1000000000" {})))
   (when-not (or (nil? proposed-source)
                 (and (string? proposed-source) (<= 1 (count proposed-source) 16384)))
     (throw (ex-info "proposedSource must contain 1 to 16384 characters" {})))
   (let [{:keys [revision source]} @state
         files {"workflow.edn" (slurp (io/resource "is/simm/examples/invoice/workflow.edn"))
                "fixtures/repo/policy.clj" source
                "fixtures/request.edn" (pr-str (cond-> {:threshold-cents threshold}
                                                  proposed-source (assoc :proposed-source proposed-source)))}
         {:keys [attempts scorecard]}
         (binding [v2/*world* (:ctx room)]
           (v2/value (simulation/simulate room team {:name "invoice-approval" :files files
                                                      :candidates [:coder]} (evaluator threshold))))
         [attempt] attempts
         id (:attempt/id attempt)
         entry (first (:scorecard/entries scorecard))]
     (when-not (and id (= id (:attempt/id entry)))
       (throw (ex-info "Evaluation produced no scored proposal" {})))
     (let [proposal {:id id :base revision :scorecard (:scorecard/content-id scorecard)
                     :checks (get-in attempt [:attempt/receipt :attempt/checks]) :passed? (:passed? entry) :reward (:reward entry)
                     :diff {:path "/repo/policy.clj" :before source
                            :after (get-in attempt [:attempt/evidence :source])}}]
       (swap! state assoc-in [:pending id] proposal)
       proposal))))

(defn decide!
  "Host-only. Apply precisely the reviewed file or drop the pending proposal.
   Concurrent proposals are pinned to the active revision they started from."
  [{:keys [state]} id decision]
  (swap! state
         (fn [{:keys [pending revision] :as s}]
           (let [proposal (get pending id)]
             (when-not proposal (throw (ex-info "Unknown proposal in this company" {:id id})))
             (case decision
               :discard (update s :pending dissoc id)
               :adopt (do
                        (when-not (and (:passed? proposal) (= revision (:base proposal)))
                          (throw (ex-info "Adoption requires passing checks and the reviewed base" {:id id})))
                        (-> s (assoc :source (get-in proposal [:diff :after]) :revision id)
                            (update :pending dissoc id)))))))
  decision)
