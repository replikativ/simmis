(ns is.simm.simulation.study-test
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.worlds :as worlds]
            [is.simm.simulation.study :as study]))

(def study
  {:assumptions {:dwell {:value 3 :range [0 10] :unit "minutes"
                         :source {:kind :judgment :id "dwell estimate" :revision "2"}}}
   :comparisons {:delay {:coarse :express :fine :local :unit "minutes"
                         :omits "Express service skips a stop."}}})

(defn- model [declaration]
  (str "(ns route) (def simmis-study " (pr-str declaration) ")
        (defn init [_] (get-in simmis-study [:assumptions :dwell :value]))
        (defn step [s inputs _] (or (:minutes (first inputs)) s))
        (defn view [s] {:metrics {:express 7 :local (+ 7 s)}})"))

(deftest a-study-travels-with-its-model
  (let [text (model study)
        inputs [{:at 0 :value {:minutes 5}}]
        result (worlds/trial text {:seconds 1 :inputs inputs})]
    (is (= study (:study (worlds/verified-sample text 14 1 inputs)) (:study result)))
    (is (= 3.0 (get (worlds/sample text 14 1 []) "delay")))
    (is (= 5.0 (:delay (last (:metrics result))) (get (worlds/sample text 14 1 inputs) "delay")))
    (is (= 3 (get-in result [:study :assumptions :dwell :value])) "Inputs leave the declared default alone")
    (is (not-any? #(re-find #"dwell estimate" %) (:frames result)) "The declaration stays out of scene frames"))
  (is (nil? (:study (worlds/trial "(defn init [_] {}) (defn step [s _ _] s)" {:seconds 1})))))

(deftest invalid-declarations-fail-at-load
  (doseq [[path bad] [[[:assumptions] {}]
                      [[:assumptions :dwell :unit] " "]
                      [[:assumptions :dwell :range] [4 5]]
                      [[:assumptions :dwell :range] [5 1]]
                      [[:assumptions :dwell :value] ##NaN]
                      [[:assumptions :dwell :source :kind] :conversation]
                      [[:assumptions :dwell :source :revision] ""]
                      [[:assumptions :dwell :source :body] "additional data"]
                      [[:comparisons :delay :omits] nil]
                      [[:comparisons :delay :fine] :express]
                      [[:comparisons :delay :coarse] :delay]]]
    (testing (str path)
      (let [text (model (assoc-in study path bad))]
        (is (= :load (get-in (worlds/trial text {:seconds 1}) [:failure :in])))
        (is (thrown? clojure.lang.ExceptionInfo (worlds/sample text 1 1 [])))))))

(deftest a-pair-must-use-two-real-numbers-from-the-same-view
  (let [compare-one #(study/compare-view (:comparisons study) {:metrics %})]
    (is (= {:waiting true} (study/compare-view (:comparisons study) {:waiting true})))
    (is (= -1.0 (get-in (compare-one {:local 1 :express 2}) [:metrics :delay])))
    (doseq [metrics [{:local 1} {:local nil :express 2} {:local ##Inf :express 2}
                     {:local Double/MAX_VALUE :express (- Double/MAX_VALUE)}
                     {:local 1 :express 2 :delay 0} {:local 1 :express 2 "delay" 0}]]
      (is (thrown? clojure.lang.ExceptionInfo (compare-one metrics))))))
