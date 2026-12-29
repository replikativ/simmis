(ns is.simm.simulation.evaluation
  "Paired, equally weighted forecast errors. Periods are ordered integer
   indices in the source. Only the host supplies the observations."
  (:require [clojure.string :as str]
            [hasch.core :as hasch]))

(defn- require! [ok message]
  (when-not ok (throw (ex-info message {}))))

(defn- label? [s]
  (and (string? s) (not (str/blank? s))
       (re-matches #"[\p{L}\p{N}][\p{L}\p{N} /_.:+?-]{0,199}" s)))

(defn- finite? [x] (and (number? x) (Double/isFinite (double x))))
(defn- receipt [data] (assoc data :id (hasch/uuid data)))

(defn- index-rows [rows]
  (require! (and (vector? rows) (seq rows)
                 (every? (fn [row] (and (vector? row) (= 3 (count row))
                                        (pos-int? (first row)) (label? (second row)))) rows))
            "Expected rows of period, series and value")
  (let [idx (into (sorted-map) (map (fn [[t s v]] [[t s] v])) rows)]
    (require! (= (count idx) (count rows)) "Duplicate period and series")
    idx))

(defn freeze
  "Name a completed result, its calibration, the test and every prediction
   before requesting evidence. Columns follow the models vector."
  [{:keys [question result-id calibration-id through source unit loss models cases]}]
  (require! (and (every? label? [question result-id calibration-id source unit])
                 (pos-int? through) (#{:mae :brier} loss)
                 (vector? models) (seq models) (every? label? models) (apply distinct? models))
            "Expected a named forecast, source, calibration cutoff, models and loss")
  (let [rows (index-rows cases)]
    (doseq [[[period _] ps] rows]
      (require! (and (> period through) (vector? ps) (= (count models) (count ps))
                     (every? #(and (finite? %) (or (= :mae loss) (<= 0 % 1))) ps))
                "Expected one valid prediction per model after calibration"))
    (receipt {:question question :result-id result-id :calibration-id calibration-id
              :through through :source source :unit unit :loss loss :models models
              :cases (mapv (fn [[k ps]] (conj k (mapv double ps))) rows)})))

(defn- error [loss p y]
  (let [e (case loss
            :mae (abs (- p (double y)))
            :brier (let [d (- p (if y 1.0 0.0))] (* d d)))]
    (require! (finite? e) "Loss overflow")
    e))

(defn score
  "Retrospective scoring is also possible. A score alone confers no review."
  [forecast {:keys [source revision observations]}]
  (let [{:keys [id cases loss models] :as frozen} (freeze forecast)
        observed (index-rows observations)]
    (require! (= frozen forecast) "The recorded forecast changed")
    (require! (and (= source (:source frozen)) (label? revision)
                   (= (keys observed) (map #(subvec % 0 2) cases))
                   (every? (if (= :brier loss) boolean? finite?) (vals observed)))
              "Expected the exact forecast cases, source, evidence revision and outcome type")
    (let [rows (mapv (fn [[t s ps] y]
                       [t s ps y (mapv #(error loss % y) ps)]) cases (vals observed))
          means (mapv #(/ % (count rows)) (reduce #(mapv + %1 %2) (map last rows)))]
      (require! (every? finite? means) "Mean loss overflow")
      (receipt {:forecast id :source source :revision revision :loss loss :models models
                :rows rows :mean (zipmap models means)}))))

(defn- table [header rows]
  (let [line #(str "| " (str/join " | " %) " |\n")]
    (str (line header) (line (repeat (count header) "---")) (apply str (map line rows)))))

(defn forecast-page [forecast]
  (let [{:keys [question id result-id calibration-id source through models loss unit cases]
         :as frozen} (freeze forecast)]
    (require! (= frozen forecast) "The recorded forecast changed")
    (str "# " question "\n\nForecast `" id "` from result `" result-id "`.\n\n"
         "Calibration `" calibration-id "` through period " through ". "
         "Compare with " source " in " unit ". "
         "Give every row equal weight using " (name loss) ".\n\n"
         (table (into ["Period" "Series"] models)
                (map (fn [[t s ps]] (into [t s] ps)) cases)))))

(defn review-page
  "Include all comparisons, even where a simpler forecast did better."
  [{:keys [forecast source revision id loss models rows mean]}]
  (str "# Forecast comparison\n\nForecast `" forecast "` against " source
       " at `" revision "`. Comparison `" id "`.\n\n"
       (count rows) " equally weighted cases. Lower loss is better. "
       "Review covers only these cases and does not establish future accuracy.\n\n"
       (table ["Model" (case loss :mae "Mean absolute error" :brier "Brier score")]
              (map #(vector % (mean %)) models))
       "\n" (table ["Period" "Series" "Model" "Forecast" "Observed" "Loss"]
                   (for [[t s ps y errors] rows i (range (count models))]
                     [t s (models i) (ps i) y (errors i)]))))
