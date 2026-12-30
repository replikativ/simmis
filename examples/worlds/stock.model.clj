(ns harbour.stock
  "Synthetic test fixture. One day per second for a week. A drill bit sells
   for 5 units and costs 2. No resale value for leftover bits in this example.")

(defn init [_] {:ordered 0 :stock 4 :requests 0 :sold 0 :days []})

(defn step [s inputs {:keys [tick random]}]
  (let [order (when (= tick 1) (get-in (first inputs) [:inputs :quantity]))
        s (if (#{20 40} order) (-> s (assoc :ordered order) (update :stock + order)) s)]
    (if (and (<= 10 tick 70) (zero? (mod tick 10)))
      (let [demand (+ 4 (int (* 3 (random :demand))))
            sold (min demand (:stock s))]
        (-> s (update :requests + demand) (update :days conj demand)
            (update :stock - sold) (update :sold + sold)))
      s)))

(defn view [{:keys [ordered stock requests sold days]}]
  {:daily-demand days
   :metrics {:ordered ordered :requests requests :sold sold :missed (- requests sold)
             :left stock :net (- (* 5 sold) (* 2 ordered))}})
