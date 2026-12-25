(ns is.simm.desktop.environment.world
  "DRAFT. One made-up company, to settle how Issues, Goals, Relations,
   Resources and Timelines work together. Days count from today. Every
   screen is computed from the same commitments and a viewpoint, so what is
   decided on one shows on all others."
  (:require [clojure.string :as str]))

(def units
  {:harbor {:name "Harbor Studio" :kind "Company"}
   :studio {:name "Client work" :kind "Division" :parent :harbor}
   :lab    {:name "Research" :kind "Division" :parent :harbor}
   :you    {:name "You" :kind "Person" :parent :studio}
   :noor   {:name "Noor" :kind "Person" :parent :studio}
   :var    {:name "Vár" :kind "Assistant" :parent :lab}})

;; Work happens in rooms. An issue belongs to one, and is seen by who is in it.
(def rooms
  {:office {:name "Office" :units #{:harbor} :members [:you :noor :var]}
   :clients {:name "Client work" :units #{:studio :you :noor} :members [:you :noor :var]}
   :research {:name "Research" :units #{:lab :var} :members [:you :var]}})
(defn room-of [unit] (some (fn [[id {:keys [units]}]] (when (units unit) id)) rooms))

(def parties
  {:juniper {:name "Juniper Logistics" :group "Customers" :place "Ontario" :late 25
             :habit "Paid the last 4 invoices about 25 days late"
             :terms "Either side can end the project with 30 days' notice."}
   :larch   {:name "Larch Health" :group "Customers" :place "Oregon, US" :late 0
             :habit "Pays on time" :terms "Fixed price. Oregon has no sales tax."}
   :birke   {:name "Birke GmbH" :group "Customers" :place "Germany" :late 3
             :habit "New. No history yet" :terms "Offer open until 29 December."}
   :cedar   {:name "Cedar Hosting" :group "Suppliers" :place "Quebec" :late 0
             :habit "Has agreed to 14 more days twice" :terms "Monthly, can be ended any time."}
   :landlord {:name "Pier 9 Offices" :group "Suppliers" :place "Ontario" :late 0
              :habit "" :terms "Lease until June. Asks for 60 days' notice."}
   :staff   {:name "Staff" :group "People" :place "" :late 0 :habit "" :terms "Paid at the end of each month."}
   :cra     {:name "Canada Revenue Agency" :group "Authorities" :place "Canada" :late 0
             :habit "" :terms "Set by law. Late returns cost a penalty."}})

(def commitments
  [{:id :inv14 :from :juniper :to :studio :does :pay :what "Invoice 014 · Milestone 1" :qty 18400 :due -9}
   {:id :m2-pay :from :juniper :to :studio :does :pay :what "Milestone 2, after delivery" :qty 12000 :due 21 :after :m2}
   {:id :m2 :from :studio :to :juniper :does :deliver :what "Route planner, milestone 2" :hours 60 :due 14 :after :layout}
   {:id :larch-pay :from :larch :to :studio :does :pay :what "Invoice 015 · Data review" :qty 9600 :due 12}
   {:id :hosting :from :studio :to :cedar :does :pay :what "Hosting, December" :qty 2150 :due 3}
   {:id :salary12 :from :harbor :to :staff :does :pay :what "Salaries, December" :qty 14500 :due 7}
   {:id :rent1 :from :harbor :to :landlord :does :pay :what "Rent, January" :qty 3200 :due 8}
   {:id :payroll :from :harbor :to :cra :does :pay :what "Payroll deductions, December" :qty 4100 :due 22 :rule "Every month"}
   {:id :gst-file :from :harbor :to :cra :does :file :what "GST return, October to December" :due 38 :rule "Every quarter"}
   {:id :gst-pay :from :harbor :to :cra :does :pay :what "GST, October to December" :qty 2940 :due 38 :estimate? true :rule "Every quarter"}
   {:id :salary1 :from :harbor :to :staff :does :pay :what "Salaries, January" :qty 14500 :due 38}
   {:id :rent2 :from :harbor :to :landlord :does :pay :what "Rent, February" :qty 3200 :due 39}
   ;; between divisions and people: invisible from outside the company
   {:id :layout :from :noor :to :studio :does :deliver :what "Sensor layout" :due -1}
   {:id :review :from :you :to :studio :does :deliver :what "Review milestone 2 before it ships" :due 12}
   {:id :model :from :lab :to :studio :does :deliver :what "Forecast model for the route planner" :due 10}
   {:id :model-run :from :var :to :lab :does :deliver :what "Compare three forecast methods" :due 6}
   {:id :share :from :studio :to :harbor :does :pay :what "Share of company costs" :qty 12000 :due 6}
   {:id :budget :from :harbor :to :lab :does :pay :what "Research budget, January" :qty 1500 :due 8}])

(def offer
  {:id :pilot :with :birke :what "Warehouse forecast pilot" :expires 5
   :adds [{:id :pilot-dep :from :birke :to :studio :does :pay :what "Pilot, 30% at signing" :qty 6600 :due 5 :at-signing? true}
          {:id :pilot-work :from :studio :to :birke :does :deliver :what "Warehouse forecast pilot" :hours 45 :due 20}
          {:id :pilot-rest :from :birke :to :studio :does :pay :what "Pilot, rest after delivery" :qty 15400 :due 34 :after :pilot-work}]})

(def goals
  [{:id :cash :unit :harbor :measure :cash :least 5000 :until 60}
   {:id :m2 :unit :studio :measure :done :commitment :m2 :until 14}
   {:id :sales :unit :studio :measure :sales :least 60000 :until 38}
   {:id :tax :unit :harbor :what "File and pay every tax on time" :measure :tax}
   {:id :credit :unit :lab :measure :credit :until 17}
   ;; what no number shows, a judge has to read the record for
   {:id :people :unit :harbor :what "Be careful with people's time" :measure :judged :criterion :people}
   {:id :clear :unit :harbor :what "Explain decisions so that anyone can follow them" :measure :judged :criterion :clear}])
(defn measured [goals] (remove #(= :judged (:measure %)) goals))

(defn date "A day of the draft in words. Day 0 is 24 December 2026." [day]
  (loop [n (+ 24 day) [[month days] & more] (cycle [["December" 31] ["January" 31] ["February" 28] ["March" 31] ["April" 30] ["May" 31]])]
    (if (<= n days) (str n " " month) (recur (- n days) more))))
(defn thousands [n]
  (loop [s (str n) out ""] (if (<= (count s) 3) (str s out) (let [k (- (count s) 3)] (recur (subs s 0 k) (str "," (subs s k) out))))))

(defn goal-name "A goal says its own numbers, so changing them changes the words." [{:keys [what measure least until]}]
  (case measure
    :cash (str "Keep at least " (thousands least) " in the bank until " (date until))
    :done (str "Deliver milestone 2 by " (date until))
    :sales (str "Sign " (thousands least) " of work by " (date until))
    :credit (str "Have AI credit until " (date until))
    what))

(def start
  {:levels {:harbor 11300 :studio 9000 :lab 1500}
   :credit 120 :burn 15 :hours 5
   :commitments (into {} (map (juxt :id identity)) commitments)
   :order (mapv :id commitments)
   :offer offer :goals goals
   ;; how far each issue is, who works on it, and the proposal to solve it
   :stage {[:goal :credit] {:column :doing :who :var} :offer {:column :doing :who :var} :layout {:column :doing :who :noor}
           :larch-notes {:column :review :who :var :solved? true :by-day 2}
           :site {:by-day 7}}
   :added [{:id :site :room :office :by :noor :title "The website still shows last year's prices"}
           {:id :larch-notes :room :clients :by :you :title "Write down what was agreed with Larch Health"}]
   ;; what was said and done, in the room each issue belongs to
   :talk [{:room :clients :by :noor :day -3 :text "The layout took longer than I thought. I need the sensor list from Juniper first."}
          {:room :clients :by :you :day -2 :text "Birke needs an answer before the end of the year."}
          {:room :clients :by :you :day -2 :issue :offer :card? true}
          {:room :clients :by :noor :day -1 :issue :offer :text "I could start in January, but not next to milestone 2."}
          {:room :clients :by :you :day -2 :issue :larch-notes :card? true}
          {:room :clients :by :var :day 0 :issue :larch-notes :text "I wrote the page \"Larch Health\" from your mails: fixed price, no sales tax, one review meeting."}
          {:room :clients :by :var :day 0 :issue :larch-notes :did? true :text "said it is solved"}
          {:room :office :by :noor :day -1 :issue :site :card? true}] :closed [] :house-rules []
   :signals [{:id :kestrel :day 0 :from "Mail to hello@" :text "Kestrel Freight asks whether you also build forecasts for warehouses. They would like a call in January."
              :reads "A possible customer. Similar to the pilot for Birke."
              :meanings [["Add to Relations" {:party {:id :kestrel :name "Kestrel Freight" :group "Possible customers" :place "Alberta" :late 0 :habit "Asked about forecasts for warehouses" :terms ""}}]
                         ["Make it an issue" {:issue {:title "Answer Kestrel Freight about forecasts" :room :clients}}]]}
             {:id :juniper-news :day -1 :from "News" :text "Juniper Logistics is closing its depot in Hamilton."
              :reads "Juniper may be short of money, and owes you 30,400. It might pay later than expected."
              :meanings [["Expect Juniper to pay 10 days later" {:assume [:juniper 35]}]
                         ["Make it an issue" {:issue {:title "Find out how Juniper is doing before starting more work" :room :clients}}]]}
             {:id :cra-letter :day -2 :from "Letter from the Canada Revenue Agency" :text "From next year, GST has to be paid in quarterly instalments."
              :reads "Four new payments a year to plan for."
              :meanings [["Make it an issue" {:issue {:title "Plan GST instalments for next year" :room :office}}]]}
             {:id :hosting-price :day -3 :from "Mail from Cedar Hosting" :text "Prices go up by 12% in March."
              :reads "About 260 more a month. No goal is affected."
              :meanings [["Make it an issue" {:issue {:title "Decide whether to stay with Cedar Hosting" :room :office}}]]}]
   :done {} :moved {} :asked {} :handled {} :log []})

;; Seen from

(defn inside [unit]
  (loop [found #{unit}]
    (let [more (into found (keep (fn [[id {:keys [parent]}]] (when (found parent) id))) units)]
      (if (= more found) found (recur more)))))

(defn label [id] (:name (or (units id) (parties id))))

(defn direction [view {:keys [from to]}]
  (let [in (inside view)]
    (case [(contains? in from) (contains? in to)]
      [true false] :out [false true] :in [true true] :within nil)))

(defn all [w] (map #(get-in w [:commitments %]) (:order w)))
(defn open [w] (remove #(contains? (:done w) (:id %)) (all w)))
(defn due [w {:keys [id due]}] (+ due (get-in w [:moved id] 0)))
(defn seen [w view] (filter #(#{:in :out} (direction view %)) (open w)))

;; Ahead

(defn arrives
  "The day a commitment is expected to be kept. `belief` says how: :agreed
   takes everyone at their word, :likely goes by their record."
  [w belief {:keys [id from after] :as c}]
  (let [day (max 0 (due w c))
        waited (when-let [before (and after (not (contains? (:done w) after)) (get-in w [:commitments after]))]
                 (max 0 (- (arrives w belief before) (due w before))))
        habit (cond (contains? (:asked w) id) (get-in w [:asked id])
                    ;; a reminder is ours to send, what it does is a guess
                    (= belief :likely) (max (if (contains? (:reminded w) id) (inc day) day)
                                            (+ (due w c) (* (if (contains? (:reminded w) id) 0.6 1) (get-in parties [from :late] 0))))
                    :else day)]
    (long (+ (max day habit) (or waited 0)))))

(defn cash
  "Money seen from a unit, day by day: [[day amount causes]]."
  ([w view belief] (cash w view belief 45))
  ([w view belief days]
   (let [in (inside view)
         start (reduce + (vals (select-keys (:levels w) in)))
         moves (group-by first
                 (for [c (open w) :when (= :pay (:does c))
                       :let [d (direction view c)] :when (#{:in :out} d)]
                   [(arrives w belief c) (if (= d :in) (:qty c) (- (:qty c))) c]))]
     (rest (reductions (fn [[_ n _] day]
                         [day (+ n (reduce + 0 (map second (moves day)))) (map peek (moves day))])
                       [nil start nil] (range 0 (inc days)))))))

(defn lowest [line] (reduce (fn [a b] (if (< (second b) (second a)) b a)) line))

(defn work
  "Hours promised against hours there are, by the day each is due."
  [w]
  (rest (reductions (fn [[_ n] c] [c (+ n (:hours c)) (+ (* (:hours w) (due w c)) (if (:hired w) (* 5 (max 0 (- (due w c) 14))) 0))])
                    [nil 0] (sort-by #(due w %) (filter :hours (open w))))))

(defn credit-lasts [w] (quot (:credit w) (:burn w)))

;; Goals

(defn signed [w] (reduce + (map :qty (filter #(and (= :pay (:does %)) (= :studio (:to %))) (all w)))))

(defn judge
  "How a goal stands: {:state :ok|:risk|:missed|:met, :now, :ahead}."
  [w {:keys [measure least until commitment]}]
  (case measure
    :cash (let [agreed (lowest (cash w :harbor :agreed (min until 45)))
                likely (lowest (cash w :harbor :likely (min until 45)))]
            {:state (cond (< (second agreed) least) :missed (< (second likely) least) :risk :else :ok)
             :until until :now (reduce + (vals (:levels w))) :low likely :low-agreed agreed})
    :done (let [c (get-in w [:commitments commitment]) late (- (arrives w :likely c) until)
                blocker (when-let [b (get-in w [:commitments (:after c)])]
                          (when (and (not (contains? (:done w) (:id b))) (neg? (due w b))) b))]
            {:state (cond (contains? (:done w) commitment) :met (or blocker (pos? late)) :risk :else :ok) :blocker blocker})
    :sales (let [n (signed w)] {:state (if (>= n least) :met :risk) :now n :least least})
    :tax (let [late (filter #(and (= :cra (:to %)) (neg? (due w %))) (open w))]
           {:state (if (seq late) :missed :ok)
            :next (first (sort-by #(due w %) (filter #(= :cra (:to %)) (open w))))})
    :credit (let [day (credit-lasts w)] {:state (if (< day until) :risk :ok) :day day})))

;; Changes. Each is plain data, so one change can be tried in a future
;; before it is made.

(defn- note [w text] (update w :log conj text))

(def conditions
  "What a decision can wait for: by which day it is known, and in words."
  {:signed {:day 38 :text "at least 60,000 of work is signed by 31 January"}
   :paid {:day 14 :text "Juniper has paid invoice 014 by 7 January"}
   :unpaid {:day 14 :text "Juniper has not paid invoice 014 by 7 January"}
   :low {:day 45 :text "the bank balance falls below 5,000 in the next 45 days"}})

(declare text)
(defn apply-change [w [kind id n]]
  (let [c (get-in w [:commitments id])]
    (case kind
      :keep (cond-> (note (assoc-in w [:done id] 0)
                          (str (label (:from c)) (case (:does c) :pay " paid " :file " filed " " delivered ") (:what c)))
              (and (= :pay (:does c)) (contains? (:levels w) (:to c))) (update-in [:levels (:to c)] + (:qty c))
              (and (= :pay (:does c)) (contains? (:levels w) (:from c))) (update-in [:levels (:from c)] - (:qty c)))
      :ask (note (assoc-in w [:asked id] n) (str "Asked " (label (:from c)) " about " (:what c)))
      :remind (note (update w :reminded (fnil conj #{}) id) (str "Sent " (label (:from c)) " a reminder about " (:what c)))
      :later (note (update-in w [:moved id] (fnil + 0) n) (str (label (:to c)) " agreed to " n " more days for " (:what c)))
      :never (assoc-in w [:asked id] 999)
      :accept (note (-> (dissoc w :offer)
                        (update :commitments into (map (juxt :id identity)) (:adds offer))
                        (update :order into (map :id) (:adds offer)))
                    (str "Accepted the offer to " (label (:with offer))))
      :decline (note (dissoc w :offer) (str "Declined the work for " (label (:with offer))))
      :hours (note (update w :hours + n) (str "Noor works " n " more hours a day until the end of January"))
      :credit (note (-> (update w :credit + n) (update-in [:levels :lab] - n)) (str "Added " n " AI credit for Research"))
      :hire (note (assoc w :hired true) "Hired a second developer")
      ;; agreed now, done when the condition holds
      :when (note (update w :plans (fnil conj []) {:if id :change n}) (str "Agreed: " (text [:when id n])))
      :rule (note (update w :rules (fnil conj #{}) id) (str "New way of working: " n))
      :ill (assoc w :ill {:from 7 :until 21 :hours 3})
      :rush (assoc w :rush [{:day 7 :price 30000 :hours 130} {:day 7 :price 26000 :hours 110}])
      :goal (note (update w :goals conj id) (str "New goal: " (goal-name id)))
      :set-goal (let [change (fn [g] (if (= id (:id g)) (merge g n) g)) old (some #(when (= id (:id %)) %) (:goals w))]
                  (note (update w :goals #(mapv change %)) (str "Changed a goal: " (goal-name old) " → " (goal-name (merge old n)))))
      :drop-goal (note (update w :goals (fn [gs] (filterv #(not= id (:id %)) gs))) (str "Dropped the goal: " (goal-name (some #(when (= id (:id %)) %) (:goals w)))))
      w)))

(defn text [[kind id n]]
  (case kind
    :never "Juniper never pays invoice 014"
    :ill "Noor is ill for two weeks from 31 December"
    :rush "Two big offers come in on the same day"
    :ask (str "Juniper pays invoice 014 in " n " days")
    :remind "Send Juniper a reminder about invoice 014"
    :accept "Accept the pilot for Birke"
    :later "Pay hosting 14 days later"
    :hours "Noor works 2 more hours a day"
    :credit "Buy 200 AI credit for Research"
    :hire "Hire a second developer"
    :when (let [then (text n)] (str "If " (get-in conditions [id :text]) ": " (str/lower-case (subs then 0 1)) (subs then 1)))
    :rule n
    ""))

(def events "What others may do. Not ours to decide." #{:ask :never :ill :rush})
(def tries [[:remind :inv14] [:ask :inv14 5] [:never :inv14] [:ill] [:rush] [:accept] [:later :hosting 14] [:hours nil 2] [:credit nil 200] [:hire]])

(defn possible? [w [kind id]]
  (case kind
    (:ask :never :later) (not (contains? (:done w) id))
    :remind (not (or (contains? (:done w) id) (contains? (:reminded w) id) (contains? (:asked w) id)))
    :accept (some? (:offer w))
    :hire (not (:hired w))
    true))

(defn come-true "The condition of an agreed plan holds, or can no longer hold." [w {:keys [change] id :if :as plan} true?]
  (let [w (update w :plans (fn [ps] (vec (remove #{plan} ps))))]
    (if true? (apply-change w change) (note w (str "Did not come true: " (get-in conditions [id :text]))))))

;; Issues: where what is expected and what is wanted part ways

(defn issues
  "[{:id :level :unit :title :why :options}], the most pressing first. An
   option carries the changes it makes, or a place to look."
  [w view]
  (let [in (inside view)
        mine (fn [unit] (contains? in unit))
        relation (fn [p] [:show :relations p])
        found
        (concat
         (for [c (open w) :let [day (due w c) d (direction view c)]
               :when (and d (or (neg? day) (and (= :out d) (<= day 7) (not= :deliver (:does c)))) true)
               :let [other (if (= d :in) (:from c) (:to c)) pay? (= :pay (:does c))]
               :when (or (not= d :within) (neg? day))]
           {:id (:id c) :waiting (or (contains? (:asked w) (:id c)) (contains? (:reminded w) (:id c))) :level (cond (neg? day) 0 :else 2) :day day :unit (if (= d :in) (:to c) (:from c))
            :commitment c :direction d :with other
            :title (cond (and (neg? day) (= d :in)) (str (label (:from c)) (if pay? " has not paid " " has not delivered ") (:what c))
                         (= d :within) (str (label (:from c)) "'s " (:what c) " is late")
                         (neg? day) (str (:what c) " is late")
                         :else (str (if pay? "Pay " "Finish ") (:what c)))
            :why (let [next (some #(when (= (:id c) (:after %)) %) (open w))]
                   (cond next (str (:what next) " for " (label (:to next)) " waits for it.")
                         (and (= d :in) pay?) (str (get-in parties [other :habit]) ".")
                         pay? (get-in parties [other :habit])))
            :options (cond (and (= d :in) pay?) [["Send a reminder" [[:remind (:id c)]]] ["Mark as paid" [[:keep (:id c)]]]]
                           pay? (cond-> [["Pay" [[:keep (:id c)]]]]
                                  (= other :cedar) (conj ["Ask for 14 more days" [[:later (:id c) 14]]]))
                           :else [["It is done" [[:keep (:id c)]]]
                                  ["Give 5 more days" [[:later (:id c) (+ 5 (- day))]]]])})
         (when-let [{:keys [with what expires]} (and (mine :studio) (:offer w))]
           (let [after (apply-change w [:accept])
                 [_ need have] (last (work after))
                 low #(second (lowest (cash % :harbor :likely)))]
             [{:id :offer :level 1 :day expires :unit :studio :with with
               :title (str (label with) " wants an answer on " what)
               :facts [["Brings in" [:money 22000]] ["Needs" (str (:hours (second (:adds offer))) " hours")]
                       ["Lowest bank balance" [:from-to (low w) (low after)]]
                       ["Work until 13 January" [:hours need have]]]
               :options [["Accept" [[:accept]]] ["Accept, with more hours from Noor" [[:accept] [:hours nil 2]]] ["Decline" [[:decline]]]]}]))
         (when (mine :studio)
           (when-let [[c need have] (some (fn [[_ need have :as row]] (when (> need have) row)) (work w))]
             [{:id :hours :level 1 :day (due w c) :unit :studio
               :title (str "Not enough hours for " (:what c))
               :why (str need " hours promised until then, " have " available.")
               :options [["Noor works 2 more hours a day" [[:hours nil 2]]]]}]))
         ;; what an approved proposal still needs from somebody else
         (for [{:keys [step who what name no? branch]} (vals (:requests w)) :when (or (mine who) (= view :harbor))]
           {:id [:request step] :level 1 :waiting (not no?) :room (or (room-of who) :office) :who (when (units who) who) :request {:step step :who who :branch branch :no? no?}
            :title (str (label who) (if no? " said no: " " has to agree: ") what)
            :why (str "\"" name "\"" (if no? " cannot go ahead like this. Take the step out, or drop the plan." " takes effect when everyone has agreed.")) :options []})
         (for [{:keys [id title room why by]} (:added w)] {:id id :title title :room room :why why :by (or by :you) :level 2 :options [] :written? true})
         (for [{:keys [id unit] :as g} (measured (:goals w)) :when (mine unit)
               :let [{:keys [state low blocker day]} (judge w g)]
               :when (and (#{:risk :missed} state) (#{:cash :credit} (:measure g)))]
           {:id [:goal id] :level (if (= state :missed) 0 1) :day (or (first low) day) :unit unit :goal g
            :title (if (= :credit (:measure g)) "Research runs out of AI credit" "The bank balance will fall below your goal")
            :low low :state state
            :why (when (= :credit (:measure g)) (str (:credit w) " left, about " (:burn w) " used a day."))
            :options (if (= :credit (:measure g))
                       [["Add 200 credit" [[:credit nil 200]]]]
                       ;; what would solve it, found by trying each change
                       (vec (for [change tries
                                  :when (and (not (events (first change))) (possible? w change)
                                             (not (#{:risk :missed} (:state (judge (apply-change w change) g)))))]
                              [(text change) [change]])))}))]
    (->> found
         (map (fn [{:keys [id unit room waiting] :as i}]
                (merge {:column (if waiting :waiting :todo) :room (or room (room-of unit))} i
                       (cond-> (get-in w [:stage id]) waiting (assoc :column :waiting)))))
         (sort-by (juxt :level #(or (:by-day %) (:day %) 0) #(str (:id %)))))))

(def columns [[:todo "To do"] [:doing "Working on it"] [:waiting "Waiting for others"] [:review "Needs a decision"] [:done "Done"]])

(defn tell "Adds what somebody said or did to an issue's discussion. The first time, its card is put in the room." [w {:keys [id room]} by entry]
  (update w :talk (fn [talk]
                    (cond-> (vec talk)
                      (not-any? #(and (:card? %) (= id (:issue %))) talk) (conj {:room room :by by :day 0 :issue id :card? true})
                      true (conj (merge {:room room :by by :day 0 :issue id} entry))))))

(defn assistant? [id] (= "Assistant" (:kind (units id))))
(defn asks "Who has to agree that an issue is solved: whoever raised it, always a person." [{:keys [by]}] (if (or (nil? by) (assistant? by)) :you by))

(defn place "Moves an issue on the board." [w id change] (update-in w [:stage id] merge change))

(defn settle "Applies what solves an issue, and keeps it under Done if it is gone."
  [w {:keys [id title room]} label changes]
  (let [after (-> (reduce apply-change w changes) (update :stage dissoc id)
                  ;; an issue made for a proposal ends with it
                  (cond-> (and (vector? id) (= :proposed (first id))) (update :added (fn [xs] (filterv #(not= id (:id %)) xs)))))]
    (if (some #(and (= id (:id %)) (not= :waiting (:column %))) (issues after :harbor))
      (place after id {:note (str "Done: " label ". It is not solved yet.")})
      (cond-> after (not (some #(= id (:id %)) (issues after :harbor))) (update :closed conj {:id [:closed (count (:closed w))] :was id :title title :room room :column :done :how label})))))

(defn solved
  "The one responsible says so. It is done if they also raised it. Otherwise
   whoever raised it has to agree, and an assistant's word is never enough."
  [w {:keys [id] :as i} by]
  (let [w (tell w i by {:did? true :text "said it is solved"})]
    (if (= by (asks i))
      (-> (settle (update w :added (fn [xs] (filterv #(not= id (:id %)) xs))) i (str "Solved by " (if (= :you by) "you" (label by))) []))
      (place w id {:column :review :solved? true}))))

(defn agree [w {:keys [id who] :as i} by]
  (-> (tell w i by {:did? true :text "agreed that it is solved"})
      (update :added (fn [xs] (filterv #(not= id (:id %)) xs)))
      (settle i (str "Solved by " (if who (label who) "someone") ", confirmed by " (if (= :you by) "you" (label by))) [])))

(defn reopen [w {:keys [id] :as i} by reason]
  (-> (tell w i by {:did? true :text (str "said it is not solved yet: " reason)}) (place id {:column :doing :solved? nil})))

(defn give-meaning "What a signal turns into. The signal keeps what became of it." [w id [label {:keys [party issue]}]]
  (cond-> (update w :signals (fn [ss] (mapv #(if (= id (:id %)) (assoc % :became label) %) ss)))
    party (assoc-in [:leads (:id party)] party)
    issue (update :added conj (assoc issue :id [:signal id] :why (:text (some #(when (= id (:id %)) %) (:signals w)))))))

(defn relations
  "Parties beyond the boundary of `view`, with what is open on both sides."
  [w view]
  (let [known (when (contains? (inside view) :studio) (when (:offer w) {:birke []}))]
    (->> (seen w view)
         (group-by #(if (= :in (direction view %)) (:from %) (:to %)))
         (merge known (when (contains? (inside view) :studio) (into {} (map (fn [id] [id []])) (keys (:leads w)))))
         (map (fn [[id cs]]
                (let [money (fn [d] (reduce + (keep :qty (filter #(= d (direction view %)) cs))))]
                  {:id id :name (or (get-in w [:leads id :name]) (label id))
                   :group (or (get-in w [:leads id :group]) (get-in parties [id :group]) "Inside the company")
                   :open (sort-by #(due w %) cs) :in (money :in) :out (money :out)
                   :late (some #(neg? (due w %)) cs)})))
         (sort-by (juxt #(.indexOf ["Customers" "Possible customers" "Suppliers" "People" "Authorities" "Inside the company"] (:group %)) :name)))))
