(ns is.simm.shop.regression
  "Replay retained simulator sources in discarded Dvergr Runs. No authors or model grants."
  (:require [hasch.core :as hasch]
            [is.simm.shop.autonomous :as auto]
            [is.simm.shop.company :as company]
            [is.simm.shop.forecast :as fc]
            [dvergr.agent.experiment.comparison :as evaluation]))

(def seeds [17 97 193])
(def regimes [:rising :quiet])
(def scenarios [:stress :challenge])

(defn- forecasts []
  (let [{:keys [history quiet]} company/fixture]
    (for [[regime rows] [[:rising history] [:quiet (into (subvec history 0 4) quiet)]]
          seed seeds]
      [[regime seed] {:input (auto/task (subvec rows 0 5) seed 128)
                      :observed (mapv second (subvec rows 5))}])))

(defn- identity-of [study]
  (auto/changes study)
  (let [builder (:builder study)]
    {:code (hasch/uuid (:source builder)) :attempt (:attempt (auto/selected builder))}))

(defn- mean [values] (/ (reduce + 0.0 values) (count values)))

(defn- replay [room cases study]
  (let [source (get-in study [:builder :source])]
    (into {}
          (for [[key {:keys [input observed]}] cases
                :let [{:keys [run forecast score]} (auto/replay! room source input observed)]]
            [key (if observed
                   {:run run :crps (mean (map :crps (:weeks forecast)))}
                   (assoc (select-keys score [:within :cost]) :run run))]))))

(defn replay!
  "Generate shared external demand once. Observations never enter the SCI input."
  [room original candidate]
  (let [left (identity-of original)
        right (identity-of candidate)
        demands (auto/confirmation-inputs room)
        cases (into (vec (forecasts)) (for [key scenarios] [key {:input (get demands key)}]))
        arm (fn [study id]
              {:candidate id :basis (hasch/uuid cases)
               :dataset {:id :juniper :split :regression}
               :conditions {:seeds seeds :verifier 1 :demand-run (:demand-run demands)}
               :arms {:simulator (replay room cases study)}})]
    {:original (arm original left) :candidate (arm candidate right)}))

(defn- valid-score? [v]
  (and (number? v) (Double/isFinite (double v)) (not (neg? v))))

(defn- check-arm! [study arm]
  (when-not (and (= (identity-of study) (:candidate arm))
                 (uuid? (get-in arm [:candidate :attempt]))
                 (uuid? (:basis arm))
                 (= {:id :juniper :split :regression} (:dataset arm))
                 (= seeds (get-in arm [:conditions :seeds]))
                 (= 1 (get-in arm [:conditions :verifier]))
                 (uuid? (get-in arm [:conditions :demand-run])))
    (throw (ex-info "Regression evidence does not match the study or evaluation plan" {}))))

(defn- metric [case-id k before after]
  {:case case-id :metric k :before before :after after
   :change (cond (= before after) :unchanged
                 ((if (= k :within) < >) after before) :regression
                 :else :improvement)})

(defn report
  "Recompute the recommendation from complete, paired evidence. Never adopt."
  [baseline candidate {left :original right :candidate}]
  (check-arm! baseline left)
  (check-arm! candidate right)
  (let [pairs (evaluation/paired-cases left :simulator right :simulator)
        cases (into {} (map (juxt :key identity)) pairs)
        runs (for [pair pairs side [:before :after]] (get-in pair [side :run]))
        keys* (concat (map first (forecasts)) scenarios)]
    (when-not (and (= (set keys*) (set (keys cases)))
                   (every? uuid? runs) (apply distinct? runs)
                   (every? (fn [[k row]]
                             (every? (fn [{:keys [crps cost within]}]
                                       (if (vector? k)
                                         (valid-score? crps)
                                         (and (nat-int? within) (<= within (if (= k :stress) 128 4))
                                              (valid-score? cost))))
                                     [(:before row) (:after row)]))
                           cases))
      (throw (ex-info "Incomplete or invalid regression cases" {})))
    (let [avg (fn [regime side] (mean (map #(get-in cases [[regime %] side :crps]) seeds)))
          rows (into (mapv #(metric % :crps (avg % :before) (avg % :after)) regimes)
                     (for [k scenarios field [:within :cost]]
                       (metric k field (get-in cases [k :before field]) (get-in cases [k :after field]))))]
      {:recommendation (if (some #(= :regression (:change %)) rows) :retain :review)
       :rows rows :seeds seeds :basis (:basis left)
       :runs (mapv #(select-keys (get cases %) [:key :before :after]) keys*)})))

(defn assess!
  "Offline entry point. Retain evidence for inspection even when the repair loses."
  [room original candidate]
  (let [evidence (replay! room original candidate)]
    {:evidence evidence :report (report original candidate evidence)}))
