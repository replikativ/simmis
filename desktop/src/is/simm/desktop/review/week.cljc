(ns is.simm.desktop.review.week
  "Place the listed timed events into UTC days. All-day dates have their own row.")

(def hour 3600000)
(def day (* 24 hour))

(defn- timed [start event]
  ;; Keep short events selectable, including one ending at midnight. Pack
  ;; the displayed rectangles, while retaining exact times for the labels.
  (let [from (max start (:from event))
        until (min (+ start day) (:until event))
        top (min (- day (/ hour 2)) (- from start))]
    (assoc event :top top :bottom (max (+ top (/ hour 2)) (- until start)))))

(defn- pack [events]
  (loop [[event & more] events ends [] group [] result []]
    (let [flush-group #(into result (map (fn [item] (assoc item :columns (count ends))) group))]
      (cond
        (nil? event) (flush-group)
        (and (seq ends) (every? #(<= % (:top event)) ends))
        (recur (cons event more) [] [] (flush-group))
        :else
        (let [lane (or (first (keep-indexed #(when (<= %2 (:top event)) %1) ends)) (count ends))]
          (recur more (assoc ends lane (:bottom event)) (conj group (assoc event :column lane)) result))))))

(defn days [from events]
  (mapv (fn [start]
          (let [overlap (filter #(and (< (:from %) (+ start day)) (> (:until %) start)) events)
                slots (->> overlap (remove :all-day?) (sort-by (juxt :from :id)) (map #(timed start %)) pack)]
            {:start start :all-day (filterv :all-day? overlap) :slots slots
             :columns (reduce max 1 (map :columns slots))}))
        (range from (+ from (* 7 day)) day)))

(defn wall-time [segments t]
  (or (some (fn [[start end shift]] (when (and (<= start t) (< t end)) (+ t shift))) segments) t))

(defn wall-events
  "Place timed events on the same date axis as all-day events. Split at
   clock changes so the skipped hour stays empty and repeated hours pack
   side by side. Keep the actual occurrence for labels and downloads."
  [segments events]
  (if-not segments
    events
    (vec (for [event events
               [start end shift] (if (:all-day? event) [nil] segments)
               :when (or (nil? start) (and (< (:from event) end) (> (:until event) start)))]
           (if start
             (assoc event :occurrence event :id [(:id event) start]
                    :from (+ shift (max start (:from event)))
                    :until (+ shift (min end (:until event))))
             event)))))

(defn agenda [segments events]
  ;; Sort by the visible date, then by instant. Wall times alone would
  ;; reverse two meetings on opposite sides of the autumn clock change.
  (let [date (fn [{:keys [all-day? from]}]
               (let [t (if (or all-day? (empty? segments)) from
                           (wall-time segments (max (ffirst segments) from)))]
                 (- t (mod t day))))]
    (->> events
         (sort-by (juxt date #(if (:all-day? %) 0 1) :from))
         (partition-by date)
         (map (fn [group] [(date (first group)) group])))))
