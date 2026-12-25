(ns is.simm.desktop.sheet-simulate-test
  "Uncertain numbers in a workbook: the sheet that lists them, the runs, and that it all survives the file."
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.grid :as grid]
            [is.simm.sheet.book :as b]
            [is.simm.sheet.session :as s]
            [is.simm.sheet.simulate :as sim]
            [rechentafel.address :as addr]
            [rechentafel.cell :as c]))

(defn- id [sheet ref] (let [{:keys [row col]} (addr/parse-a1 ref)] (c/pack sheet row col)))
(def ^:private raw
  (delay (grid/edit (grid/create ["Assumptions" "Cash plan"])
                    [{:sheet "Assumptions" :cell "A1" :text "Projects"} {:sheet "Assumptions" :cell "B1" :number 2}
                     {:sheet "Assumptions" :cell "A2" :text "Price"} {:sheet "Assumptions" :cell "B2" :number 9800 :style {:format "#,##0"}}
                     {:sheet "Assumptions" :cell "A3" :text "Costs"} {:sheet "Assumptions" :cell "B3" :number 18000}
                     {:sheet "Cash plan" :cell "A1" :text "Left over"} {:sheet "Cash plan" :cell "B1" :formula "=Assumptions!B1*Assumptions!B2-Assumptions!B3"}])))
(defn- open [raw] (:now (s/start (grid/describe raw) "r1")))
(defn- listed [] (-> (open @raw) (sim/mark (id 0 "B1") :uncertain) (sim/mark (id 0 "B2") :uncertain) (sim/mark (id 1 "B1") :result)))

(deftest listing-what-is-uncertain
  (let [book (listed) lines (sim/plan book)]
    (is (= [[:uncertain "Projects" 2.0 1.0 3.0 nil] [:uncertain "Price" 9800.0 7840.0 11760.0 nil] [:result "Left over" 1600.0 nil nil nil]]
           (map (fn [{:keys [kind what plan low high problem]}] [kind what plan (some-> low double) (some-> high double) problem]) lines)))
    (is (= "9,800" (b/shown book (c/pack 2 2 2))) "the plan is shown as in its own cell")
    (testing "what cannot be listed"
      (is (thrown-with-msg? Exception #"already listed" (sim/mark book (id 0 "B1") :uncertain)))
      (is (thrown-with-msg? Exception #"has a formula" (sim/mark book (id 1 "B1") :uncertain)))
      (is (thrown-with-msg? Exception #"with a number" (sim/mark book (id 0 "A1") :result))))
    (testing "a range has to hold the plan"
      (is (= "The plan must be between the lowest and highest value." (:problem (first (sim/plan (sim/bound book 1 :low "2.5"))))))
      (is (nil? (:problem (first (sim/plan (sim/bound book 1 :low "0")))))))
    (testing "a line follows its cell"
      (is (= (id 0 "B4") (:id (first (sim/plan (b/perform book [{:sheet "Assumptions" :insert "1:3"}])))))))
    (testing "removing a line"
      (is (= ["Price" "Left over"] (map :what (sim/plan (sim/unmark book 1))))))
    (testing "the list is part of the file"
      (let [saved (open (grid/edit @raw (b/edits book)))]
        (is (= (map #(dissoc % :plan) lines) (map #(dissoc % :plan) (sim/plan saved))))))))

(deftest running
  (let [book (listed) lines (sim/plan book) runs (sim/runs book lines 1 0 2000) [{:keys [tenth middle ninetieth below causes bins from to] :as result}] (sim/report lines runs)]
    (is (= 1 (count (sim/report lines runs))))
    (is (every? (fn [{[projects price] :in [left] :out}] (and (#{1.0 2.0 3.0} projects) (<= 7840 price 11760) (< (abs (- left (- (* projects price) 18000))) 1e-6))) runs) "every run is the plan with other numbers")
    (is (= runs (into (sim/runs book lines 1 0 700) (sim/runs book lines 1 700 2000))) "runs do not depend on how they are split")
    (is (not= runs (sim/runs book lines 2 0 2000)))
    (is (= 2000 (reduce + bins)))
    (is (<= from tenth middle ninetieth to))
    (is (< 0.1 below 0.6))
    (is (= ["Projects" "Price"] (map :what causes)) "what it depends on most comes first")
    (is (= 1600.0 (double (:v (b/value book (id 1 "B1"))))) "the plan itself stays")
    (testing "the shape of the draws"
      (let [prices (map (comp second :in) runs) mean (/ (reduce + prices) 2000)] (is (< 9700 mean 9900)) (is (< 0.45 (/ (count (filter #(< % 9800) prices)) 2000) 0.55))))
    (testing "keeping the result"
      (let [kept (sim/keep-results book [result]) saved (open (grid/edit @raw (b/edits kept)))]
        (is (= [(b/rounded tenth) (b/rounded middle) (b/rounded ninetieth) (b/rounded below)] (map #(double (:v (b/value saved (c/pack 2 3 %)))) [3 4 5 6])))
        (is (= lines (map #(assoc %1 :low (:low %2) :high (:high %2)) (sim/plan kept) lines)) "and the lines stay usable")))))

(deftest for-assistants
  (let [options {:uncertain [{:sheet "Assumptions" :cell "B1" :low 1 :high 3} {:sheet "Assumptions" :cell "B2" :low 7840 :high 11760}] :results [{:sheet "Cash plan" :cell "B1"}] :runs 2000}
        [{:keys [result plan tenth middle ninetieth below-zero depends-on]} :as results] (grid/simulate @raw options)
        by-hand (let [book (listed) lines (sim/plan book)] (first (sim/report lines (sim/runs book lines 1 0 2000))))]
    (is (= [1 "Left over" 1600.0 ["Projects" "Price"]] [(count results) result plan (map :what depends-on)]))
    (is (= [(:tenth by-hand) (:middle by-hand) (:ninetieth by-hand) (double (:below by-hand))] [tenth middle ninetieth below-zero]) "the same runs as in the editor")
    (testing "the file with the simulation can be run again, with another range"
      (let [saved (grid/with-simulation @raw options)]
        (is (= results (grid/simulate saved {:runs 2000})))
        (is (= 3 (count (sim/plan (open (grid/with-simulation saved options))))) "nothing is listed twice")
        (is (= 0.0 (:below-zero (first (grid/simulate saved {:uncertain [{:sheet "Assumptions" :cell "B1" :low 2 :high 4} {:sheet "Assumptions" :cell "B2" :low 9500 :high 9900}] :runs 500})))))))
    (testing "what cannot be simulated"
      (doseq [[message options] {#"at least one" {:uncertain (:uncertain options)}
                                 #"no sheet named" (assoc-in options [:results 0 :sheet] "Nope")
                                 #"Name one cell" (assoc-in options [:results 0 :cell] "B1:B2")
                                 #"Give numbers" (update-in options [:uncertain 0] dissoc :low)
                                 #"must be between" (assoc-in options [:uncertain 0 :low] 2.5)
                                 #"1 to 20000" (assoc options :runs 1000000)}]
        (is (thrown-with-msg? Exception message (grid/simulate @raw options)))))))

(deftest results-that-are-no-numbers
  (let [book (-> (open @raw) (b/change {(id 1 "B1") {:f "=1/(Assumptions!B1-1)"}}) (sim/mark (id 0 "B1") :uncertain) (sim/mark (id 1 "B1") :result))
        lines (sim/plan book) [{:keys [runs failed]}] (sim/report lines (sim/runs book lines 1 0 300))]
    (is (= 300 (+ runs failed)))
    (is (< 10 failed 150))))
