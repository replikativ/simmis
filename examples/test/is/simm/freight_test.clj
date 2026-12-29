(ns is.simm.freight-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.worlds :as worlds]
            [is.simm.freight :as freight]))

(defn- close? [a b] (< (abs (- a b)) 1e-10))

(deftest two-clocks-see-the-same-day
  (let [text (slurp "worlds/freight.model.clj")
        run (fn [p capacity]
              (worlds/sample text 42 1 [{:at 0 :value {:type "probability" :value p}}
                                        {:at 0 :value {:type "capacity" :value capacity}}]))]
    (is (= {"daily" 0.0 "event" 1.0 "missed" 1.0 "extra" 4.0 "peak" 14.0} (run 1 10)))
    (is (= {"daily" 0.0 "event" 0.0 "missed" 0.0 "extra" 0.0 "peak" 8.0} (run 0 10)))
    (is (zero? (get (run 1 14) "event")))
    (is (= 1.0 (get (run 0 7) "daily")))))

(deftest freeze-before-scoring
  (let [p (freight/forecast freight/training)
        frozen (edn/read-string (pr-str p))
        score #(freight/evaluate frozen (assoc freight/training :days %))
        result (score {4 true 5 false})]
    ;; Prior odds 1. Two overflows in three days give likelihood ratio 3.
    (is (close? 0.75 (get-in p [:inference :posterior 0.75])))
    (is (string? (get-in p [:basis :engine :versions 'org.replikativ/foerster])))
    (is (uuid? (get-in p [:basis :rules :id])))
    (is (uuid? (get-in frozen [:basis :calibration :id])))
    (is (= 2 (get-in frozen [:basis :trial :count]) (count (get-in frozen [:basis :trial :runs]))))
    (is (re-find #"evidence itself" (get-in frozen [:inference :explanation])))
    (is (= :exact (get-in p [:inference :contract :normalizer :status])))
    (is (close? 0.625 (get-in p [:probability :event])))
    (is (zero? (get-in p [:probability :daily])))
    (is (close? 2.5 (:expected-extra-positions p)))
    (is (close? 0.625 (get-in p [:expected-difference :missed])))
    (is (= 10 (get-in frozen [:study :assumptions :capacity :value])))
    (is (= :synthetic (get-in frozen [:study :assumptions :capacity :source :kind])))
    (is (= [:daily :event] ((juxt :coarse :fine) (get-in frozen [:study :comparisons :missed]))))
    (is (= p (freight/forecast freight/training)))
    (is (= (:id p) (:forecast result)))
    (is (close? 0.265625 (get-in result [:mean-brier :event])))
    (is (close? 0.5 (get-in result [:mean-brier :daily])))
    (is (not= (:id result) (:id (score {4 false 5 true}))))
    (is (thrown? Exception (score {3 false 4 true})))
    (is (thrown? Exception (score {4 true})))
    (is (thrown? Exception (score {4 true 5 false 6 true})))
    (is (thrown? Exception (score {4 nil})))
    (is (thrown? Exception (score {})))
    (is (thrown? Exception (freight/evaluate frozen {:source :other :days {4 true}})))
    (is (thrown? Exception (freight/evaluate (assoc-in p [:probability :event] 1)
                                             (assoc freight/training :days {4 true}))))))
