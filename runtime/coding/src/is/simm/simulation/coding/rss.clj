(ns is.simm.simulation.coding.rss
  "Evaluate agents on the pinned document-relative RSS repair fixture."
  (:require [dvergr.agent.experiment :as experiment]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.agent.roster :as roster]
            [dvergr.benchmarks.rss :as fixture]
            [is.simm.simulation :as simulation]))

(defn evaluate!
  "Run one isolated, scored repair and return its scorecard UUID. The caller
   owns a room with a committed workspace and a scorecard-capable store.
   Pass host funding {:source :development :amount-dollars n} for paid models.
   The two-argument form uses native subscription Luna with clojure_eval.
   Supply a roster and candidate ID to evaluate an existing agent instead."
  ([room funding]
   (let [team (roster/make-agent
               (roster/make-roster)
               {:id :coder :tools #{:clojure_eval}
                :model-policy {:provider :codex-subscription :model "codex-subscription-luna-6"}
                :prompt "Work on saved files using the tools available to you; use the REPL for evaluation and tests. Once the task is complete, report the result."
                :program {:kind :llm :auto-compact? false :max-model-steps 32}})]
     (evaluate! room team :coder funding)))
  ([room team candidate-id funding]
   (let [definition (experiment/make-experiment
                     {:id ::repair
                      :dataset (experiment/make-dataset {:id :coding/rss
                                                        :environments [(fixture/definition)]})
                      :metadata {:source-path fixture/source-path :source-before fixture/original-source}
                      :candidates [(roster/agent team candidate-id)]})
         plan {:benchmark :coding/rss :team team :experiment definition
               :capabilities {:world-setup (fixture/world-setup) :evaluator (fixture/evaluator)}}
         result (runner/run-funded room (simulation/funded-plan plan funding))]
     (or (get-in result [:scorecard :scorecard/content-id])
         (throw (ex-info "RSS evaluation produced no certified scorecard" (select-keys result [:incomplete :unfunded])))))))

(defn review
  "Read a repair by scorecard UUID in its original room, including the source
   before and after, artifact capture status, checks, and tool transcript.
   Returns nil for unknown IDs and scorecards from other experiments."
  [room scorecard-id]
  (let [card (experiment/scorecard room scorecard-id)
        definition (:scorecard/experiment card)]
    (when (= ::repair (:experiment/id definition))
      (let [id (:attempt/id (first (:scorecard/entries card)))
            reviewed (simulation/attempt-review room scorecard-id id)
            {:keys [source-path source-before]} (:experiment/metadata definition)
            file (get-in reviewed [:evidence :artifacts :files source-path])]
        (assoc reviewed :diff {:path source-path :before source-before
                               :after (:source file) :status (:status file)})))))
