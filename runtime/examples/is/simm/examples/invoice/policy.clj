(ns invoice.policy)

(defn requires-approval? [amount-cents]
  (>= amount-cents 10000))
