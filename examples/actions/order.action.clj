(def action {:title "Prepare a purchase order" :on :tool
             :inputs [[:quantity :integer]]
             :says "Order {quantity} drill bits for next week"})

(defn problem [{:keys [rows]} {:keys [quantity]}]
  (cond (not (#{20 40} quantity)) "Choose a pack of 20 or 40."
        (seq (rows :order)) "Next week's order is already in the book."))

(defn changes [_ {:keys [quantity]}]
  [[:create :order {:quantity quantity}]])
