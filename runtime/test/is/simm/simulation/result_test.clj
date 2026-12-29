(ns is.simm.simulation.result-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [is.simm.simulation.result :as result]
            [org.replikativ.foerster.contract :as contract]))

(deftest explain-only-the-returned-contract
  (let [explain result/inference-explanation
        exact (contract/weighted-population {:normalizer :exact})
        absent (explain nil)]
    (doseq [terms [exact (contract/weighted-population)
                   (contract/weighted-population {:normalizer :unbiased})
                   (contract/markov-chain)
                   (contract/markov-chain {:estimator :stepping-stone})]]
      (let [s (explain terms)]
        (is (str/includes? s (contract/semantics (:semantics terms))))
        (is (str/includes? s (contract/normalizer-statuses (get-in terms [:normalizer :status]))))))
    (is (str/includes? (explain (contract/markov-chain {:estimator :stepping-stone})) "stepping-stone"))
    (is (str/includes? absent "No guarantee"))
    (doseq [bad [{} (dissoc exact :semantics) (dissoc exact :normalizer)
                 (assoc-in exact [:normalizer :status] :future) (assoc exact :new-term :unknown)
                 (assoc-in exact [:normalizer :future] :unknown)
                 (assoc exact :normalizer {:status :estimate :estimator nil})
                 (assoc-in exact [:normalizer :status] :estimate)]]
      (is (= absent (explain bad))))
    (let [approx (contract/weighted-population
                  {:semantics :approximate-population :approximation :coreset-rejuvenation
                   :adaptation :population :weight-contract :requires-operation-assumptions})
          s (explain approx)]
      (doseq [[k terms] [[:approximation contract/approximations]
                         [:adaptation contract/adaptations]
                         [:weight-contract contract/weight-contracts]]]
        (is (str/includes? s (terms (k approx))))))))

(deftest the-result-identifies-what-was-computed
  (let [report {:path "park.model.clj" :playtest {:tip "v1"} :study-id "a" :input-id "b"
                :parameters {:seed 22 :model "c" :engine {:version 4} :repetitions 2}
                :done 2 :repeatable? true :means {"visits" 3.0}
                :sample-sd {"visits" 0.0} :mean-se {"visits" 0.0}}
        id #(-> % result/batch :result-id)]
    (is (= (id report) (id (assoc report :workers 2 :attempt (random-uuid)))))
    (doseq [path [[:playtest :tip] [:study-id] [:input-id] [:parameters :model]
                  [:parameters :seed] [:parameters :engine :version] [:repeatable?]
                  [:means "visits"] [:sample-sd "visits"] [:mean-se "visits"]]]
      (is (not= (id report) (id (assoc-in report path nil))) (str path)))))
