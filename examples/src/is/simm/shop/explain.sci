(ns shop.explain)
(require '[llm])
(defn main [{:keys [model evidence]}]
  (:text (llm/call
          (str "Write a concise Markdown decision note for the shop owner. "
               "Start with a short answer in one paragraph, maximum 45 words, no heading. "
               "Then two ## question headings, each with a short answer. "
               "Explain how the Clojure function works in plain language, then what could change the result. "
               "Mention the uncertain newsletter lift. No links or code fences. Source will be attached verbatim. "
               "Only use facts supplied, no guarantees or profit claims.")
          evidence {:model model :max-tokens 900})))
