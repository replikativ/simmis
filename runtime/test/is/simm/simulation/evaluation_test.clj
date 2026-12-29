(ns is.simm.simulation.evaluation-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.simulation.evaluation :as e]))

(def forecast
  (e/freeze {:question "How many arrivals?" :unit "people" :loss :mae
             :through 1 :source "gate" :calibration-id "r1" :result-id "run-42"
             :models ["constant" "hourly"] :cases [[2 "west" [5 2]] [2 "east" [5 8]]]}))
(def evidence {:source "gate" :revision "r2" :observations [[2 "west" 3] [2 "east" 9]]})

(deftest paired-loss-on-exactly-the-frozen-cases
  (let [score (e/score forecast evidence)]
    (is (= {"constant" 3.0 "hourly" 1.0} (:mean score)))
    (is (= score (e/score forecast (update evidence :observations #(vec (reverse %))))))
    (is (not= (:id score) (:id (e/score forecast (assoc evidence :revision "r3")))))
    (is (re-find #"east .*hourly .*8.0 .*9 .*1.0" (e/review-page score))))
  (doseq [bad [{:revision ""} {:source "other"} {:observations [[2 "west" 3]]}
               {:observations [[2 "west" 3] [2 "east" 9] [3 "east" 0]]}
               {:observations [[2 "west" 3] [2 "west" 3]]}
               {:observations [[2 "west" ##NaN] [2 "east" 9]]}]]
    (is (thrown? Exception (e/score forecast (merge evidence bad)))))
  (doseq [bad [{:loss :brier} {:through 2} {:models ["constant" "constant"]}
               {:cases [[2 "west" [5 ##Inf]]]} {:cases [[2 "west" [1]]]}
               {:cases [[2 "west" [5 6]] [2 "west" [5 6]]]}]]
    (is (thrown? Exception (e/freeze (merge forecast bad)))))
  (is (thrown? Exception (e/score (assoc forecast :unit "trips") evidence))))
