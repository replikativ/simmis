;; Trusted finite room program. Choose before revealing the week's orders.
(require '[org.replikativ.spindel.core :as sp] '[warehouse :as warehouse])
(sp/task
 (let [{:keys [slots per-shift shift-cost]} initial
       path (warehouse/draw)]
   (loop [cursor inbox waiting (:waiting initial) rows []]
     (if-let [[week tail] (sp/await cursor)]
       (let [forecast (warehouse/plan week)
             needed (- (+ waiting forecast) slots (:target initial))
             shifts (cond (<= needed 0) 0 (<= needed per-shift) 1 :else 2)
             orders (nth path week)
             sent (min (+ waiting orders) (+ slots (* shifts per-shift)))
             remaining (- (+ waiting orders) sent)]
         (recur tail remaining (conj rows [orders shifts sent remaining (* shifts shift-cost)])))
       rows))))
