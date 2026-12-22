(ns is.simm.simulation
  (:require [dvergr.agent.episode :as episode]
            [dvergr.agent.trajectory :as trajectory]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.agent.roster :as roster]
            [dvergr.catalog.room :as catalog]
            [dvergr.catalog.dataset :as dataset]))

(defn prepare
  "Build a Dvergr experiment from template files, without running anything.
   The host supplies the roster and optional evaluator. The template cannot
   choose a payer, authorize tools or substitute a host evaluator."
  [team {:keys [name files split cases candidates repetitions params]
         :or {repetitions 1}} host-evaluator]
  (let [bundle (catalog/bundle name files (if host-evaluator :program :benchmark))
        selection (dataset/selection bundle {:split split :cases cases})
        setup (catalog/world-setup bundle)
        evaluator (or host-evaluator (catalog/evaluator bundle {:params params}))
        environments (mapv #(catalog/environment bundle setup evaluator {:params params} %)
                           (or (seq (:cases selection)) [nil]))
        definition (experiment/make-experiment
                    {:id (keyword "simmis.simulation" name)
                     :dataset (experiment/make-dataset
                               {:id (keyword "simmis.dataset" name)
                                :environments environments
                                :metadata (cond-> (dataset/plan-metadata bundle selection)
                                            (seq params) (assoc :template/params params))})
                     :candidates (mapv #(roster/agent team %) candidates)
                     :repetitions repetitions})]
    {:benchmark name :team team :experiment definition
     :capabilities {:world-setup setup :evaluator evaluator}}))

(defn funded-plan
  "Attach the supervisor's candidate and judge allowances to a prepared
   experiment. Pass the result to runner/run-funded on the host. Sizing
   the experiment does not move funds or start a job."
  [{:keys [team experiment] :as plan} allowance]
  (assoc plan :funding (runner/funding-plan team experiment allowance)))

(defn simulate
  "Return a Spindel experiment task in the caller's room. Each candidate
   runs in a fresh world per case. Use prepare and funded-plan for a paid
   host job. A declared dataset requires an explicit split."
  ([room team specification] (simulate room team specification nil))
  ([room team specification host-evaluator]
   (let [{:keys [experiment capabilities]} (prepare team specification host-evaluator)
         {:keys [evaluator world-setup]} capabilities]
     (experiment/run room team experiment {(:ref evaluator) evaluator}
                     {:world-setups {(evaluation/world-setup-ref world-setup) world-setup}}))))

(defn attempt-review
  "Read the host-visible evidence and persisted conversation for one scorecard
   entry in the caller's room. Returns nil for an unknown card or an attempt
   outside that card. The room store controls how long the evidence survives."
  [room scorecard-id attempt-id]
  (when-let [card (experiment/scorecard room scorecard-id)]
    (when-let [entry (some #(when (= attempt-id (:attempt/id %)) %) (:scorecard/entries card))]
      (let [attempt (episode/attempt room attempt-id)]
        (when-not (and attempt (= (:attempt/content-id entry) (:attempt/content-id attempt)))
          (throw (ex-info "Scorecard entry has no matching certified attempt"
                          {:scorecard scorecard-id :attempt attempt-id})))
        {:entry entry
         :evidence (:attempt/evidence attempt)
         :trajectory (trajectory/trajectory room attempt)}))))
