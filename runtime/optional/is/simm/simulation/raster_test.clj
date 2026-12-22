(ns is.simm.simulation.raster-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.simulation.dynamics-test :as fixture]
            [org.replikativ.foerster-raster.block :as rb]
            [org.replikativ.foerster.block :as block]
            [raster.core :refer [deftm]]
            [raster.numeric :as n]))

(deftm gauge-score [level :- Double, observed :- Double] :- Double
  (let [error (n/- level observed)] (n/* -0.5 (n/* error error))))

(def gauge
  (rb/raster-block {:block/id :gauge
                    :block/latents [{:name :level :shape [] :support :real}]
                    :block/target :observation}
                   #'gauge-score
                   {:args (fn [^doubles theta observed] [(aget theta 0) (double observed)])
                    :theta [0]}))

(deftest compiled-observation
  (let [lp (block/capability gauge :log-density)
        score (fn [_ {:keys [level]}] (lp (double-array [level]) 3.0))
        p (fixture/estimate score)]
    (println "Raster SMC" p)
    (let [[v grad] ((block/capability gauge :value+grad) (double-array [1.0]) 3.0)]
      (is (= -2.0 v))
      (is (= [2.0] (vec grad))))
    (is (= -2.0 (score 1 {:level 1.0})))
    (is (= 0.0 (double (score 1 {:level 3.0}))))
    (is (< (abs (- p (fixture/estimate fixture/likelihood))) 1.0e-10))))
