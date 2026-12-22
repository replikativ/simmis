;; Only this driver has a model grant. Neither the planner nor its trials
;; inherit it. Each decision runs in a fresh child with development data.
(defn executable [text]
  (str "(ns shop.planner)\n" text "\n(defn main [[orders history]] (step orders history))\n"))

(defn decide [planner orders history]
  (let [team (agent/make-agent (agent/roster)
               {:id :planner :tools #{} :sandbox #{}
                :program {:kind :sci :source planner :entrypoint 'shop.planner/main
                          :args [] :timeout-ms 10000}})
        handle (agent/hire! team :planner {:task [orders history] :settlement :discard})
        result @(agent/result-spin handle)]
    (if (= :completed (:run/status result))
      {:decision (:run/value result)}
      {:error (or (:run/error result) "Planner failed") :run (:run/id result)})))

(defn search [planner tasks [prefix baseline suffix] limit]
  (loop [history [] attempts []]
    (let [{:keys [error decision run]} (decide planner (:orders (get tasks 5)) history)
          {:keys [train forecast select reason]} decision]
      (cond
        error {:attempts attempts :error error :run run}
        (some? select)
        (let [trial (when (nat-int? select) (get history select))]
          (if (and (:passed? trial) (= 5 (:train trial)))
            {:attempts attempts :selected select :reason reason
             :source (str prefix (or (:forecast trial) baseline) suffix)}
            {:attempts attempts :error "Select a passing five-week refit by zero-based index"}))
        (and (< (count history) limit) (contains? tasks train)
             (or (nil? forecast) (and (string? forecast) (<= 1 (count forecast) 8192))))
        (let [result (test-program (str prefix (or forecast baseline) suffix) (get tasks train))
              trials (conj attempts (assoc (dissoc result :value) :train train :baseline? (nil? forecast)))]
          (if (:passed? result)
            (recur (conj history {:train train :forecast forecast :passed? true
                                  :paths (mapv #(mapv first %) (get-in result [:value :paths]))}) trials)
            {:attempts trials :error "Simulation failed. Check embedded forecast syntax and return shape."
             :forecast forecast :checks (:checks result)}))
        :else {:attempts attempts :error "Invalid trial or trial limit reached"}))))

(defn main [{:keys [text tasks parts model calls max-trials brief]}]
  (loop [current text left calls remaining max-trials revisions []]
    (let [planner (when current (executable current))
          outcome (when planner (search planner tasks parts (min 6 remaining)))
          budget (- remaining (count (:attempts outcome)))
          failed (cond-> revisions outcome (conj (assoc outcome :planner planner)))]
      (cond
        (:source outcome) (assoc outcome :planner planner :revisions revisions)
        (or (zero? left) (zero? budget))
        {:status :unresolved :revisions failed :error (:error outcome)}
        :else
        (let [evidence {:brief brief :orders (:orders (get tasks 5)) :baseline (second parts)
                        :previous current :diagnostic (select-keys outcome [:error :forecast :checks])}
              next-plan (author-plan model (pr-str evidence))]
          (recur next-plan (dec left) budget failed))))))
