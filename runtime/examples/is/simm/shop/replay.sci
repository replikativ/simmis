;; The host supplies the same demand paths to every policy. Only past
;; arrivals and the current queue enter the decision for this week.
(defn main [{:keys [planning orders paths probes]}]
  {:checks (checks)
   :probes (mapv (fn [[w a s]] (dispatch planning w a s)) probes)
   :paths (mapv
           (fn [path]
             (loop [queue (:waiting planning) past orders xs path rows []]
               (if (empty? xs)
                 rows
                 (let [s (decide planning past queue)
                       a (first xs)
                       [sent left cost] (dispatch planning queue a s)]
                   (recur left (conj past a) (next xs) (conj rows [a s sent left cost]))))))
           paths)})
