(ns is.simm.desktop.layout-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.layout :as layout]))

(deftest saved-preferences-are-projected-before-use
  (doseq [bad [nil 42 {} {:tabs "intake"} {:tabs [:unknown]}]]
    (is (= (layout/initial) (layout/restore bad))))
  (is (= {:tabs [:history :intake] :active :history :pins #{:history}
          :width 75 :theme :system :split? false}
         (layout/restore {:tabs [:history :history :unknown :intake]
                          :active :gone :pins #{:history :gone}
                          :width 94 :split? "true" :theme :gone
                          :draft "do not store" :actor "old"}))))

(deftest split-join-and-restore
  (let [split (reduce layout/step (layout/initial)
                      [[:split] [:open :history] [:pin :intake] [:theme] [:width 34]])
        swapped (layout/step split [:swap])
        joined (layout/step swapped [:split])]
    (is (= [:intake :history] (:tabs split)))
    (is (= [:history :intake] (:tabs swapped)))
    (is (= :light (:theme swapped)))
    (is (= 34 (:width swapped)))
    (is (= :history (layout/focused joined)))
    (is (false? (:split? joined)))
    (is (= swapped (layout/step joined [:split])))
    (is (= swapped (layout/restore (edn/read-string (pr-str swapped)))))
    (is (= split (layout/step split [:close :intake])))
    (is (= [:history] (:tabs (reduce layout/step split [[:pin :intake] [:close :intake]]))))
    (let [closed (layout/step split [:close :history])]
      (is (= :intake (layout/focused closed)))
      (is (false? (:split? closed))))))

(deftest navigation-is-idempotent-and-does-not-change-pins
  (let [start (layout/initial)
        pinned (layout/step start [:pin :intake])
        other (layout/from-url pinned "history")]
    (is (= start (layout/step start [:close :intake])))
    (is (= "?workspace=history" (layout/href other)))
    (is (= #{:intake} (:pins other)))
    (is (= other (layout/from-url other "history")))
    (is (= :intake (layout/focused (layout/from-url other "intake"))))
    (doseq [bad [nil "" "admin"]]
      (is (= other (layout/from-url other bad))))
    (is (= pinned (layout/step other [:close :history])))))

(deftest split-keeps-new-focus-visible
  (let [layout (reduce layout/step (layout/initial)
                       [[:split] [:pin :history] [:open :room] [:open :memory] [:swap]])]
    (is (= [:memory :intake :room :history] (:tabs layout)))
    (is (= layout (layout/restore layout)))
    (is (= [:memory :history] (take 2 (:tabs (layout/from-url layout "history")))))
    (is (= #{:history} (:pins layout)))))
