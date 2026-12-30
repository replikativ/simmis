(ns vancouver.freight
  "One synthetic receiving day. Units are pallets. No customer or port data.")

(def scenario {:kind :synthetic :id "Receiving day" :revision "1"})

(def simmis-study
  {:assumptions
   {:opening {:value 8 :range [8 8] :unit "pallets" :source scenario}
    :inbound {:value 6 :range [6 6] :unit "pallets" :source scenario}
    :outbound {:value 6 :range [6 6] :unit "pallets" :source scenario}
    :capacity {:value 10 :range [0 100] :unit "pallet positions" :source scenario}
    :probability {:value 0.5 :range [0 1] :unit "probability of receiving first" :source scenario}}
   :comparisons
   {:missed {:coarse :daily :fine :event :unit "overflow indicator"
             :omits "Closing inventory can miss a peak between receipt and dispatch."}}})

(defn- quantity [id type label]
  (let [[lo hi] (get-in simmis-study [:assumptions id :range])]
    {:id id :type type :label label :min lo :max hi}))

(def simmis-interface
  {:inputs [{:id :arrival :type :choice :label "Arrival relative to dispatch"
             :choices ["before" "after" "sample"]}
            (quantity :capacity :integer "Pallet positions")
            (quantity :probability :decimal "Probability of receiving first")]
   :metrics {:daily {:label "Overflow at opening or close" :format :boolean}
             :event {:label "Overflow during day" :format :boolean}
             :peak {:label "Peak load" :unit "pallets"}
             :extra {:label "Extra positions needed"}
             :missed {:label "Overflow missed" :format :boolean}}
   :summary [:peak :extra :missed]})

(defn init [{:keys [random]}]
  (reduce-kv (fn [s k a] (assoc s k (:value a)))
             {:draw (random :arrival) :arrival "sample"} (:assumptions simmis-study)))

(defn- allowed? [k x]
  (let [[lo hi] (get-in simmis-study [:assumptions k :range])]
    (and (number? x) (<= lo x hi))))

(defn- change [s {:keys [type value]}]
  (case type
    "arrival" (if (#{"before" "after" "sample"} value) (assoc s :arrival value) s)
    "probability" (if (allowed? :probability value) (assoc s :probability value) s)
    "capacity" (if (and (integer? value) (allowed? :capacity value)) (assoc s :capacity value) s)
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
     :simmis-report
     [[:card "Receiving day" [["Capacity" (str capacity " pallet positions")]
                              ["Peak" (str event " pallets")]
                              ["Extra positions needed" (str (max 0 (- event capacity)))]]]
      [:bars ["Stage" "Pallets"] [["Opening" opening]
                                   [(if early? "After receipt" "After dispatch") middle]
                                   ["Closing" closing]]]]
     :metrics {:daily (overflow daily) :event (overflow event)
               :peak event :extra (max 0 (- event capacity))}}))
