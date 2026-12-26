(ns is.simm.desktop.view.entered-test
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.view.entered :as entered]))

(defn- tree [value] ["div" {} ["text" ["ui/field" {:value value :on-change {:handler "a"}} []]]])
(defn- entry [value n at] {"a" {:entered (str value) :value value :n n :at at}})
(defn- kept [entries value seen now] (get-in (entered/settle entries (tree value) seen now) ["a" :entered]))

(deftest entries-wait-for-an-answer
  (testing "before the code has seen it, whatever it shows"
    (is (= "Nor" (kept (entry "Nor" 3 0) "N" 2 5000))))
  (testing "a value that comes back from the server later"
    (is (= "5" (kept (entry 5 3 0) 4 3 400)))
    (is (nil? (kept (entry 5 3 0) 4 3 1000)) "or never does"))
  (testing "the way it was written stays"
    (is (= "1.50" (kept {"a" {:entered "1.50" :value 1.5 :n 1 :at 0}} 1.5 1 90000))))
  (testing "a form that is cleared after saving is empty at once"
    (is (nil? (kept (entered/settle (entry "Nor" 3 0) (tree "Nor") 3 10) "" 4 20)))))
