(ns is.simm.shop.benchmark
  "An offline, reproducible decision experiment. Loading a result never
   runs its source or bills a room."
  (:require [hasch.core :as hasch]
            [is.simm.shop.company :as company]
            [is.simm.shop.forecast :as fc]
            [is.simm.shop.policy :as policy]))

(defn inputs []
  (let [{:keys [history planning]} company/fixture]
    {:orders (mapv second history)
     :planning (assoc (select-keys planning [:slots :shift-cost :per-shift])
                      :waiting (nth (peek history) 4) :target 1000)}))

(defn study! [room {:keys [text run basis model]}]
  (let [{:keys [orders planning] :as data} (inputs)
        run! (fn [k seed] (fc/predict! room text (subvec orders 0 k) seed 256))
        fit (run! 5 17)
        experiment (fn [seed]
                     (let [posterior (run! 8 seed)]
                       {:forecast (fc/summarize posterior nil)
                        :staffing (policy/compare-policies planning posterior (+ 100 seed) 128)}))]
    {:author {:run run :basis basis :model model}
     :inputs (hasch/uuid data)
     :program (fc/executable text)
     :room-source (fc/source "dispatch")
     :holdout (fc/summarize fit (subvec orders 5))
     :replicates (mapv experiment [17 97])}))

(defn changes [{:keys [program room-source] :as study}]
  (when-not (and (= (:inputs study) (hasch/uuid (inputs)))
                 (= room-source (fc/source "dispatch"))
                 (= 2 (count (:replicates study)))
                 (every? #(= (hasch/uuid program) (:code %))
                         (cons (:holdout study) (map :forecast (:replicates study)))))
    (throw (ex-info "Forecast does not match the recorded source or inputs" {})))
  [{:path "Experiments/Shop/demand.clj" :before nil :after program}
   {:path "Experiments/Shop/dispatch.clj" :before nil :after room-source}])
