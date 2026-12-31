(ns is.simm.desktop.period
  "Calendar coordinates describe intervals. A source link always names a
   particular message or revision, independently of its position in time."
  (:require [clojure.string :as str]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.room-journal :as journal])
  (:import [java.time DayOfWeek LocalDate ZoneOffset DateTimeException Instant OffsetDateTime ZoneId LocalTime]))

(defn- millis [^LocalDate d]
  (.toEpochMilli (.toInstant (.atStartOfDay d ZoneOffset/UTC))))

(def ^:private named-zones (ZoneId/getAvailableZoneIds))

(defn- named-zone [zone]
  (when-not (.contains ^java.util.Set named-zones zone)
    (throw (DateTimeException. "Expected a named time zone")))
  (ZoneId/of zone))

(defn- segments [^ZoneId zone start end]
  ;; Use the same time zone rules for the query and the hour grid. A
  ;; repeated clock hour has two distinct runs of real time.
  (let [rules (.getRules zone)]
    (loop [at start out []]
      (if (< at end)
        (let [t (Instant/ofEpochMilli at)
              change (.nextTransition rules t)
              stop (if change (min end (.toEpochMilli (.getInstant change))) end)]
          (recur stop (conj out [at stop (* 1000 (.getTotalSeconds (.getOffset rules t)))])))
        out))))

(defn coordinates [{:keys [date level zone] :or {level "day" zone "UTC"}}]
  (try
    (let [tz (named-zone zone)
          selected (if date (LocalDate/parse date) (LocalDate/now tz))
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
          end (move 1)
          limit (if (> (.getYear end) 9999) (LocalDate/of 10000 1 1) end)
          midnight (fn [^LocalDate d] (.toEpochMilli (.toInstant (.atStartOfDay d tz))))
          from (midnight start) until (midnight limit)]
      (when-not (<= 1 (.getYear selected) 9999)
        (throw (DateTimeException. "Unsupported year")))
      ;; A whole civil date can be skipped. It still has a journal and
      ;; all-day dates, but its two midnights bound an empty time interval.
      (cond-> {:date (str selected) :level level :zone zone :from from :until until
               :previous (when (pos? (.getYear (move -1))) (str (move -1)))
               :next (when (< (.getYear end) 10000) (str end))}
        (not= "UTC" zone) (assoc :civil-from (millis start) :civil-until (millis limit)
                                 :segments (segments tz from until))))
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

(defn appointment
  "Validate the exact times on the review card. Keep the supplied offsets for
   review, but compare and index by instant."
  [{:keys [title people from until]}]
  (when (or (some #(re-find #"[\p{Cntrl}\p{Cf}\p{Zl}\p{Zp}]" %) (keep identity [title people]))
            (not-every? #(re-matches #"\d{4}-\d\d-\d\dT\d\d:\d\d(?:Z|[+-]\d\d:\d\d)" %) [from until]))
    (throw (ex-info "Invalid calendar entry" {:reason :invalid})))
  (let [a (endpoint from) b (endpoint until)]
    ;; Both the agenda and the iCalendar download require four-digit UTC years.
    (when-not (and (<= 1 (- b a) 86400000)
                   (<= (millis (LocalDate/of 1 1 1)) a)
                   (< b (millis (LocalDate/of 10000 1 1))))
      (throw (ex-info "Invalid calendar interval" {:reason :invalid})))
    (cond-> {:title title :from a :until b}
      people (assoc :people people))))

(defn room-schedule
  "Merge decided room entries into the authorized view. A partial or failed
   external source still prevents an availability claim."
  [appointments {:keys [from until]} external]
  (if-not (seq appointments)
    external
    (let [label "Room calendar"
          local (->> (subseq appointments > [(- from 86400000) ""] < [until ""])
                     (map val) (filter #(< (max from (:from %)) (min until (:until %))))
                     (take 201) (map #(assoc % :calendar-label label)))
          events (->> (concat (:events external) local) (sort-by (juxt :from :id)) (take 201) vec)]
      (-> (dissoc external :unavailable?)
          (update :sources (fnil conj []) {:calendar-label label :native? true})
          (assoc :events (vec (take 200 events))
                 :partial? (boolean (or (:unavailable? external) (:partial? external) (> (count events) 200))))))))

(defn- local-boundary [^ZoneId zone ^LocalDate date ^LocalTime time]
  (let [wall (.atTime date time)
        offsets (.getValidOffsets (.getRules zone) wall)]
    (when-not (= 1 (count offsets))
      (throw (DateTimeException. "Skipped or repeated time")))
    (.toEpochMilli (.toInstant wall (first offsets)))))

(defn- work-windows [from until {:keys [zone start end days] :or {days [1 2 3 4 5]}}]
  (try
    (let [first-day (LocalDate/parse from)
          limit (LocalDate/parse until)
          n (- (.toEpochDay limit) (.toEpochDay first-day))
          zone (named-zone zone)
          opens (LocalTime/parse start)
          closes (LocalTime/parse end)
          selected (set days)]
      (when-not (and (<= 1 n 7) (<= 1 (.getYear first-day) (.getYear limit) 9999)
                     (re-matches #"[0-9]{2}:[0-9]{2}" start) (re-matches #"[0-9]{2}:[0-9]{2}" end)
                     (.isBefore opens closes))
        (throw (DateTimeException. "Invalid working hours")))
      {:zone zone
       :windows (vec (for [i (range n) :let [date (.plusDays first-day i)]
                           :when (selected (.getValue (.getDayOfWeek date)))]
                       {:from (local-boundary zone date opens)
                        :until (local-boundary zone date closes)
                        :date (millis date)}))})
    (catch DateTimeException _
      (throw (ex-info "Invalid or ambiguous working hours" {:reason :invalid})))))

(defn- window-gaps [{start :from end :until date :date} events duration stamp]
  ;; An all-day event is a date range. On a local search it blocks those
  ;; dates, even when their UTC midnights fall in a different working day.
  (when-not (and date (some #(and (:all-day? %) (<= (:from %) date) (< date (:until %))) events))
    (let [gap (fn [out a b] (if (>= (- b a) duration) (conj out [(stamp a) (stamp b)]) out))]
      (loop [cursor start pending (seq events) out []]
        (if-let [{:keys [from until all-day?]} (first pending)]
          (cond
            (>= from end) (gap out cursor end)
            (or (and date all-day?) (<= until cursor)) (recur cursor (next pending) out)
            :else (recur (max cursor until) (next pending) (gap out cursor from)))
          (gap out cursor end))))))

(defn calendar-gaps
  "Read once for the whole request. Check coverage and freshness across
   every window before returning any gaps."
  [{:keys [from until minutes working_hours]} read-events fresh?]
  (let [{:keys [zone windows]}
        (if working_hours
          (work-windows from until working_hours)
          (let [start (endpoint from) end (endpoint until)]
            (when-not (<= 1 (- end start) 86400000)
              (throw (ex-info "Invalid calendar interval" {:reason :invalid})))
            {:windows [{:from start :until end}]}))
        a (first windows) b (peek windows)]
    (when-not a (throw (ex-info "No selected days" {:reason :invalid})))
    (let [interval (if zone
                     {:from (min (:date a) (:from a)) :until (max (+ (:date b) 86400000) (:until b))}
                     a)
          {:keys [observed partial? unavailable? events] :as schedule} (read-events interval)]
      (if (or (not observed) unavailable? partial? (nil? events))
        {:status :unknown}
        (let [ordered (sort-by :from events)
              stamp (fn [ms]
                      (let [t (Instant/ofEpochMilli ms)]
                        (str (if zone (.toOffsetDateTime (.atZone t zone)) t))))
              gaps (into [] (mapcat #(window-gaps % ordered (* minutes 60000) stamp)) windows)]
          (if (fresh? schedule)
            {:status :complete :observed (str (Instant/ofEpochMilli observed)) :gaps gaps}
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
  [conn room {:keys [level date from civil-from]}]
  (let [snapshot (atom @conn)
        revision (files/head snapshot)]
    (when-not (= "empty" revision)
      (let [db (files/revision-db snapshot revision)
            at (partial entry snapshot db revision)
            [day month year] (journal/paths room (or civil-from from))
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
