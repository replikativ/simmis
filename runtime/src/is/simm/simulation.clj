(ns is.simm.simulation
  (:require [dvergr.agent.episode :as episode]
            [dvergr.agent.trajectory :as trajectory]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.roster :as roster]
            [dvergr.catalog.room :as catalog]
            [is.simm.ops.benchmark-dataset :as dataset]))

(defn simulate
  "Return a Dvergr experiment task in the caller's room. The host supplies
   the template files and roster. Each selected candidate runs in a fresh
   workspace for each selected case. Declared datasets require an explicit split. A host may supply
   a Dvergr Evaluator as the fourth argument to grade captured artifacts.
   For a workspace-aware LLM, provision the room with a committed workspace
   whose skills and AGENTS.md match what the candidate will see. Dvergr
   compares the predicted prompt with the run before issuing a scorecard."
  ([room team specification] (simulate room team specification nil))
  ([room team {:keys [name files split cases candidates repetitions params]
               :or {repetitions 1}} host-evaluator]
   (let [bundle (catalog/bundle name files (if host-evaluator :program :benchmark))
         selection (dataset/select-cases files (keys (:cases bundle)) {:split split :cases cases})
         setup (catalog/world-setup bundle)
         evaluator (or host-evaluator (catalog/evaluator bundle {:params params}))
         environments (mapv #(catalog/environment bundle setup evaluator {:params params} %)
                            (or (seq (:cases selection)) [nil]))
         definition (experiment/make-experiment
                     {:id (keyword "simmis.simulation" name)
                      :dataset (experiment/make-dataset
                                {:id (keyword "simmis.dataset" name)
                                 :environments environments
                                 :metadata (cond-> (or (:metadata selection) {})
                                             (seq params) (assoc :template/params params))})
                      :candidates (mapv #(roster/agent team %) candidates)
                      :repetitions repetitions})]
     (experiment/run room team definition {(:ref evaluator) evaluator}
                     {:world-setups {(evaluation/world-setup-ref setup) setup}}))))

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
