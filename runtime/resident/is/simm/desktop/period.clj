(ns is.simm.desktop.period
  "Calendar coordinates describe intervals. A source link always names a
   particular message or revision, independently of its position in time."
  (:require [clojure.string :as str]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.room-journal :as journal])
  (:import [java.time LocalDate ZoneOffset DateTimeException]))

(defn- millis [^LocalDate d]
  (.toEpochMilli (.toInstant (.atStartOfDay d ZoneOffset/UTC))))

(defn coordinates [{:keys [date level] :or {level "day"}}]
  (try
    (let [selected (if date (LocalDate/parse date) (LocalDate/now ZoneOffset/UTC))
          start (case level
                  "year" (.withDayOfYear selected 1)
                  "month" (.withDayOfMonth selected 1)
                  "day" selected)
          move (fn [n] (case level
                         "year" (.plusYears start n)
                         "month" (.plusMonths start n)
                         "day" (.plusDays start n)))]
      (when-not (<= 1 (.getYear selected) 9999)
        (throw (DateTimeException. "Unsupported year")))
      {:date (str selected) :level level :zone "UTC"
       :from (millis start) :until (millis (move 1))
       :previous (when (pos? (.getYear (move -1))) (str (move -1)))
       :next (when (< (.getYear (move 1)) 10000) (str (move 1)))})
    (catch DateTimeException _
      (throw (ex-info "Invalid calendar date" {:reason :invalid})))))

(defn- entry [snapshot db revision path]
  (when-let [{:keys [size]} (files/revision-entry db path)]
    (cond-> {:path path}
      (and (number? size) (<= size 65536))
      (assoc :excerpt (-> (files/source snapshot path revision)
                          (str/replace #"(?m)^# +.*$" "")
                          (str/replace #"\s+" " ") str/trim
                          (as-> ^String s (subs s 0 (.offsetByCodePoints s 0 (min 240 (.codePointCount s 0 (count s)))))))))))

(defn journal-view
  "Read the published path and a bounded set of children at one Geschichte
   revision. Missing pages are not evidence of an empty conversation."
  [conn room {:keys [level date from]}]
  (let [snapshot (atom @conn)
        revision (files/head snapshot)]
    (when-not (= "empty" revision)
      (let [db (files/revision-db snapshot revision)
            at (partial entry snapshot db revision)
            [day month year] (journal/paths room from)
            selected (LocalDate/parse date)
            n (case level "year" 12 "month" (.lengthOfMonth selected) "day" 0)
            child (fn [i]
                    (if (= level "year")
                      (.withMonth (.withDayOfMonth selected 1) i)
                      (.withDayOfMonth selected i)))]
        {:revision revision
         :page (at (case level "year" year "month" month "day" day))
         :children (into [] (keep (fn [i]
                                    (let [d (child i)
                                          path (nth (journal/paths room (millis d)) (if (= level "year") 1 0))]
                                      (when-let [page (at path)] (assoc page :date (str d))))))
                         (range 1 (inc n)))}))))

(defn planned
  "Only the next check known to the runtime. No extrapolation of recurrences."
  [{:keys [from until]} activities]
  (->> activities
       (keep (fn [{:keys [plan progress fault?]}]
               (let [{:keys [next-fire id state kind]} plan]
                 (when (and (= state :enabled) (not fault?)
                            (contains? #{nil :waiting :caught-up} progress)
                            (pos-int? next-fire) (<= from next-fire) (< next-fire until))
                   {:id id :time next-fire
                    :label (if (= :wiki kind) "Wiki maintenance" (or (get-in plan [:spec :title]) "Room automation"))}))))
       (sort-by :time) vec))
