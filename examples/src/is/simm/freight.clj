(ns is.simm.freight
  "A finite reference study. Run from examples/. Only the rules run in SCI.
   This host program never opens a business book or sends an agent request."
  (:require [clojure.java.basis :as basis]
            [clojure.java.io :as io]
            [hasch.core :as hasch]
            [is.simm.desktop.worlds :as worlds]
            [is.simm.simulation.dynamics :as dyn]
            [is.simm.simulation.evaluation :as evaluation]
            [is.simm.simulation.result :as result]
            [org.replikativ.foerster.core :as f]
            [org.replikativ.foerster.dist :as dist]
            [org.replikativ.foerster.measure :as measure]
            [org.replikativ.foerster.weights :as weights]
            [org.replikativ.spindel.core :as sp]))

(def training {:source :synthetic/receiving :days {1 true 2 false 3 true}})

(defn- check-days! [{:keys [source days]}]
  (when-not (and (keyword? source) (map? days) (seq days)
                 (every? pos-int? (keys days)) (every? boolean? (vals days)))
    (throw (ex-info "Expected a source and one overflow flag per day" {}))))

(defn- receipt [record] (assoc record :id (hasch/uuid record)))

(defn- outcomes [text]
  ;; Arrival order is the only random choice. Force each branch once through
  ;; the same interpreter as the playtest. Both resolutions see that order.
  (let [runs (mapv (fn [order]
                     (let [inputs [{:at 0 :value {:type "arrival" :value order}}]]
                       (assoc (worlds/verified-sample text 14 1 inputs) :inputs inputs)))
                   ["before" "after"])]
    (when-not (and (every? :study runs) (apply = (map :study runs)))
      (throw (ex-info "The two schedules need one repeatable study" {})))
    {:study (:study (first runs)) :runs (mapv #(dissoc % :study) runs)}))

(defn- risk [runs metric p]
  (let [[early late] (map #(get-in % [:metrics metric]) runs)]
    (+ (* p early) (* (- 1.0 p) late))))

(defn- fit [runs days prior]
  ;; Marginalize the two orders before scoring a day's sensor reading.
  ;; The parameter is shared by all days. A day contributes exactly once.
  (let [spec {:inputs [:rate] :initial {:p nil} :derived []
              :schedules [{:every 1 :write :p :reads [:rate] :rule :set-rate}]}
        hits (count (filter true? (vals days)))
        misses (- (count days) hits)
        score (fn [_ {:keys [p]}]
                (let [q (risk runs "event" p)]
                  (+ (* hits (Math/log q)) (* misses (Math/log1p (- q))))))
        program (dyn/model spec {:set-rate identity} (dyn/initial spec) 1
                           {:rate (fn [_ _] (dist/categorical prior))} score)
        world (sp/world)]
    (try
      (sp/with-world world
        (let [post @(f/infer program {:method :enumerate})
              terms (:inference-contract post)
              draws (measure/get-particles post)
              ws (weights/normalize (mapv second draws))]
          {:method :enumerate :contract terms :explanation (result/inference-explanation terms)
           :posterior (into (sorted-map)
                            (map (fn [[draw _] w] [(get-in draw [:result :p]) w]) draws ws))}))
      (finally (sp/release-world! world)))))

(defn- engine []
  (let [libs (:libs (basis/current-basis))]
    {:hz worlds/hz :clojure (clojure-version) :java (System/getProperty "java.version")
     :versions (into {} (for [lib '[org.replikativ/foerster org.replikativ/spindel org.replikativ/sci]]
                          [lib (get-in libs [lib :mvn/version])]))
     :sources (into {} (for [file ["is/simm/desktop/worlds.clj"
                                    "is/simm/presentation.clj"
                                    "is/simm/simulation/presentation.clj"
                                    "is/simm/simulation/dynamics.clj"
                                    "is/simm/simulation/study.clj"
                                    "is/simm/simulation/result.clj"
                                    "is/simm/freight.clj"]]
                         [file (hasch/uuid (slurp (io/resource file)))]))}))

(defn forecast
  "Freeze a one-day predictive distribution from calibration evidence only."
  [{:keys [days] :as evidence}]
  (check-days! evidence)
  (let [path "worlds/freight.model.clj"
        text (slurp path)
        {:keys [study runs]} (outcomes text)
        prior [[0.25 0.5] [0.75 0.5]]
        fit (fit runs days prior)
        p (reduce-kv (fn [s rate weight] (+ s (* rate weight))) 0.0 (:posterior fit))]
    (receipt
     {:question :vancouver/next-day-overflow
      :basis {:rules {:path path :id (hasch/uuid text)}
              :engine (engine)
              :trial {:seed 14 :seconds 1 :runs runs :count (count runs)}
              :calibration (receipt evidence)}
      :study study
      :assumptions {:arrival-before-dispatch {:unit :probability :prior prior}
                    :observation :exact-event-overflow :days :conditionally-independent}
      :inference fit
      :probability {:daily (risk runs "daily" p) :event (risk runs "event" p)}
      :expected-difference {:missed (risk runs "missed" p)}
      :expected-extra-positions (risk runs "extra" p)})))

(defn plan
  "Use the same marginal forecast on each of the next two days."
  [{:keys [id probability basis] :as prediction}]
  (when-not (= id (hasch/uuid (dissoc prediction :id)))
    (throw (ex-info "Expected the recorded forecast" {})))
  (let [fit (:calibration basis)
        through (apply max (keys (:days fit)))]
    (evaluation/freeze
     {:question "Will receiving overflow?" :unit "probability" :loss :brier
      :result-id (str id) :calibration-id (str (:id fit)) :through through
      :source (subs (str (:source fit)) 1) :models ["daily" "event"]
      :cases (mapv (fn [day] [day "overflow" (mapv probability [:daily :event])])
                   [(inc through) (+ through 2)])})))

(defn observations [{:keys [source days] :as evidence}]
  (check-days! evidence)
  {:source (subs (str source) 1) :revision (str (hasch/uuid evidence))
   :observations (mapv (fn [[day hit]] [day "overflow" hit]) days)})

(defn evaluate [prediction evidence]
  (let [score (evaluation/score (plan prediction) (observations evidence))]
    (receipt {:forecast (:id prediction) :observations (receipt evidence)
              :comparison (:id score)
              :mean-brier (update-keys (:mean score) keyword)})))
