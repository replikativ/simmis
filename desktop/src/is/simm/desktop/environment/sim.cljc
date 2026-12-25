(ns is.simm.desktop.environment.sim
  "DRAFT. The made-up company as a model that can be run many times.

   Assumptions are measured from past records, or marked as guesses. A run
   draws everything uncertain from them. Every plan is run on the same draws,
   so a difference between two plans comes from the plans and not from luck."
  (:require [is.simm.desktop.environment.world :as w]))

;; Past records of the made-up company, oldest first

(def invoices
  [[:older 5] [:older 12] [:larch 0] [:older 3] [:juniper 14] [:older 18] [:older 9] [:larch -1]
   [:juniper 21] [:older 1] [:older 22] [:juniper 29] [:larch 2] [:older 7] [:juniper 36]])
(def projects "Hours estimated, hours it took, and the price."
  [[70 77 14000] [40 52 9000] [90 86 18000] [60 84 11000] [80 92 19000] [55 60 12000]])
(def signed-per-month [2 1 3 2 1 2])

(defn mean [xs] (/ (reduce + xs) (double (count xs))))
(defn sd [xs] (if (< (count xs) 2) 0.0
                (let [m (mean xs)] (Math/sqrt (/ (reduce + (map #(let [d (- % m)] (* d d)) xs)) (dec (count xs)))))))

(defn- guess [id label unit value spread] {:id id :label label :unit unit :value value :spread spread :guess? true :from "Guess"})
(defn- measured [id label unit xs from] {:id id :label label :unit unit :value (mean xs) :spread (sd xs) :from from})

(def ways {:on-time "Everyone pays on time" :average "The average so far" :latest "Like the last time"})

(defn- rms [xs] (if (seq xs) (Math/sqrt (mean (map #(* % %) xs))) 0.0))
(defn forecast "How late the next one will be, from the ones before it."
  [method xs]
  (case method
    :on-time {:value 0.0 :spread 3.0}
    :average {:value (mean xs) :spread (max 3 (sd xs))}
    :latest {:value (double (last xs)) :spread (max 3 (rms (map - (rest xs) xs)))}))

(defn- lateness [method id label who from]
  (merge {:id id :label label :unit "days" :from from}
         ;; one person's habit can move; many people's last invoice says little
         (forecast (if (and (= method :latest) (= who :older)) :average method) (map second (filter #(= who (first %)) invoices)))))

(defn assumptions [method]
  [(lateness method :juniper "Juniper pays late by" :juniper "4 invoices")
   (lateness method :larch "Larch pays late by" :larch "3 invoices")
   (lateness method :others "New customers pay late by" :older "8 invoices from past customers")
   (measured :projects "New projects a month" "" signed-per-month "6 months")
   (measured :size "Price of a project" "CAD" (map peek projects) "6 projects")
   (measured :rate "Hours for each 1,000 of price" "h" (map (fn [[e _ p]] (/ (* 1000.0 e) p)) projects) "6 projects")
   (measured :overrun "Work takes, compared to the estimate" "×" (map (fn [[e a]] (/ a (double e))) projects) "6 projects")
   (guess :reminder "A reminder shortens the delay by" "%" 40 0)
   (guess :lost "Customers lost by asking for a deposit" "%" 10 0)
   (guess :overtime "An extra hour from Noor costs" "CAD" 45 0)
   (guess :wage "A second developer costs a month" "CAD" 4800 0)])

(def rules
  {:remind "Send reminders before invoices are due"
   :deposit "Ask new customers for 30% up front"
   :capacity "Take new work only when there are hours for it"})

;; Chance: each draw is addressed by its run and what it is for, so plans that
;; differ in one respect still meet the same customers and the same surprises

(defn- times32 [a b] #?(:clj (unchecked-multiply-int (unchecked-int a) (unchecked-int b)) :cljs (js/Math.imul a b)))
(defn- shift [h n] #?(:clj (unsigned-bit-shift-right (bit-and (long h) 0xffffffff) n) :cljs (unsigned-bit-shift-right h n)))
(defn- mix [h]
  (let [h (times32 (bit-xor h (shift h 16)) 0x85ebca6b) h (times32 (bit-xor h (shift h 13)) 0xc2b2ae35)]
    (bit-xor h (shift h 16))))
(defn- draw [run k] (/ (+ 0.5 (shift (mix (bit-xor (mix (times32 (inc run) 0x9e3779b1)) (mix (hash k)))) 0)) 4294967296.0))
(defn- normal [run k m s]
  (+ m (* s (Math/sqrt (* -2 (Math/log (draw run [k 0])))) (Math/cos (* 6.283185307 (draw run [k 1]))))))

(def horizon 90)

(defn- leads [run {:keys [projects size rate]}]
  (loop [k 0 day 0 out []]
    (let [day (+ day (* (/ 30 (max 0.05 (:value projects))) (- (Math/log (draw run [:gap k])))))]
      (if (> day horizon) out
        (let [price (max 3000 (normal run [:size k] (:value size) (:spread size)))]
          (recur (inc k) day (conj out {:k k :day (long day) :price price
                                        :hours (* price 0.001 (max 1 (normal run [:rate k] (:value rate) (:spread rate))))})))))))

(def ^:private monthly
  [[34 2150 "Hosting"] [65 2150 "Hosting"] [53 4100 "Payroll deductions"] [84 4100 "Payroll deductions"]
   [69 14500 "Salaries"] [70 3200 "Rent"]])

;; The company day by day. Rules, plans and assistants all decide on the same
;; state through the same few actions. :pays and :left hold what nobody in the
;; company can know yet; `known` in the trial leaves them out.

(def names ["Aster Foods" "Bram & Co" "Coast Tools" "Delta Print" "Elm Clinic" "Fjord Gear" "Gale Media" "Hollis Parts" "Iris Labs" "Jura Bikes"])

(defn- lateness-of [{:keys [run assumed]} id who]
  (let [{:keys [value spread]} (assumed (if (#{:juniper :larch} who) who :others))] (normal run [:late id] value spread)))

(defn- owed [state {:keys [id who due] :as r}]
  (update state :receivables conj (assoc r :pays (or (:pays r) (+ due (lateness-of state id who))))))

(defn- effort [{:keys [run assumed]} id hours]
  (* hours (max 0.6 (normal run [:over id] (:value (assumed :overrun)) (:spread (assumed :overrun))))))

(defn remind "One reminder shortens what is left of a delay. More change nothing." [state id]
  (let [share (- 1 (/ (:value ((:assumed state) :reminder)) 100.0))]
    (-> (update state :receivables
                (fn [rs] (mapv (fn [{:keys [due pays reminded] :as r}]
                                 (if (or (not= id (:id r)) reminded) r
                                   (assoc r :reminded (:day state)
                                          :pays (if (> pays due) (max (inc (:day state)) (+ due (* share (- pays due)))) pays)))) rs)))
        (update :reminders inc))))

(defn accept "Takes an offer, with 30% up front if asked. The customer may then go elsewhere." [state id deposit?]
  (if-let [{:keys [who price hours up-front terms days]} (some #(when (= id (:id %)) %) (:offers state))]
    (let [{:keys [run day assumed]} state
          state (update state :offers (fn [os] (filterv #(not= id (:id %)) os)))
          deposit (cond up-front up-front deposit? (* 0.3 price) :else 0)]
      (if (and deposit? (not up-front) (< (draw run [:lost id]) (/ (:value (assumed :lost)) 100.0)))
        (update state :lost conj who)
        (-> (cond-> state (pos? deposit) (owed {:id [id :deposit] :who who :what "Deposit" :amount deposit :due (+ day 5) :pays (+ day 5)}))
            (update :queue conj {:id id :who who :what (str "Project for " who) :estimate hours :left (effort state id hours)
                                 :due (+ day (or days 45)) :ready day :then [{:id [id :rest] :who who :what "Project, final payment" :amount (- price deposit) :after (or terms 14)}]})
            (update :signs conj [day price]))))
    state))

(defn decline [state id] (update state :offers (fn [os] (filterv #(not= id (:id %)) os))))
(defn extra [state on?] (assoc state :extra (if on? 2 0)))
(defn buy-credit [state n] (-> state (update :credit + n) (update :money - n)))

(defn hire "Starts two weeks later." [state] (update state :hire-from #(or % (+ 14 (:day state)))))

(defn- holds? [{:keys [world day money base signs paid receivables]} condition]
  (and (<= day (get-in w/conditions [condition :day]))
       (case condition
         :signed (>= (+ base (reduce + 0 (map second signs))) 60000)
         :paid (or (contains? (:done world) :inv14) (some #(= :inv14 (:id %)) paid))
         :unpaid (and (= day (get-in w/conditions [:unpaid :day])) (some #(= :inv14 (:id %)) receivables))
         :low (< money 5000))))
(defn- carry-out [state [kind id n]]
  (case kind
    :hire (hire state) :hours (assoc state :planned n) :credit (buy-credit state n) :remind (remind state id) :rule (update state :rules conj id)))
(defn- agreed-plans "Decisions agreed for the case that something holds take effect on the day it does." [state]
  (reduce (fn [s {:keys [change] :as plan}]
            (if (holds? s (:if plan)) (-> (carry-out s change) (update :plans (partial remove #{plan})) (update :fired conj plan)) s))
          state (:plans state)))

(defn begin "Day 0 of one future." [world assumed run]
  (let [in (w/inside :harbor) open (w/open world) opens (into {} (map (juxt :id identity)) open)
        name-of #(if (#{:juniper :larch} %) % (w/label %))
        pays (for [{:keys [does from to after] :as c} open
                   :when (and (= :pay does) (not (contains? opens after)) (not= (contains? in from) (contains? in to)))] c)
        state {:run run :assumed assumed :world world :day 0 :money (reduce + (vals (:levels world)))
               :credit (:credit world) :burn (normal run :burn (:burn world) 3) :hours 5 :planned (max 0 (- (:hours world) 5)) :ill (:ill world) :extra 0
               :receivables [] :queue [] :offers [] :signs [] :done {} :balance [] :lost [] :extra-days 0 :reminders 0
               :base (w/signed world) :rules (:rules world #{}) :plans (:plans world) :fired [] :coming (sort-by :day (into (map-indexed (fn [i o] (assoc o :k (+ 6 i))) (:rush world)) (leads run assumed)))}
        state (reduce (fn [s {:keys [id from what qty] :as c}]
                        (owed s (cond-> {:id id :who (name-of from) :what what :amount qty :due (w/due world c)}
                                  ;; work starts when it is paid, for a plan as for an assistant
                                  (:at-signing? c) (assoc :pays (w/due world c))
                                  (get-in world [:asked id]) (assoc :pays (let [d (get-in world [:asked id])] (if (< d 900) (normal run [:late id] d 2) d))))))
                      (cond-> state (:hired world) hire) (filter #(contains? in (:to %)) pays))]
    (-> (reduce remind state (:reminded world)) (assoc :reminders 0)
        (assoc :payables (vec (concat (for [[day n what] monthly] {:day day :amount n :what what})
                                      (for [c pays :when (contains? in (:from c))] {:day (max 0 (w/due world c)) :amount (:qty c) :what (:what c) :tax? (= :cra (:to c))})))
               :queue (vec (for [{:keys [id hours after to what] :as c} open :when hours]
                             {:id id :who (w/label to) :what what :estimate hours :left (effort state id hours) :due (w/due world c)
                              :ready (if-let [b (opens after)] (max 0 (+ (max 0 (w/due world b)) (normal run [:ready id] 3 2))) 0)
                              :then (vec (for [p open :when (= id (:after p))] {:id (:id p) :who (name-of (:from p)) :what (:what p) :amount (:qty p) :after 7}))}))
               :offers (if-let [o (:offer world)]
                         [{:id :pilot :who (w/label (:with o)) :price 22000 :hours 45 :up-front 6600 :until (:expires o) :days 20}] [])))))

(defn- arrive [{:keys [day coming] :as state}]
  (let [[new coming] (split-with #(<= (:day %) day) coming)]
    (-> (assoc state :coming coming)
        (update :offers into (map (fn [{:keys [k price hours]}] {:id (keyword (str "offer-" (inc k))) :who (nth names (mod k 10)) :price price :hours hours :until (+ day 10)})) new))))

(defn extra-today "Extra hours asked for this week, or planned until the end of January." [{:keys [day extra planned]}]
  (max extra (if (<= day 38) planned 0)))
(defn- hired? [{:keys [day hire-from]}] (and hire-from (> day hire-from)))
(defn hours-today [{:keys [day hours ill] :as state}]
  (+ (if (hired? state) 5 0)
  (if (and ill (<= (:from ill) day (dec (:until ill)))) (- hours (:hours ill)) (+ hours (extra-today state)))))

(defn- labour [{:keys [day queue] :as state}]
  (loop [left (hours-today state) queue (sort-by :due queue) kept [] finished []]
    (if (or (empty? queue) (<= left 0))
      (reduce (fn [s t] (reduce (fn [s r] (owed s (assoc r :due (+ day (:after r))))) (assoc-in s [:done (:id t)] [day (:due t) (:began t day)]) (:then t)))
              (assoc state :queue (into (vec kept) queue)) finished)
      (let [t (first queue)]
        (cond (> (:ready t) day) (recur left (rest queue) (conj kept t) finished)
              (<= (:left t) left) (recur (- left (:left t)) (rest queue) kept (conj finished t))
              :else (recur 0 (rest queue) (conj kept (-> (update t :left - left) (update :began #(or % day)))) finished))))))

(defn tick "One day. `decide` acts on the state after the day's offers are in." [state decide]
  (let [{:keys [day] :as state} (labour (decide (agreed-plans (arrive state))))
        paid? #(<= (:pays %) day)
        in (filter paid? (:receivables state)) out (filter #(= day (:day %)) (:payables state))
        extra (if (zero? (extra-today state)) 0 (max 0 (- (hours-today state) (if (hired? state) 5 0) (:hours state))))
        money (- (+ (:money state) (reduce + 0 (map :amount in))) (reduce + 0 (map :amount out)) (* extra (:value ((:assumed state) :overtime)))
                 (if (hired? state) (/ (:value ((:assumed state) :wage)) 30.0) 0))
        credit (- (:credit state) (:burn state))]
    (-> state
        (assoc :money money :credit (max 0 credit) :day (inc day))
        (update :paid (fnil into []) (map #(assoc % :on day)) in)
        (cond-> (and (neg? credit) (not (:credit-out state))) (assoc :credit-out day)
                (and (neg? money) (some :tax? out)) (assoc :tax-missed day)
                (pos? extra) (update :extra-days inc))
        (update :receivables #(vec (remove paid? %)))
        (update :offers #(vec (remove (fn [o] (<= (:until o) day)) %)))
        (update :balance conj money))))

(defn follow-rules "Answers offers and sends reminders by the rules in force." [{:keys [rules] :as state}]
  (let [state (if (:remind rules) (reduce remind state (map :id (remove :reminded (:receivables state)))) state)]
    (reduce (fn [s {:keys [id]}]
              (let [waiting (/ (reduce + (map :left (:queue s))) (:hours s))]
                (cond (= id :pilot) s
                      (and (:capacity rules) (> waiting 25)) (decline s id)
                      :else (accept s id (contains? rules :deposit)))))
            state (:offers state))))

(defn play "One future to the end, under the world's rules." [world assumed run]
  (nth (iterate #(tick % follow-rules) (begin world assumed run)) (inc horizon)))

(defn reached? [{:keys [world balance done signs base credit-out tax-missed]} {:keys [measure least until commitment]}]
  (case measure
    :cash (>= (reduce min (take (inc until) balance)) least)
    :done (or (contains? (:done world) commitment) (if-let [[day] (done commitment)] (<= day until) false))
    :sales (>= (+ base (reduce + 0 (keep (fn [[d n]] (when (<= d until) n)) signs))) least)
    ;; the returns are filed; the payments need money on the day
    :tax (nil? tax-missed)
    :credit (or (nil? credit-out) (> credit-out until))))

(defn assume
  "Assumptions by id, with the person's own values in place of the measured."
  [own method] (into {} (map (fn [{:keys [id] :as a}] [id (if-let [v (get own id)] (assoc a :value v :own? true) a)])) (assumptions method)))

(defn- at [sorted share] (nth sorted (min (dec (count sorted)) (long (* share (count sorted))))))

(defn simulate
  "Runs a world `n` times: the chance of each goal, the balance by day in a
   poor (1 in 10), middling and good future, and the lowest balance."
  ([world assumed n] (simulate world assumed n 0))
  ([world assumed n from]
   (let [runs (mapv #(play world assumed %) (range from (+ from n)))
         days (mapv (fn [day] (vec (sort (map #(nth (:balance %) day) runs)))) (range (inc horizon)))
         lows (vec (sort (map #(reduce min (:balance %)) runs)))
         ends (peek days)]
     {:n n
      :chance (into {} (for [g (w/measured (:goals world))]
                         [(:id g) (/ (count (filter #(reached? % g) runs)) (double n))]))
      :poor (mapv #(at % 0.1) days) :middle (mapv #(at % 0.5) days) :good (mapv #(at % 0.9) days)
      ;; when each task begins and ends, usually and in a slow future
      :work (into {} (for [id (distinct (mapcat (comp keys :done) runs)) :when (contains? (:commitments world) id)
                           :let [done (map #(get-in % [:done id]) runs) sorted (fn [i] (vec (sort (map #(if % (nth % i) horizon) done))))]]
                       [id {:from (at (sorted 2) 0.5) :to (at (sorted 0) 0.5) :late-to (at (sorted 0) 0.9)}]))
      ;; how often the condition of each agreed plan holds
      :fires (into {} (for [p (:plans world)] [p (/ (count (filter #(some #{p} (:fired %)) runs)) (double n))]))
      :broke (/ (count (filter neg? lows)) (double n))
      :end (at ends 0.5) :end-poor (at ends 0.1)})))

(defn score "Average chance over the goals. All goals count the same." [{:keys [chance]}]
  (if (seq chance) (mean (vals chance)) 0))

;; Plans: decisions made once, and rules for how to work

(defn with-plan [world {:keys [changes rules]}]
  (-> (reduce w/apply-change world (filter #(w/possible? world %) changes))
      (update :rules (fnil into #{}) rules)))

(def moves (into (mapv #(vector :changes %) (remove (comp w/events first) w/tries))
                 (map #(vector :rules %)) (keys rules)))

(defn improve
  "Looks for a better plan step by step: adds whatever helps most, and stops
   when nothing adds at least 2 points. The plan is chosen on one set of
   futures and must be judged on others."
  [world assumed n]
  (loop [plan {:changes #{} :rules #{}} best (score (simulate world assumed n 5000)) looked 1]
    (let [options (for [[kind x] moves
                        :when (and (not (contains? (kind plan) x)) (not (contains? (:rules world) x))
                                   (or (= kind :rules) (w/possible? world x)))
                        :let [p (update plan kind conj x)]]
                    [(score (simulate (with-plan world p) assumed n 5000)) p])
          looked (+ looked (count options))
          [value p] (when (seq options) (apply max-key first options))]
      (if (and value (>= (- value best) 0.02)) (recur p value looked)
        (assoc plan :looked looked)))))

;; An assistant's round through the board

(defn- may-propose?
  "An assistant can't report other people's work as done, or a payment as received."
  [w [kind id]] (or (not= kind :keep) (let [c (get-in w [:commitments id])] (and (= :pay (:does c)) (contains? (w/inside :harbor) (:from c))))))

(defn propose
  "The way to solve an issue that helps the goals most, with what it changes."
  [world assumed {:keys [options]}]
  (let [value #(score (simulate % assumed 100 7000)) now (value world)
        ways (for [[label changes] options :when (every? #(may-propose? world %) changes)]
               {:label label :changes changes :now now :then (value (reduce w/apply-change world changes))})]
    (when (seq ways) (apply max-key :then (reverse ways)))))

(defn work-through "Each issue an assistant is working on gets a proposal, or is handed back." [world assumed who]
  (reduce (fn [w {:keys [id column] :as i}]
            (if-not (and (= who (:who i)) (= :doing column)) w
              (if-let [p (propose world assumed i)] (w/place w id {:column :review :proposal p})
                (w/place w id {:column :todo :who nil :note "Vár found nothing it may do here."}))))
          world (w/issues world :harbor)))

(defn matters
  "How much the goals' average chance falls when one assumption turns out
   worse than expected, by its own spread."
  [world assumed n]
  (let [base (score (simulate world assumed n))]
    (->> (vals assumed)
         (map (fn [{:keys [id value spread guess?]}]
                (let [by (if guess? (* 0.5 value) spread)
                      worse (if (#{:projects :size :reminder} id) (max 0.05 (- value by)) (+ value by))]
                  [id (- base (score (simulate world (assoc-in assumed [id :value] worse) n)))])))
         (into {}))))

(defn track-record
  "Each past invoice, forecast by a method only from the invoices before it:
   the customer's own when there are two or more, otherwise everyone's."
  [method]
  (vec (for [i (range 3 (count invoices))
             :let [[who actual] (nth invoices i) before (take i invoices)
                   own (map second (filter #(= who (first %)) before))
                   own? (and (>= (count own) 2) (not (and (= method :latest) (= who :older))))
                   {:keys [value spread]} (forecast (if (or own? (= method :on-time)) method :average) (if (>= (count own) 2) own (map second before)))
                   half (* 1.28 spread)]]
         {:i i :who who :actual actual :expected value :low (- value half) :high (+ value half)
          :inside? (<= (- value half) actual (+ value half))})))

(defn grade [record]
  {:n (count record) :inside (count (filter :inside? record))
   :error (mean (map (fn [{:keys [actual expected]}] (let [d (- actual expected)] (max d (- d)))) record))})
