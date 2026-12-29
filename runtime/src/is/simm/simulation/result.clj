(ns is.simm.simulation.result
  "Describe completed calculations. Read guarantees from Foerster, never
   from a method name, a model's output or the number of particles."
  (:require [hasch.core :as hasch]
            [org.replikativ.foerster.contract :as contract]))

(defn inference-explanation
  "Only for the contract returned by host inference. An absent or unfamiliar
   contract cannot support even a partial claim about the evidence."
  [terms]
  (if (and (map? terms) (:semantics terms) (map? (:normalizer terms))
           (every? #{:status :estimator} (keys (:normalizer terms)))
           (or (not (contains? (:normalizer terms) :estimator))
               (keyword? (get-in terms [:normalizer :estimator])))
           (try (contract/check terms) (catch clojure.lang.ExceptionInfo _ nil)))
    (let [{:keys [semantics normalizer weight-contract adaptation approximation]} terms]
      (str "Foerster returned " (contract/semantics semantics) ". "
           "The model evidence is reported as " (contract/normalizer-statuses (:status normalizer))
           (when-let [estimator (:estimator normalizer)] (str " (" estimator ")")) ". "
           (when (= :unbiased (:status normalizer)) "The guarantee applies before taking logarithms. ")
           (when weight-contract (str "Weights require care because " (contract/weight-contracts weight-contract) ". "))
           (when adaptation (str "The calculation used " (contract/adaptations adaptation) ". "))
           (when approximation (str "It approximated the target because " (contract/approximations approximation) ". "))
           "This describes the calculation under the model. It establishes neither convergence nor predictive accuracy."))
    "No usable inference contract was returned. No guarantee about model evidence or predictive accuracy is available."))

(defn batch
  "Finish a settled report. A result identifies the calculation and figures,
   independent of worker count, retries, presentation and access rights."
  [{:keys [done repeatable?] :as report}]
  (let [record (select-keys report [:path :playtest :parameters :input-id :study-id
                                    :done :repeatable? :means :sample-sd :mean-se])]
    (assoc report
           :result-id (str (hasch/uuid record))
           :explanation
           (str (if (= 1 done)
                  "The result uses one seed. There is no estimate of spread."
                  (str "Means use " done " seeds. Standard errors estimate sampling error of the means assuming independent seeds."))
                (when repeatable? " Each seed was replayed and counted once.")
                " This calculation does not measure forecast accuracy."))))
