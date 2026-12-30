(ns is.simm.simulation.presentation
  "Optional descriptions of the public measures and inputs of one model."
  (:require [clojure.string :as str]
            [is.simm.presentation :as ui]))

(defn- check [ok message]
  (when-not ok (throw (ex-info (str "simmis-interface " message) {:type ::invalid}))))

(defn- short-text? [s]
  (and (string? s) (<= (count s) 80) (not (str/blank? s))))

(defn- field [k]
  (check (or (short-text? k) (and (simple-keyword? k) (short-text? (name k))))
         "needs short names as strings or simple keywords")
  (name k))

(defn- descriptor [[k hints]]
  (let [id (field k)]
    (check (and (map? hints) (every? #{:label :unit :group :decimals :format} (keys hints))
                (every? short-text? (vals (select-keys hints [:label :unit :group])))
                (or (not (contains? hints :decimals))
                    (and (nat-int? (:decimals hints)) (<= (:decimals hints) 8)))
                (or (not (contains? hints :format))
                    (and (= :boolean (:format hints))
                         (not-any? #(contains? hints %) [:unit :decimals]))))
           (str "for " id " takes short :label and :group, with :unit and :decimals (0–8) or :format :boolean"))
    [id hints]))

(defn- safe-integer? [v]
  (and (integer? v) (<= -9007199254740991 v 9007199254740991)))

(defn- input [{:keys [id type label min max choices] :as field-spec}]
  (let [id (field id)
        numeric? (#{:integer :decimal} type)
        bound? (if (= type :integer) safe-integer? #(or (safe-integer? %) (and (double? %) (Double/isFinite %))))]
    (check (and (map? field-spec) (short-text? label)
                (every? (cond-> #{:id :type :label}
                          numeric? (conj :min :max)
                          (= type :choice) (conj :choices)) (keys field-spec))
                (cond
                  numeric? (and (bound? min) (bound? max) (< min max))
                  (= type :choice) (and (vector? choices) (<= 2 (count choices) 32)
                                        (apply distinct? choices)
                                        (or (every? safe-integer? choices) (every? short-text? choices)))
                  :else (= type :boolean)))
           (str "input " id " needs a label and :integer or :decimal with :min < :max, "
                ":choice with 2–32 distinct strings or integers, or :boolean"))
    (merge (ui/field id label (name type) true) (select-keys field-spec [:min :max :choices]))))

(defn validate [{:keys [metrics inputs] :as spec}]
  (check (and (map? spec) (every? #{:metrics :summary :compare :inputs} (keys spec))
              (or (contains? spec :metrics) (contains? spec :inputs))
              (or (not (contains? spec :metrics)) (and (map? metrics) (<= 1 (count metrics) 32))))
         "needs :inputs or 1 to 32 entries in :metrics and optionally :summary and :compare")
  (let [fields (into (sorted-map) (map descriptor) metrics)
        selection (fn [k low high]
                    (let [xs (get spec k)]
                      (check (and (vector? xs) (<= low (count xs) high))
                             (str k " needs a vector of " low " to " high " metric names"))
                      (let [ids (mapv field xs)]
                        (check (and (apply distinct? ids) (every? fields ids))
                               (str k " needs distinct keys declared in :metrics"))
                        ids)))]
    (check (= (count metrics) (count fields)) "needs distinct metric names")
    (cond-> {}
      metrics (assoc :metrics fields)
      (contains? spec :inputs)
      (assoc :inputs
             (do (check (and (vector? inputs) (<= 1 (count inputs) 16))
                        ":inputs needs a vector of 1 to 16 fields")
                 (let [xs (mapv input inputs)]
                   (check (apply distinct? (map :id xs)) "needs distinct input names")
                   xs)))
      (contains? spec :summary) (assoc :summary (selection :summary 1 4))
      (contains? spec :compare)
      (assoc :compare
             (let [ids (selection :compare 2 2)
                   [a b] (map fields ids)]
               (check (and (:unit a) (= (:unit a) (:unit b))) ":compare needs two measures with the same unit")
               ids)))))
