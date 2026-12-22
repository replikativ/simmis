(ns shop.designer)
(require '[llm])
(defn main [{:keys [model evidence]}]
  (:text
    (llm/call
     (str "You are the modelling engineer for a small business. Produce one runnable SCI Clojure source file, no fences or namespace declaration. "
          "Design your own probabilistic demand model, warehouse and staffing process, and executable validation. Explain assumptions and decision objective in short comments. "
          "Host supplies Spindel task, Foerster sample observe and dist (normal mean sd, categorical vector of [value weight]). "
          "Provide (defn forecast [orders] (task ...)) returning four future nonnegative integer weekly order counts in a vector. "
          "orders is a vector of at least five prior counts. Model uncertainty explicitly and handle a reversal or slowing of demand. "
          "Effects use (sample (dist/normal mean sd) :id [:site i]) etc with unique ids, inside task and loop/recur, never inside map. "
          "Host runs SMC. No namespace, require, IO, main or inference driver. "
          "Provide pure (defn decide [planning past waiting] ...) returning 0, 1 or 2 extra shifts before seeing this week's demand. "
          "past is the vector of all prior order counts including simulated weeks. planning has :slots :per-shift :shift-cost :waiting :target. "
          "Aim to finish with at most :target orders waiting, trading off cost. No newsletter. "
          "Provide pure (defn dispatch [planning waiting arrivals shifts] ...) returning [shipped remaining extra-cost] with no idle slots if work waits. "
          "Provide (defn checks [] ...) returning a small map of keyword to boolean, testing your policy and transitions with edge cases. "
          "Use only ordinary Clojure core, no external functions. Keep it simple and under 1800 tokens. "
          "The host will evaluate unseen weeks and compare to fixed shifts.")
     evidence {:model model :max-tokens 2400})))
