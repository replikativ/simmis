(ns vancouver.freight
  "One synthetic receiving day. Units are pallets. No customer or port data.")

(defn init [{:keys [random]}]
  {:draw (random :arrival) :arrival "sample" :probability 0.5
   :opening 8 :inbound 6 :outbound 6 :capacity 10})

(defn- change [s {:keys [type value]}]
  (case type
    "arrival" (if (#{"before" "after" "sample"} value) (assoc s :arrival value) s)
    "probability" (if (and (number? value) (<= 0 value 1)) (assoc s :probability value) s)
    "capacity" (if (and (integer? value) (<= 0 value 100)) (assoc s :capacity value) s)
    s))

(defn step [s inputs _] (reduce change s inputs))

(defn view [{:keys [draw arrival probability opening inbound outbound capacity]}]
  (let [early? (case arrival "sample" (< draw probability) "before" true "after" false)
        middle (if early? (+ opening inbound) (- opening outbound))
        closing (+ opening inbound (- outbound))
        daily (max opening closing)
        event (max daily middle)
        overflow #(if (> % capacity) 1 0)]
    {:arrival arrival :probability probability :capacity capacity :early early? :positions [opening middle closing]
     :metrics {:daily (overflow daily) :event (overflow event)
               :missed (- (overflow event) (overflow daily))
               :peak event :extra (max 0 (- event capacity))}}))
