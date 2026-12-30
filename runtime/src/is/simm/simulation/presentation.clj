(ns is.simm.simulation.presentation
  "Optional display hints for the public metrics of one model."
  (:require [clojure.string :as str]))

(defn- check [ok message]
  (when-not ok (throw (ex-info (str "simmis-interface " message) {:type ::invalid}))))

(defn- short-text? [s]
  (and (string? s) (<= (count s) 80) (not (str/blank? s))))

(defn- field [k]
  (check (or (short-text? k) (and (simple-keyword? k) (short-text? (name k))))
         "needs short metric names as strings or simple keywords")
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

(defn validate [{:keys [metrics] :as spec}]
  (check (and (map? spec) (every? #{:metrics :summary :compare} (keys spec))
              (map? metrics) (<= 1 (count metrics) 32))
         "needs 1 to 32 entries in :metrics and optionally :summary and :compare")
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
    (cond-> {:metrics fields}
      (contains? spec :summary) (assoc :summary (selection :summary 1 4))
      (contains? spec :compare)
      (assoc :compare
             (let [ids (selection :compare 2 2)
                   [a b] (map fields ids)]
               (check (and (:unit a) (= (:unit a) (:unit b))) ":compare needs two measures with the same unit")
               ids)))))
