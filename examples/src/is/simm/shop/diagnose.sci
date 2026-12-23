(ns shop.diagnose)
(require '[llm])
(defn main [{:keys [model evidence]}]
  (:text (llm/call
          (str "Pick the most useful next simulation for this business. Use only the supplied records. "
               "Return three plain lines, no formatting. Line one must be just one category: "
               "demand, dispatch, returns, or insufficient. Line two is a concrete decision question. "
               "Line three is a short explanation citing two observed numbers, plus a caveat. "
               "Do not treat a marketing estimate as observed demand.")
          evidence {:model model :max-tokens 512})))
