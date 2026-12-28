(ns is.simm.desktop.kondo-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.kondo :as kondo]
            [is.simm.desktop.meaning :as meaning]))

(defn- version [source]
  (let [files {"src/shop.clj" "(ns shop) (defn total [n] (inc n))"
               "src/report.clj" (str "(ns report (:require [shop] [simmis.office :as office]))\n" source)}]
    {:files files :read #(some-> ^String (get files %) (.getBytes "UTF-8"))}))

(deftest cross-file-and-sandbox-errors
  (let [before (version "(shop/total)")
        after (version "(office/macros [])\n(shop/total)\n(office/macors [])\n(office/macros)\n(shop/total)")
        errors (kondo/find-new before after)]
    (is (= [[4 :unresolved-var] [5 :invalid-arity] [6 :invalid-arity]]
           (mapv (juxt :line :type) errors)))
    (is (= (map #(dissoc % :type) errors) (filter #(= :clj-kondo (:check %)) (:rows (meaning/findings [before after])))))))
