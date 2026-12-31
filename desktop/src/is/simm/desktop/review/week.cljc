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
