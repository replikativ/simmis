(require '[llm])

(def instructions
  (str "Write a complete, runnable SCI Clojure experiment. Output raw source, no fences, no ns or require. "
       "Explain your assumptions and tradeoffs in comments. How should Juniper staff the next four weeks without a newsletter? "
       "Build a probabilistic order forecast, a staffing policy, a warehouse simulation and executable self-tests. "
       "Try to finish within the waiting target while limiting cost. Use past observations only to choose shifts each week. "
       "Host preimports task, await, sample, infer, dist. Use forward sampling without observe so paths have equal weight. "
       "Define (defn forecast [orders] (task ...)) returning a task yielding a vector of four nonnegative integer demands. "
       "Inside task use (sample (dist/normal mean sd) :id [:week i]) with distinct ids, loop/recur, no effects in map. "
       "Define (defn main [{:keys [orders planning opts demands probes]}] ...). orders is the prior count vector. "
       "If demands supplied use exactly those paths, else generate via (:posterior/values @(task (await (infer/run (fn [] (forecast orders)) opts)))). "
       "planning has :waiting initial backlog, :target, :slots base capacity, :per-shift extra capacity, :shift-cost. "
       "Return {:checks map-of-keywords-to-test-booleans :probes vector :paths vector :within integer :total-cost integer}. "
       "Each output path is a vector of four rows [arrivals shifts shipped waiting-after cost] all nonnegative integers. "
       "Use 0,1,2 shifts. Ship as much as possible, pay for every booked shift even idle. "
       "For each probe [waiting arrivals shifts] return [shipped waiting-after cost]. "
       "within counts paths ending at or below target. total-cost sums shifts' costs over all weeks and paths. "
       "No IO, no external functions or dependencies. Stay under 1800 tokens."))

(defn main [{:keys [model brief prelude development]}]
  (loop [attempts [] feedback nil]
    (let [answer (:text (llm/call instructions (pr-str {:brief brief :development development :repair feedback})
                                  {:model model :max-tokens 2400}))
          source (str prelude "\n" answer)
          result (dissoc (test-program source development) :value)
          history (conj attempts result)]
      (if (or (:passed? result) (= 2 (count history)))
        {:attempts history :source source}
        (recur history {:previous answer :failed-checks (:checks result)})))))
