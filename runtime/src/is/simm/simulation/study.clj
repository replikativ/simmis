(ns is.simm.simulation.study
  "A model's own declarations. Source citations are plain data. Nothing
   here opens a source or supplies authority to use it."
  (:require [clojure.string :as str]))

(defn- check [ok message]
  (when-not ok (throw (ex-info message {:type ::invalid-study}))))

(defn- label? [x]
  (and (string? x) (<= (count x) 160) (not (str/blank? x))))

(defn- field? [x]
  (and (simple-keyword? x) (<= 1 (count (name x)) 80)))

(defn- finite? [n]
  (and (number? n) (Double/isFinite (double n))))

(defn- fields? [x required]
  (and (map? x) (= (count x) (count required)) (every? #(contains? x %) required)))

(defn validate
  "Validate the optional simmis-study definition when loading a model.
   A range describes permitted parameter values, not statistical uncertainty."
  [{:keys [assumptions comparisons] :as study}]
  (check (and (map? study) (<= (count study) 2)
              (every? #{:assumptions :comparisons} (keys study))
              (map? assumptions) (<= 1 (count assumptions) 32))
         "simmis-study needs 1 to 32 named assumptions")
  (doseq [[k a] assumptions]
    (check (field? k) "Use a simple keyword for each assumption")
    (let [{:keys [value range unit source]} a]
      (check (and (fields? a [:value :range :unit :source])
                  (finite? value) (vector? range) (= 2 (count range))
                  (every? finite? range) (<= (first range) value (last range))
                  (label? unit))
             (str k " needs a finite value inside [low high] and a unit"))
      (check (and (fields? source [:kind :id :revision])
                  (#{:synthetic :judgment :published} (:kind source))
                  (label? (:id source)) (label? (:revision source)))
             (str k " needs a source with kind, id and revision"))))
  (when (contains? study :comparisons)
    (check (and (map? comparisons) (<= (count comparisons) 8))
           "Use at most eight named comparisons")
    (doseq [[k pair] comparisons]
      (let [{:keys [coarse fine unit omits]} pair]
        (check (and (fields? pair [:coarse :fine :unit :omits])
                    (every? field? [k coarse fine]) (not= coarse fine)
                    (not-any? #(contains? comparisons %) [coarse fine])
                    (label? unit) (label? omits))
               "A comparison needs two distinct original metrics, a unit and what the coarse model omits"))))
  study)

(defn compare-view
  "Take differences within one view, before a batch averages over seeds."
  [comparisons {:keys [metrics] :as view}]
  ;; A scene may still be waiting for an observation. A batch separately
  ;; requires numeric metrics at its final tick.
  (if (nil? metrics)
    view
    (assoc view :metrics
           (reduce-kv
            (fn [out k {:keys [fine coarse]}]
              (let [x (get metrics fine) y (get metrics coarse)]
                (check (and (finite? x) (finite? y))
                       (str k " needs finite metrics " fine " and " coarse))
                (check (not-any? #(and (or (keyword? %) (string? %)) (= (name k) (name %))) (keys metrics))
                       (str k " would replace an existing metric"))
                (let [difference (- (double x) (double y))]
                  (check (finite? difference) (str k " exceeds the numeric range"))
                  (assoc out k difference))))
            metrics comparisons))))
