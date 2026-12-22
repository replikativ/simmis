(ns is.simm.desktop.review.ancestry-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.review.ancestry :as ancestry]))

(defn- commit [id & parents] {:revision id :parents (vec parents)})

(deftest unequal-branches-rejoin-once
  (let [page [(commit "tip" "left" "right") (commit "left" "base")
              (commit "right" "older") (commit "base") (commit "older" "base")]
        {:keys [rows width]} (ancestry/graph page)]
    (is (= 2 width))
    (is (= ["tip" "left" "right" "older" "base"] (mapv (comp :revision :commit) rows)))
    (is (= [0 0 1 1 0] (mapv :at rows)))
    (is (= [[0 0] [0 1]] (:edges (first rows))))
    (is (= [[1 0] [0 0]] (:edges (nth rows 3))))
    (is (empty? (:edges (last rows))))))

(deftest bounded-and-invalid-pages
  (let [cut (commit "tip" "outside")
        row (first (:rows (ancestry/graph [cut])))]
    (is (= ["outside"] (:outside row)))
    (is (empty? (:edges row)))
    (is (= 1 (:width (ancestry/graph [(assoc cut :changes [{:basis "fork"}])]))))
    (is (nil? (ancestry/graph [cut cut])))
    (is (nil? (ancestry/graph [(commit "a" "b") (commit "b" "a")])))))

(deftest fold-only-plain-interiors
  (let [commits (mapv #(cond-> (commit % (inc %)) (= 25 %) (assoc :changes [:published])) (range 51))
        groups (ancestry/groups (ancestry/graph commits) {12 [:proposal]})]
    (is (= commits (mapv :commit (mapcat identity groups))))
    (is (= [1 11 1 12 1 24 1] (mapv count groups))))
  (let [fan (mapv #(commit % (* 2 %) (inc (* 2 %))) (range 1 101))
        graph (ancestry/graph fan)]
    (is (= 50 (:width graph)))
    (is (every? #(= 1 (count %)) (ancestry/groups graph {})))))

(deftest timeline-keeps-publication-distinct-from-submission
  (let [data {:latest "head"
              :history [{:revision "head" :time 10} {:revision "a" :time 1} {:revision "z" :time 10}]
              :forks [{:review "open"} {:review "stale" :stale? true}
                      {:review "gone" :decision :rejected} {:review "ok" :decision :approved}]}
        {:keys [items selected position pending rejected adopted]} (ancestry/timeline data nil)]
    (is (= ["a" "head" "z"] (mapv :revision items)))
    (is (= "head" (:revision selected)))
    (is (= 1 position))
    (is (= ["open" "stale"] (mapv :review pending)))
    (is (= ["gone"] (mapv :review rejected)))
    (is (= ["ok"] (mapv :review adopted)))
    (is (= "a" (get-in (ancestry/timeline data "a") [:selected :revision])))
    (is (nil? (:selected (ancestry/timeline data "unknown"))))
    (is (nil? (:selected (ancestry/timeline {} nil))))))
