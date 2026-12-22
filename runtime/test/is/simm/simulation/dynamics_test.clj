(ns is.simm.simulation.dynamics-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.simulation.dynamics :as dyn]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.foerster.core :as f]
            [org.replikativ.foerster.measure :as measure]
            [org.replikativ.foerster.weights :as weights]
            [org.replikativ.foerster.dist :as dist]))

(def basin
  {:initial {:water 2 :gauge 0} :inputs [:rain]
   :derived [{:id :level :reads [:water] :rule :level/v1}]
   :schedules [{:every 1 :write :water :reads [:water :rain] :rule :balance/v1}
               {:every 2 :write :gauge :reads [:level] :rule :read/v1}]})
(def rules {:level/v1 double :balance/v1 (fn [w rain] (+ w rain -1)) :read/v1 identity})
(defn likelihood [_ {:keys [level]}]
  (* -0.5 (- level 3.0) (- level 3.0)))

(defn estimate [score]
  (let [w (sp/world)]
    (try
      (sp/with-world w
        (let [model (dyn/model basin rules (dyn/initial basin) 1
                               {:rain (fn [_ _] (dist/categorical [[0 0.5] [2 0.5]]))} score)
              post @(f/infer model {:method :smc :particles 256 :seed 17})
              samples (measure/get-particles post)
              ws (weights/normalize (mapv second samples))]
          (reduce + (map (fn [[sample _] weight]
                           (if (= 3.0 (:level (:result sample))) weight 0.0)) samples ws))))
      (finally (sp/release-world! w)))))

(deftest water-balance
  (let [a (dyn/step basin rules (dyn/initial basin) {:rain 2})
        b (dyn/step basin rules a {:rain 0})]
    (is (= {:water 3 :gauge 0} (:cells a)))
    (is (= {:water 2 :gauge 3.0} (:cells b)))
    (is (thrown? Exception (dyn/step basin rules a {})))
    (is (thrown? Exception (dyn/validate! (assoc-in basin [:derived 0 :reads] [:level]))))
    (is (thrown? Exception (dyn/validate! (assoc-in basin [:schedules 1 :write] :water))))
    (is (< (abs (- (estimate likelihood) (/ 1.0 (+ 1 (Math/exp -2.0))))) 0.08))))
