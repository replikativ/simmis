(ns is.simm.desktop.period
  "Calendar coordinates describe intervals. A source link always names a
   particular message or revision, independently of its position in time."
  (:require [clojure.string :as str]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.room-journal :as journal])
  (:import [java.time DayOfWeek LocalDate ZoneOffset DateTimeException Instant OffsetDateTime]))

(defn- millis [^LocalDate d]
  (.toEpochMilli (.toInstant (.atStartOfDay d ZoneOffset/UTC))))

(defn coordinates [{:keys [date level] :or {level "day"}}]
  (try
    (let [selected (if date (LocalDate/parse date) (LocalDate/now ZoneOffset/UTC))
          start (case level
                  "year" (.withDayOfYear selected 1)
                  "month" (.withDayOfMonth selected 1)
                  "week" (.with selected DayOfWeek/MONDAY)
                  "day" selected)
          move (fn [n] (case level
                         "year" (.plusYears start n)
                         "month" (.plusMonths start n)
                         "week" (.plusWeeks start n)
                         "day" (.plusDays start n)))
          end (move 1)]
      (when-not (<= 1 (.getYear selected) 9999)
        (throw (DateTimeException. "Unsupported year")))
      {:date (str selected) :level level :zone "UTC"
       :from (millis start) :until (millis (if (> (.getYear end) 9999) (LocalDate/of 10000 1 1) end))
       :previous (when (pos? (.getYear (move -1))) (str (move -1)))
       :next (when (< (.getYear end) 10000) (str end))})
    (catch DateTimeException _
      (throw (ex-info "Invalid calendar date" {:reason :invalid})))))

(defn- endpoint [s]
  (try
    (let [t (OffsetDateTime/parse s)]
      (when-not (and (<= 1 (.getYear t) 9999) (zero? (.getNano t)))
        (throw (DateTimeException. "Expected a timestamp to whole seconds")))
      (.toEpochMilli (.toInstant t)))
    (catch DateTimeException _
      (throw (ex-info "Invalid calendar timestamp" {:reason :invalid})))))

(defn calendar-gaps
  "Complement of a complete team projection. Only times leave the room reader."
  [{:keys [from until minutes]} read-events fresh?]
  (let [start (endpoint from) end (endpoint until)
        stamp #(str (Instant/ofEpochMilli %))]
    (when-not (<= 1 (- end start) 86400000)
      (throw (ex-info "Invalid calendar interval" {:reason :invalid})))
    (let [{:keys [observed partial? unavailable? events] :as schedule}
          (read-events {:from start :until end})]
      (if (or (not observed) unavailable? partial? (nil? events))
        {:status :unknown}
        (let [gap (fn [out a b]
                    (if (>= (- b a) (* minutes 60000))
                      (conj out [(stamp a) (stamp b)]) out))
              gaps (loop [cursor start pending (seq (sort-by :from events)) out []]
                     (if-let [{:keys [from until]} (first pending)]
                       (recur (max cursor until) (next pending) (gap out cursor (min end from)))
                       (gap out cursor end)))]
          (if (fresh? schedule)
            {:status :complete :observed (stamp observed) :gaps gaps}
            {:status :unknown}))))))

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
            monday (when (= level "week") (.with selected DayOfWeek/MONDAY))
            n (case level "year" 12 "month" (.lengthOfMonth selected) "week" 7 "day" 0)
            child (fn [i]
                    (case level
                      "year" (.withMonth (.withDayOfMonth selected 1) i)
                      "week" (.plusDays monday (dec i))
                      "month" (.withDayOfMonth selected i)))]
        {:revision revision
         :page (when-not monday (at (case level "year" year "month" month "day" day)))
         :children (into [] (keep (fn [i]
                                    (let [d (child i)
                                          index (if (= level "year") 1 0)]
                                      (when (<= (.getYear d) 9999)
                                        (when-let [page (at (nth (journal/paths room (millis d)) index))]
                                          (assoc page :date (str d)))))))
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
