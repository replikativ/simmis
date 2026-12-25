(ns is.simm.desktop.environment.timeline
  "DRAFT. The real timeline and the futures that branch from it, as one graph.

   A step has parents and one change to the world. Its kind says where the
   change comes from: it :happened, it is a :decision we can take, or an
   :assumption about what others or the world will do. A branch is a name for
   the steps it ends with; two of them combine two futures.

   What a branch is follows from its steps. With only decisions it is a
   proposal and can be approved, which replays it on the present. With an
   assumption it is a scenario. Some decisions need somebody else's yes. An
   approved proposal waits until it has them all, and then takes effect as a
   whole, because it was only ever looked at as a whole. A decision can wait for
   a condition: it is agreed now and done if the condition comes true. A step has two times: the day it takes effect
   and the day somebody added it."
  (:require [is.simm.desktop.environment.sim :as sim]
            [is.simm.desktop.environment.world :as w]))

(defn rule [id] [:rule id (sim/rules id)])
(defn kind-of [[kind]] (if (w/events kind) :assumption :decision))
(defn condition "What a decision waits for, if anything." [[kind id]] (when (= :when kind) id))
(defn plain "The decision without its condition." [[kind _ change :as c]] (if (= :when kind) change c))
(defn may-wait? "Whether a decision can be agreed now for later." [change] (contains? #{:hire :hours :credit :remind :rule} (first (plain change))))

(def ^:private effect {:ill 7 :rush 7 :never 12 :ask 5 :later 3 :accept 1})
(defn- step [id parents change & [more]]
  (merge {:id id :parents (vec parents) :change change :kind (kind-of change) :day (if-let [c (condition change)] (min 38 (get-in w/conditions [c :day])) (get effect (first change) 0)) :made 0} more))

(def past "What happened before the draft begins."
  [{:day -20 :kind :happened :text "Milestone 1 delivered to Juniper Logistics"}
   {:day -12 :kind :decision :text "Noor starts on the sensor layout"}
   {:day -9 :kind :happened :text "Invoice 014 was due and not paid"}
   {:day -2 :kind :happened :text "Birke GmbH asked for a pilot"}])

(def start
  (let [steps [(step :a1 [] (rule :remind) {:made -3 :by :you}) (step :a2 [:a1] (rule :deposit) {:made -3 :by :you})
               (step :b1 [] [:accept] {:made -1 :by :noor}) (step :b2 [:b1] [:hours nil 2] {:made -1 :by :noor})
               (step :c1 [:b2] [:ill] {:by :you})
               (step :d1 [] [:never :inv14] {:made -1 :by :var}) (step :d2 [:d1] [:later :hosting 14] {:made -1 :by :var})]]
    {:steps (into {} (map (juxt :id identity)) steps)
     :branches [{:id :steady :name "Steady" :by :you :heads [:a2]} {:id :grow :name "Grow" :by :noor :heads [:b2]}
                {:id :grow-ill :name "Grow, but Noor falls ill" :by :you :heads [:c1]} {:id :juniper :name "Juniper is in trouble" :by :var :heads [:d2]}]}))

(defn graph [world] (:graph world))
(defn branch [world id] (some #(when (= id (:id %)) %) (:branches (graph world))))

(defn path "The steps between the real timeline and these heads, parents first." [{:keys [steps]} heads]
  (letfn [(visit [[seen out :as acc] id]
            (let [{:keys [parents real] :as s} (steps id)]
              (if (or (nil? s) real (seen id)) acc
                  (let [[seen out] (reduce visit [(conj seen id) out] parents)] [seen (conj out s)]))))]
    (second (reduce visit [#{} []] heads))))

(defn clash "Why a change cannot join these steps, or nil." [steps [kind id]]
  (let [has? (fn [& kinds] (some #(and (contains? (set kinds) (first (:change %))) (or (nil? id) (= id (second (:change %))))) steps))]
    (cond (and (= :ask kind) (has? :never)) "This branch assumes that the invoice is never paid."
          (and (= :never kind) (has? :ask)) "This branch assumes that the invoice is paid.")))

(defn- open? [world [kind id n :as change]]
  (case kind
    :when (and (open? world n) (not-any? #(= {:if id :change n} %) (:plans world)))
    :hours (= (:hours world) (:hours w/start))
    :rule (not (contains? (:rules world) id))
    :ill (nil? (:ill world)) :rush (nil? (:rush world))
    (w/possible? world change)))

(defn replay
  "The present with the steps of a branch taken on it, one after the other. A
   step the present has already, or that is no longer possible, is :skipped."
  [world heads]
  (reduce (fn [acc {:keys [change] :as s}]
            (if (open? (:world acc) change) (-> acc (update :world w/apply-change change) (update :steps conj s)) (update acc :skipped conj s)))
          {:world world :steps [] :skipped []} (path (graph world) heads)))

(defn kind "What a branch is: :proposal, :scenario, or :ruled-out once an assumption has proved wrong." [world {:keys [heads]}]
  (let [steps (path (graph world) heads)]
    (cond (some :wrong? steps) :ruled-out (some #(= :assumption (:kind %)) steps) :scenario :else :proposal)))

(defn options "Changes a branch could take as its next step." [world heads]
  (let [{after :world} (replay world heads) steps (path (graph world) heads)]
    (filterv #(and (open? after %) (not (clash steps %)) (not-any? (comp #{%} plain :change) steps)) (concat w/tries (map rule (keys sim/rules))))))

(defn- put-branch [world {:keys [id] :as b}]
  (update-in world [:graph :branches] (fn [bs] (if (some #(= id (:id %)) bs) (mapv #(if (= id (:id %)) b %) bs) (conj (vec bs) b)))))
(defn- put-step [world s] (assoc-in world [:graph :steps (:id s)] s))

(def ^:private whose {:hours :noor :accept :noor :later :cedar})
(defn agrees "Whose yes a decision needs besides ours: who gives their time, or is owed something." [change] (whose (first (plain change))))
(defn needs "Who still has to agree to a step. Whoever added it has." [{:keys [kind change by yes?]}]
  (when-let [who (and (= :decision kind) (not yes?) (agrees change))] (when (not= who by) who)))
(defn- needed "Steps of a branch that wait for a yes. What the present has already needs none." [world {:keys [heads]}]
  (filter needs (:steps (replay world heads))))

(defn status "What a branch is, or how far its approval is: :waiting for others, or :declined by one." [world {:keys [heads approved] :as b}]
  (let [kind (kind world b)]
    (cond (= :ruled-out kind) kind
          (some :no? (path (graph world) heads)) :declined
          ;; approval is for these steps, a changed branch needs a new one
          (and approved (= approved heads)) :waiting
          :else kind)))

(defn- with-requests "What others have been asked, where Issues finds it." [world]
  (assoc world :requests
         (into {} (for [b (:branches (graph world)) :let [status (status world b)] :when (and (:approved b) (#{:waiting :declined} status))
                        {:keys [id change no?] :as s} (if (= :waiting status) (needed world b) (filter :no? (path (graph world) (:heads b))))]
                    [id {:step id :who (agrees change) :what (w/text change) :branch (:id b) :name (:name b) :no? no?}]))))

(defn extend-branch [world id change new-id & [by]]
  (let [b (branch world id)]
    (-> world (put-step (step new-id (:heads b) change {:by (or by :you)})) (put-branch (assoc b :heads [new-id])) with-requests)))

(defn fork "A new branch that starts from `heads`, with changes on top. No heads means the present." [world {:keys [id] :as b} heads changes]
  (reduce (fn [world [i change]] (extend-branch world id change [id i] (:by b))) (put-branch world (assoc b :heads (vec heads))) (map-indexed vector changes)))

(defn combine "A branch with the steps of two, or why there cannot be one." [world a b new]
  (let [mine (path (graph world) (:heads a)) theirs (path (graph world) (:heads b))]
    (if-let [why (some #(clash mine (:change %)) theirs)] {:why why}
      {:world (put-branch world (assoc new :heads (vec (distinct (concat (:heads a) (:heads b))))))})))

(defn- edited
  "Heads that end in the same steps, each as `f` returns it, or without it for
   nil. Steps after a changed one are new steps, since they now follow
   something else; what comes before stays shared."
  [world heads f new-id]
  (let [found (atom {}) added (atom []) steps (:steps (graph world))]
    (letfn [(kept [id]
              (or (get @found id)
                  (let [{:keys [parents real] :as s} (steps id)
                        out (cond real [id]
                                  (nil? (f s)) (vec (distinct (mapcat kept parents)))
                                  :else (let [ps (vec (distinct (mapcat kept parents))) s' (f s)]
                                          (if (and (= ps parents) (= s s')) [id]
                                              (let [s (assoc s' :id [new-id id] :parents ps :from id)] (swap! added conj s) [(:id s)]))))]
                    (swap! found assoc id out) out)))]
      (let [heads (vec (distinct (mapcat kept heads)))]
        {:heads heads :world (reduce put-step world @added)}))))
(defn without "Heads that end in the same steps except those `drop?` picks." [world heads drop? new-id] (edited world heads #(when-not (drop? %) %) new-id))

(defn wait-for "Makes a decision of a branch wait for a condition, or for nothing. It is another decision then, so a yes to it has to be given again."
  [world id step-id condition new-id]
  (let [b (branch world id)
        {:keys [heads world]} (edited world (:heads b)
                                      (fn [{:keys [change] :as s}]
                                        (if (not= step-id (:id s)) s
                                            (let [change' (plain change) change' (if condition [:when condition change'] change')]
                                              (if (= change change') s (step (:id s) (:parents s) change' {:made 0 :by :you}))))) new-id)]
    (with-requests (put-branch world (assoc b :heads heads)))))

(defn drop-step [world id step-id new-id]
  (let [b (branch world id) {:keys [heads world]} (without world (:heads b) #(= step-id (:id %)) new-id)] (with-requests (put-branch world (assoc b :heads heads)))))

(defn decisions "A new branch with what we can do in a scenario, without what it assumes." [world id {new-id :id :as new}]
  (let [{:keys [heads world]} (without world (:heads (branch world id)) #(= :assumption (:kind %)) new-id)] (put-branch world (assoc new :heads heads))))

(defn- tidy "Branches that say nothing beyond the present any more go away." [world]
  (update-in world [:graph :branches] (partial filterv #(seq (path (graph world) (:heads %))))))

(defn- reopened "An issue whose plan is withdrawn needs a decision again." [world {:keys [solves approved]}]
  (cond-> world (and solves approved) (w/place (:id solves) {:column :todo :note nil})))
(defn remove-branch [world id] (with-requests (update-in (reopened world (branch world id)) [:graph :branches] (partial filterv #(not= id (:id %))))))

(defn- made-real [world ids kind] (reduce (fn [world id] (update-in world [:graph :steps id] assoc :real true :kind kind)) world ids))

(defn- request-issue [who {:keys [id change]}]
  {:id [:request id] :title (str (w/label who) " has to agree: " (w/text change)) :room (or (w/room-of who) :office)})

(defn- commit "Takes a proposal's decisions on the present. Other branches continue from there." [world {:keys [id name heads solves]}]
  (let [ids (map :id (path (graph world) heads))]
    (-> (:world (replay world heads)) (made-real ids :decision) (update-in [:graph :branches] (partial filterv #(not= id (:id %)))) tidy
        (cond-> solves (w/settle solves name [])))))

(defn- commit-ready [world]
  (if-let [b (some #(when (and (= :waiting (status world %)) (empty? (needed world %))) %) (:branches (graph world)))]
    (recur (commit world b)) (with-requests world)))

(defn approve
  "Our yes to a proposal. It takes effect once everybody else it needs agrees too."
  [world id]
  (let [b (branch world id)]
    (when (and (= :proposal (status world b)) (seq (path (graph world) (:heads b))))
      (let [asked (needed world b) world (put-branch world (assoc b :approved (:heads b)))]
        (commit-ready (cond-> (reduce (fn [w s] (w/tell w (request-issue (needs s) s) :you {:did? true :text (str "asked " (w/label (needs s)) ": " (w/text (:change s)) "?")})) world asked)
                        (and (seq asked) (:solves b)) (w/place (:id (:solves b)) {:column :waiting :proposal nil :note (str "Waiting for " (w/label (needs (first asked))) " to agree.")})))))))

(defn take-back "Withdraws our yes, as long as nothing took effect." [world id]
  (with-requests (put-branch (reopened world (branch world id)) (dissoc (branch world id) :approved))))

(defn answer "Somebody agrees to a step or not. An answer holds in every branch with that step." [world step-id yes?]
  (let [{:keys [change] :as s} (get-in world [:graph :steps step-id]) who (agrees change) i (request-issue who s)
        world (-> (assoc-in world [:graph :steps step-id (if yes? :yes? :no?)] true)
                  (w/tell i who {:did? true :text (if yes? "agreed" "said no")}))]
    (if yes?
      (commit-ready (update world :closed conj (assoc i :id [:closed (count (:closed world))] :was (:id i) :column :done :how (str (w/label who) " agreed"))))
      (with-requests (reduce (fn [w {:keys [solves] :as b}]
                               (cond-> w (and solves (:approved b) (some #(= step-id (:id %)) (path (graph w) (:heads b))))
                                 (w/place (:id solves) {:column :todo :note (str (w/label who) " said no to: " (w/text change))})))
                             world (:branches (graph world)))))))

(defn settle "An assumption is no longer one: it happened, or it proved wrong." [world step-id happened?]
  (let [{[kind id :as change] :change} (get-in world [:graph :steps step-id])]
    (if happened?
      (-> (w/apply-change world (if (= :ask kind) [:keep id] change))
          (cond-> (w/events kind) (update :log conj (str "Happened: " (w/text change))))
          (made-real [step-id] :happened) tidy with-requests)
      (with-requests (assoc-in world [:graph :steps step-id :wrong?] true)))))

;; Drawing

(def ^:private gap 4)
(defn layout
  "Where the graph is drawn: {:lanes [{:id :lane :from :steps :end}]}. Each step
   is drawn once, on the lane of the first branch that has it, not before the
   day it takes effect and after its parents. `:from` lists where the lane's
   line comes from: a step on another lane, or the present."
  [world]
  (let [g (graph world)]
    (loop [[b & more] (:branches g) at {} lane 1 out []]
      (if (nil? b) out
        (let [steps (remove #(contains? at (:id %)) (path g (:heads b)))
              place (fn [at id] (or (at id) {:lane 0 :day 0}))
              at' (reduce (fn [at {:keys [id parents day]}]
                            (let [before (map #(:day (place at %)) parents) left (reduce max 0 before)
                                  beside (reduce max 0 (map :day (filter #(= lane (:lane %)) (vals at))))]
                              (assoc at id {:lane lane :day (max day (+ gap (max left beside)))})))
                          at steps)
              edges (distinct (mapcat (fn [{:keys [id parents]}] (for [p (or (seq parents) [nil])] [(place at' p) (assoc (at' id) :id id)])) steps))
              last-day (reduce max 0 (map #(:day (place at' %)) (:heads b)))
              ;; Two futures meet where the lane begins.
              edges (if (seq steps) edges (map (fn [h] [(place at' h) {:lane lane :day (+ gap last-day)}]) (or (seq (:heads b)) [nil])))]
          (recur more at' (inc lane)
                 (conj out (assoc b :lane lane :steps (mapv #(assoc % :at (:day (at' (:id %)))) steps) :edges (vec edges)
                                  :end (if (seq steps) (reduce max (map #(:day (at' (:id %))) steps)) (+ gap last-day))))))))))

(defn bars
  "Who does what until when: [[who [{:id :what :from :to :late-to :due}]]]. Work
   takes its days from simulated futures, everything else is a mark on the day
   it is expected."
  [world {:keys [work]} view]
  (let [in (w/inside view)]
    (->> (w/open world)
         (filter #(and (not= :pay (:does %)) (or (in (:from %)) (in (:to %)))))
         (map (fn [{:keys [id from what] :as c}]
                (let [day (max 0 (w/arrives world :likely c))]
                  (merge {:id id :who from :what what :due (w/due world c)}
                         (or (get work id) {:from day :to day :late-to day :mark? true})))))
         (group-by :who)
         (sort-by (comp #(.indexOf [:studio :you :noor :lab :var :harbor] %) key))
         (mapv (fn [[who xs]] [who (vec (sort-by (juxt :from :to) xs))])))))
