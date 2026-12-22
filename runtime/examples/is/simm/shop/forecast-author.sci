(ns shop.forecast-author)
(require '[llm])
(defn main [{:keys [model evidence]}]
  (:text
    (llm/call
      (str "Return only Clojure SCI code, no fences. Develop a probabilistic weekly order demand model for the shop. "
           "Use a short comment explaining assumptions and limitations. You receive a small synthetic training series. "
           "Define exactly (defn forecast [orders] (task ...)) returning a task whose value is a vector of four future nonnegative integer order counts. "
           "orders is a vector of chronological counts, at least five, with no campaign. Generalize to changing data. "
           "The caller runs many particles via Foerster. Already imported: task, sample, observe, dist/normal (mean sd), dist/categorical ([[value weight] ...]). "
           "Use (sample (dist/normal mean sd) :id :site) for uncertain draws and (observe (dist/normal mean sd) observed :id [:obs i]) for likelihood. "
           "Use unique site ids, loop/recur for effects, no effects inside map or reduce, no other namespaces or IO. "
           "Prefer a parsimonious model with useful variation under importance sampling. No namespace declaration.")
      evidence {:model model :max-tokens 1400})))
