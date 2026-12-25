(ns is.simm.desktop.environment.timeline-test
  "The graph of futures: what makes a proposal, and what approving, settling and combining do."
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.environment.sim :as sim]
            [is.simm.desktop.environment.timeline :as tl]
            [is.simm.desktop.environment.world :as w]))

(def world (assoc w/start :graph tl/start))
(defn- changes [world id] (mapv :change (tl/path (tl/graph world) (:heads (tl/branch world id)))))
(defn- kind [world id] (tl/kind world (tl/branch world id)))
(defn- names [world] (map :id (:branches (tl/graph world))))

(deftest what-a-branch-is
  (is (= {:steady :proposal :grow :proposal :grow-ill :scenario :juniper :scenario} (into {} (map (juxt identity #(kind world %))) (names world))))
  (is (= [[:accept] [:hours nil 2] [:ill]] (changes world :grow-ill)) "a branch on a branch has its steps too")
  (testing "one assumption makes a scenario"
    (is (= :scenario (kind (tl/extend-branch world :steady [:ill] :x) :steady)))
    (is (= :proposal (kind world :steady)))))

(deftest approving
  (testing "a scenario cannot be approved" (is (nil? (tl/approve world :juniper))))
  (let [after (tl/approve world :grow)]
    (is (= [nil 7] [(:offer after) (:hours after)]) "its decisions are taken on the present")
    (is (= [:steady :grow-ill :juniper] (names after)))
    (is (= [[:ill]] (changes after :grow-ill)) "what was built on it goes on from the present")
    (is (= (:world (tl/replay world [:c1])) (-> (:world (tl/replay after [:c1])) (assoc :graph (:graph world)) (dissoc :requests))) "and leads to the same future"))
  (testing "a step the present has already is not taken twice"
    (let [w1 (tl/fork world {:id :copy :name "" :by :you} [] [[:hours nil 2] [:credit nil 200]]) after (tl/approve (tl/approve w1 :grow) :copy)]
      (is (= [7 320] [(:hours after) (:credit after)]))))
  (testing "the present may have moved on by itself"
    (is (= [[:accept]] (mapv :change (:skipped (tl/replay (w/apply-change world [:decline]) [:b2])))))))

(deftest needing-others
  (let [plan (tl/fork world {:id :plan :name "Plan" :by :you} [] [[:credit nil 200] [:hours nil 2]]) asked (tl/approve plan :plan) step [:plan 1]
        requests (fn [w] (filter :request (w/issues w :harbor))) status #(tl/status % (tl/branch % :plan))]
    (testing "after our yes it waits, and nothing has taken effect"
      (is (= [:waiting 120 5] [(status asked) (:credit asked) (:hours asked)]))
      (is (= [["Noor has to agree: Noor works 2 more hours a day" :waiting :noor]] (map (juxt :title :column :who) (requests asked))))
      (is (nil? (tl/approve asked :plan)) "it is approved once"))
    (testing "their yes makes all of it real"
      (let [after (tl/answer asked step true)]
        (is (= [320 7 nil []] [(:credit after) (:hours after) (tl/branch after :plan) (requests after)]))
        (is (some #(= "Noor agreed" (:how %)) (:closed after)))))
    (testing "their no stops all of it, until the step is taken out"
      (let [after (tl/answer asked step false) rest (tl/drop-step after :plan step :new)]
        (is (= [:declined 120] [(status after) (:credit after)]))
        (is (= ["Noor said no: Noor works 2 more hours a day"] (map :title (requests after))))
        (is (= [:proposal []] [(status rest) (requests rest)]) "the rest needs our yes again")
        (is (= 320 (:credit (tl/approve rest :plan))))))
    (testing "a changed plan, or one taken back, is no longer approved"
      (is (= [:proposal []] ((juxt status requests) (tl/extend-branch asked :plan (tl/rule :remind) :more))))
      (is (= [:proposal []] ((juxt status requests) (tl/take-back asked :plan)))))
    (testing "an answer holds in every branch with that step"
      (let [two (-> plan (tl/fork {:id :other :name "" :by :you} [step] [(tl/rule :remind)]) (tl/approve :plan) (tl/approve :other)) after (tl/answer two step true)]
        (is (= [7 320 #{:remind} nil] [(:hours after) (:credit after) (:rules after) (tl/branch after :other)]))))
    (testing "who proposed a step has agreed to it" (is (= 7 (:hours (tl/approve world :grow)))))
    (testing "an issue is solved once the others agreed"
      (let [i (first (filter #(= :hosting (:id %)) (w/issues world :harbor)))
            asked (-> (tl/fork world {:id :plan :name "Ask for 14 more days" :by :you :solves (select-keys i [:id :title :room])} [] [[:later :hosting 14]]) (tl/approve :plan))
            of (fn [w] (some #(when (= :hosting (:id %)) %) (w/issues w :harbor)))]
        (is (= [:waiting "Waiting for Cedar Hosting to agree."] ((juxt :column :note) (of asked))))
        (is (= [:todo nil] ((juxt :column :note) (of (tl/take-back asked :plan)))))
        (is (= [:todo "Cedar Hosting said no to: Pay hosting 14 days later"] ((juxt :column :note) (of (tl/answer asked [:plan 0] false)))))
        (is (nil? (of (tl/answer asked [:plan 0] true))))))))

(deftest from-scenario-to-proposal
  (let [after (tl/decisions world :juniper {:id :new :name "" :by :you})]
    (is (= [[[:later :hosting 14]] :proposal] [(changes after :new) (kind after :new)]))
    (is (= [[:never :inv14] [:later :hosting 14]] (changes after :juniper)) "the scenario stays"))
  (testing "steps before the assumption stay shared"
    (is (= [:b2] (:heads (tl/branch (tl/decisions world :grow-ill {:id :new :name "" :by :you}) :new))))))

(deftest settling-assumptions
  (testing "it happened"
    (let [after (tl/settle world :d1 true)]
      (is (= [:proposal [[:later :hosting 14]]] [(kind after :juniper) (changes after :juniper)]) "what remains is ours to decide")
      (is (= 999 (get-in after [:asked :inv14])))
      (is (= "Happened: Juniper never pays invoice 014" (last (:log after))))))
  (testing "it did not"
    (let [after (tl/settle world :d1 false)]
      (is (= [:ruled-out :proposal] [(kind after :juniper) (kind after :grow)]))
      (is (nil? (tl/approve after :juniper))))))

(deftest changing-branches
  (let [after (tl/drop-step world :grow-ill :b1 :new)]
    (is (= [[:hours nil 2] [:ill]] (changes after :grow-ill)))
    (is (= [[:accept] [:hours nil 2]] (changes after :grow)) "a shared step is only gone from the one branch"))
  (testing "combining"
    (let [new {:id :both :name "" :by :you} both (:world (tl/combine world (tl/branch world :steady) (tl/branch world :grow) new))]
      (is (= [(tl/rule :remind) (tl/rule :deposit) [:accept] [:hours nil 2]] (changes both :both)))
      (is (= 2 (count (:edges (last (tl/layout both))))) "drawn where the two meet"))
    (let [paid (tl/fork world {:id :paid :name "" :by :you} [] [[:ask :inv14 5]])]
      (is (:why (tl/combine paid (tl/branch paid :paid) (tl/branch paid :juniper) {:id :both})) "an invoice cannot be paid and never be paid")))
  (testing "only possible steps are offered"
    (is (not-any? #{[:accept] [:hours nil 2]} (tl/options world [:b2])))
    (is (not-any? #{[:ask :inv14 5]} (tl/options world [:d1])))))

(deftest drawing
  (let [lanes (tl/layout world) steps (mapcat :steps lanes)]
    (is (= 7 (count steps) (count (distinct (map :id steps)))) "each step is drawn once")
    (is (every? (fn [[a b]] (< (:day a) (:day b))) (mapcat :edges lanes)) "time goes to the right")
    (is (every? #(<= (:day %) (:at %)) steps))
    (is (= [2 3] (map :lane (first (:edges (nth lanes 2))))) "the branch on Grow starts on its lane"))
  (testing "work takes its days from the runs"
    (let [{:keys [work] :as result} (sim/simulate world (sim/assume nil :average) 40) rows (into {} (tl/bars world result :harbor))]
      (is (every? (fn [{:keys [from to late-to]}] (<= from to late-to)) (vals work)))
      (is (= #{:m2} (set (keys work))))
      (is (:mark? (first (rows :noor)))))))

(deftest a-reminder-is-ours-to-send
  (let [after (w/apply-change world [:remind :inv14]) day #(w/arrives % :likely (get-in % [:commitments :inv14]))]
    (is (< 0 (day after) (day world)))
    (is (= :decision (tl/kind-of [:remind :inv14])))
    (is (= :assumption (tl/kind-of [:ask :inv14 5])))))

(deftest waiting-for-a-condition
  (let [hire (tl/fork world {:id :hire :name "Hire" :by :you} [] [[:hire]]) step [:hire 0]
        later (tl/wait-for hire :hire step :signed :s1) approved (tl/approve later :hire) plan {:if :signed :change [:hire]}
        a (sim/assume {} :average) run #(sim/simulate % a 60)]
    (is (= [[:when :signed [:hire]]] (changes later :hire)))
    (is (= "If at least 60,000 of work is signed by 31 January: hire a second developer" (w/text (first (changes later :hire)))))
    (is (= :proposal (kind later :hire)) "a decision for later is still ours to take")
    (is (= [[:hire]] (changes (tl/wait-for later :hire (:id (first (tl/path (tl/graph later) (:heads (tl/branch later :hire))))) nil :s2) :hire)))
    (testing "approved, it is agreed and not yet done"
      (is (= [[plan] nil nil] [(:plans approved) (:hired approved) (tl/branch approved :hire)]))
      (is (= [true []] ((juxt :hired :plans) (w/come-true approved plan true))))
      (is (= [nil []] ((juxt :hired :plans) (w/come-true approved plan false)))))
    (testing "it is done in the futures where the condition holds, and only there"
      (let [ends (fn [w] (map #(vector (:fired %) (:hire-from %)) (map #(sim/play w a %) (range 60)))) share (get-in (run approved) [:fires plan])]
        (is (< 0 share 1))
        (is (every? (fn [[fired from]] (= (some? (seq fired)) (some? from))) (ends approved)))
        (is (every? #(<= 14 (second %) 52) (filter second (ends approved))))
        (is (every? (fn [i] (let [w (sim/play approved a i)] (or (seq (:fired w)) (= (:balance w) (:balance (sim/play world a i)))))) (range 60)) "where it does not, nothing changes")
        (is (= 1.0 (get-in (run (-> (w/apply-change world [:keep :inv14]) (assoc :plans [{:if :paid :change [:hire]}]))) [:fires {:if :paid :change [:hire]}])))))
    (testing "a yes to the plain decision is not a yes to the conditional one"
      (let [plan (tl/wait-for (tl/fork world {:id :p :name "" :by :noor} [] [[:hours nil 2]]) :p [:p 0] :unpaid :s3)]
        (is (= [nil :noor] [(tl/needs (first (tl/path (tl/graph (tl/fork world {:id :p :by :noor} [] [[:hours nil 2]])) [[:p 0]])))
                            (tl/needs (first (tl/path (tl/graph plan) (:heads (tl/branch plan :p)))))]))))))
