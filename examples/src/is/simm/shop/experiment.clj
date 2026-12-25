(ns is.simm.shop.experiment
  "A host fixture for a room agent that develops a shipping submodel.
   The host alone can grant a model. No installation or publication."
  (:require [clojure.java.io :as io]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.episode :as episode]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.room.resident :as resident]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.draft :as draft]
            [is.simm.desktop.files :as files]))

(def path "Experiments/Shop/ship.clj")
(def driver-path "Experiments/Shop/repair.clj")
(def starter "(ns shop.model)\n(defn main [weeks] (mapv second weeks))\n")

(defn templates []
  {path starter driver-path (slurp (io/resource "is/simm/shop/repair.sci"))})

(defn monitor!
  "A passive Dvergr resident. No effect grants. The supervisor delivers
   forecasts and observations using resident/step! and owns close!."
  [room revision]
  (resident/open! {:source (slurp (io/resource "is/simm/shop/watch.sci"))
                   :initial {:model revision :next-week 1 :misses 0}
                   :grant {:room (:id room) :actor :analyst :operations {}}}))

;; [waiting, arrivals, capacity]. Answers never go into the agent task.
(def observations [[0 8 10] [0 12 10] [5 4 10] [3 8 6] [2 4 0]])
(def validation [[8 0 3] [0 0 10] [0 15 6] [23 5 100] [11 0 0] [0 2 3]])

(defn- checks [task result]
  (let [rows (when (and (vector? result) (= (count task) (count result)))
               (map vector task result))
        correct? (fn [[[waiting arriving capacity] actual]]
                   (= (min capacity (+ waiting arriving)) actual))
        pass? (fn [pred] (let [xs (filter (comp pred first) rows)]
                           (boolean (and (seq xs) (every? correct? xs)))))]
    {:ordinary (pass? (fn [[w a c]] (and (zero? w) (<= a c))))
     :capacity (pass? (fn [[w a c]] (> (+ w a) c)))
     :backlog (pass? (fn [[w]] (pos? w)))}))

(def verifier
  (evaluation/make-evaluator
   {:id :shop/shipments :version 2
    :observe (fn [facts] (:default facts))
    :verify (fn [env {:keys [result]}]
              (let [task (:environment/task env)
                    scores (checks task (when (#{observations validation} task) result))]
                {:checks scores :reward (/ (count (filter true? (vals scores))) 3.0)}))}))

(defn author-grant [{:keys [model microdollars]}]
  (when-not (and (string? model) (seq model) (pos-int? microdollars))
    (throw (ex-info "A model and a positive wallet allocation are required" {:reason :invalid})))
  (registry/ensure-models-loaded!)
  (let [id (registry/resolve-alias model)
        provider (:provider (registry/get-model id))]
    (when-not provider (throw (ex-info "Unknown author model" {:reason :invalid})))
    {:model id :provider provider :resources {resource/microdollars microdollars}}))

(defn start!
  "Caller supplies a registered room and a previously authorized immutable
   Memory. Returns a Run handle and its input revision for review."
  ([room db access] (start! room db access nil))
  ([room db access author]
   (when-not (and (string? (:principal access)) (:id access) (:generation access) (contains? (:rights access) :read))
     (throw (ex-info "Read grant required" {:reason :denied})))
   (let [{:keys [model provider resources]} (when author (author-grant author))
         snapshot (atom db)
         basis (files/head snapshot)
         source (files/source snapshot path basis)
         driver (files/source snapshot driver-path basis)
         _ (when-not (and (seq source) (seq driver))
             (throw (ex-info "Missing shop workflow source" {:reason :missing})))
         builder (cond-> {:kind :sci :entrypoint 'shop.repair/main :args []
                          :source driver :timeout-ms 180000}
                   model (assoc :models #{model} :max-model-calls 2))
         team (roster/make-agent (roster/make-roster)
                                 {:id :builder :tools #{} :sandbox #{:foerster/inference}
                                  :program builder})
         task {:task-data observations :validation validation :model model
               :source source :basis basis :memory (select-keys access [:id :generation])}
         policy {:providers (if provider #{provider} #{}) :tools #{}
                 :sandboxes #{#{} #{:foerster/inference}}
                 :program-kinds #{:sci} :max-attempts 6 :max-parallelism 1}
         capabilities {:evaluators {(evaluation/evaluator-ref verifier) verifier}
                       :world-setups {}}]
     {:basis basis :access access :path path
      :handle (program/hire-prepared-in!
               room room team :builder
               (cond-> {:task task :settlement :discard}
                 resources (assoc :resources resources))
               nil nil
               (cond-> {:delegation-policy policy :experiment-capabilities capabilities}
                 model (assoc :allocation allowance/policy)))})))

(defn investigate!
  "The caller admits one review signal at a time under its existing room
   authority. A later model revision needs its own observations."
  ([room db access signal] (investigate! room db access signal nil))
  ([room db access signal author]
   (when (= :request-model-review (:action signal))
     (when-not (= (:revision signal) (files/head (atom db)))
       (throw (ex-info "Model changed since forecast" {:reason :stale})))
     (start! room db access author))))

(defn- certified-program [room parent attempt task]
  (let [{:episode/keys [agent receipt run environment]}
        (when (uuid? attempt) (episode/export room attempt))]
    (when (and (= parent (:run/parent run)) (= :discarded (:run/settlement-status run))
               (= :completed (:run/status run)) (= :completed (:attempt/status receipt))
               (= :sci (get-in agent [:agent/program :kind]))
               (= 'shop.model/main (get-in agent [:agent/program :entrypoint]))
               (empty? (:agent/tools agent)) (empty? (:agent/sandbox agent))
               (not (roster/granted-models agent))
               (= (evaluation/evaluator-ref verifier) (:environment/verifier environment))
               (= :shop/shipments (:environment/id environment))
               (= task (:environment/task environment))
               (= #{:ordinary :capacity :backlog} (set (keys (:attempt/checks receipt))))
               (experiment/passed? receipt))
      (:agent/program agent))))

(defn retained
  "An edit that waits for `branches/propose!`, with the text of its files, so
   that a study can keep it as EDN."
  [edit]
  (update edit :files update-vals files/decode))

(defn review!
  "In the authorized host, make the exact child program from the certified
   Attempts an edit to propose, see `retained`. The driver selects IDs. Both must
   certify the same program."
  [room conn access {:keys [basis handle] :as admission}]
  (when-not (= access (:access admission))
    (throw (ex-info "Memory grant changed" {:reason :stale})))
  (let [{:run/keys [id status value]} @handle
        selected (:selected value)
        candidate (certified-program room id selected observations)]
    (when-not (and (= :completed status) (= :review (:status value))
                   candidate (= candidate (certified-program room id (:validated value) validation)))
      (throw (ex-info "No verified child to review" {:reason :invalid})))
    (retained (draft/program-edit conn (:principal access) access
                                  {:command (str selected) :memory (:id access)
                                   :path path :basis basis :text (:source candidate)}))))
