(ns is.simm.desktop.campaign-inference
  "Grade the certified decisions, without repeating any candidate effects."
  (:require [org.replikativ.foerster.core :as f]
            [org.replikativ.foerster.dist :as dist]
            [org.replikativ.foerster.measure :as m]
            [org.replikativ.spindel.core :as sp]))

(defn rank [attempts cases]
  (let [scores (into {} (map (fn [{:keys [candidate case passed]}]
                               [[candidate case] (if passed 0.0 -1.0)])) attempts)
        prior (dist/categorical [["signup" 0.5] ["screened" 0.5]])
        model (fn []
                (sp/task
                  (let [candidate (f/sample prior :id :candidate)]
                    (doseq [k cases]
                      (sp/with-path [:grade k]
                        (f/factor (scores [candidate k]) :barrier true)))
                    candidate)))
        driver (sp/world)
        opts {:seed 17 :genealogy? true :resampling :systematic
              :world-policy :fresh :resample-threshold 1.0}]
    (try
      (sp/with-world driver
        (let [measure (sp/value (f/smc-infer model 32 opts) 30000 nil)]
          (when-not measure (throw (ex-info "Ranking timed out" {:reason :incomplete})))
          {:seed (:seed opts) :grader "exact-log-potential-v1" :cases cases
           :population (frequencies (map :result (m/get-contexts measure)))
           :history (mapv #(select-keys % [:resampled? :ancestors]) (:history measure))}))
      (finally (sp/release-world! driver)))))
