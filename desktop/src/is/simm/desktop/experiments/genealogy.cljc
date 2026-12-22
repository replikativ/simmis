(ns is.simm.desktop.experiments.genealogy
  "Read a saved Foerster genealogy. Slots are zero-based throughout.")

(defn trace-slot [{:keys [cases population history]} slot]
  (let [counts (vals population)
        n (when (every? nat-int? counts) (reduce + 0 counts))]
    (when (and n (<= 1 n 32) (seq cases) (= (count cases) (count history))
               (every? (fn [{:keys [resampled? ancestors]}]
                         (if resampled?
                           (and (= n (count ancestors)) (every? #(and (nat-int? %) (< % n)) ancestors))
                           (and (false? resampled?) (nil? ancestors)))) history))
      (let [slots (vec (range n))
            parents (mapv #(or (:ancestors %) slots) history)
            last-slot (if (and (nat-int? slot) (< slot n)) slot 0)]
        {:size n
         :parents parents
         ;; Trace one descendant backwards, but count all surviving roots forwards.
         :path (vec (reverse (reductions #(nth %2 %1) last-slot (rseq parents))))
         :roots (mapv #(count (set %)) (reductions #(mapv %1 %2) slots parents))}))))
