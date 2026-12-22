(ns is.simm.desktop.contract-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.campaign :as campaign]
            [is.simm.desktop.contract :as contract]))

(deftest campaign-tools-follow-the-installed-data
  (let [core (contract/catalog nil)
        study @campaign/study
        installed (contract/catalog study)
        [_ _ fields required] (:experiment installed)
        schema (contract/object fields required)
        scenario (first (:states study))
        plan (first (:plans scenario))
        args {:command (str (random-uuid)) :study-id (:sha256 study)
              :scenario (:name scenario) :budget (long (:budget plan))}]
    (is (some? study))
    (is (= core (dissoc installed :study :experiment)))
    (is (contains? core :experiment-history))
    (is (contract/valid? schema args))
    (is (not (contract/valid? schema (assoc args :scenario "unknown"))))
    (is (not (contract/valid? schema (assoc args :room "other"))))
    (is (= (assoc plan :draws (:draws study) :baseline (:reference-budget scenario))
           (campaign/evidence study args)))
    (is (nil? (campaign/evidence study (assoc args :study-id "stale"))))))
