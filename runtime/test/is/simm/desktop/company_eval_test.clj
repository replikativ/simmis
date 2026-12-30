(ns is.simm.desktop.company-eval-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.company-eval :as eval]
            [is.simm.desktop.work-test :as work]))

(deftest one-week-at-harbour-tools
  (c/with-company {:prepare work/front-desk}
    (fn [company]
      (let [{:keys [days problems]} (eval/week! company (work/scripted-week))]
        (is (= [:monday :tuesday :wednesday :thursday :friday] (mapv :day days)))
        (is (= [] problems))))))
