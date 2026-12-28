(ns is.simm.desktop.proposal-checks-test
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.proposal-checks :as checks]))

(defn- reader [files]
  (fn [path] (some-> ^String (files path) (.getBytes "UTF-8"))))

(def suite
  {checks/settings "{:sci [price-test]}"
   "test/price_test.clj" "(ns price-test (:require [price] [clojure.test :refer [deftest is]]))
                         (deftest rounding (is (= 3 (price/round 2.6))))"})

(deftest settings-are-explicit
  (is (nil? (checks/check (reader {}) #(throw (AssertionError. %)))))
  (doseq [settings ["garbage" "{}" "{:sci []}" "{:sci [x x]}" "{:sci [x]} {}"
                    "{:sci [../x]}" "{:sci [(println 1)]}" "{:sci [x] :extra true}"]]
    (is (= :invalid (:status (checks/check (reader {checks/settings settings}) (reader {})))) settings)))

(deftest independent-suites
  (let [run #(checks/check (reader suite) (reader {"src/price.clj" %}))]
    (is (= :passed (:status (run "(ns price) (defn round [x] (Math/round x))"))))
    (is (= :error (:status (run "(ns price)"))) "no stale Vars from the previous run")
    (is (= :error (:status (run "(ns price (:require [simmis.memory]))"))))
    (is (= :failed (:status (run "(ns price) (defn round [x] (int x))"))))
    (is (= :failed (:status (run "(ns price) (defn round [_] (throw (ex-info \"oops\" {})))"))))
    (testing "each required namespace must exercise at least one assertion"
      (is (= :failed (:status (checks/check
                               (reader (assoc suite checks/settings "{:sci [price-test empty-test]}"
                                              "test/empty_test.clj" "(ns empty-test)"))
                               (reader {"src/price.clj" "(ns price) (defn round [_] 3)"}))))))))
