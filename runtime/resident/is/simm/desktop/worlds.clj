(ns is.simm.desktop.worlds
  "Experiment. Shared worlds that people and agents write as files of a Memory.

   `town.model.clj` holds the rules, `town.scene.js` beside it draws them. The
   rules are three pure functions, evaluated in an interpreter without host
   access:

     (init {:keys [random]})              => state
     (step state inputs {:keys [dt tick random]}) => state
     (view state)                         => what viewers get, as plain data

   `inputs` are what people did since the last tick, each with `:by`. `random`
   takes any key and always gives the same number in [0, 1) for the same seed,
   tick and key. Copies of a simulation therefore meet the same luck, and differ
   only by what was done in them.

   The host owns the clock. A simulation, and each copy of it, moves only while
   somebody looks at it. What people do is on disk before anybody sees what comes
   of it (`is.simm.simulation.store`), so it goes on where it was, whatever ends
   the server. The state is a value: to copy it or look back costs nothing.

   This namespace knows no network. Each viewer looks at one branch, now or at
   an earlier tick, and `show!` hands every viewer the frame of what they look
   at after each tick. A frame is complete, so a viewer may miss any of them.

   One thread moves a world and is the only one that changes its branches. Others
   leave what they want in it: an input, or an `:order` that takes the disk.

   A copy that nobody opened for thirty days is deleted when the simulation opens
   the next time, unless somebody keeps it."
  (:require [clojure.math]
            [clojure.string :as str]
            [hasch.core :as hasch]
            [is.simm.presentation :as ui]
            [is.simm.simulation.dynamics :as dynamics]
            [is.simm.simulation.presentation :as presentation]
            [is.simm.simulation.store :as store]
            [is.simm.simulation.study :as study]
            [jsonista.core :as json]
            [org.replikativ.foerster.random :as random]
            [replikativ.logging :as log]
            [sci.core :as sci])
  (:import [java.util.concurrent ConcurrentHashMap]
           [java.util.concurrent.locks ReentrantLock]))

(def hz 10)
(def ^:private dt (/ 1.0 hz))
(def ^:private kept "Ticks one can look back, five minutes." (* 300 hz))
(def ^:private max-copies 50)
(def ^:private unused-ms "After which a copy goes." (* 30 24 60 60 1000))
(def ^:private litter "Writes after which the store is collected while it runs." 500)
(def ^:private max-inputs 64)
(def ^:private step-ms "A slower step stops the world." 1000)

(defn- luck
  "The generator of Foerster, which draws the same in a browser."
  [seed tick]
  (fn [k] (random/next-double! (random/generator [seed tick k]))))

(def ^:private math
  "Called directly. `Math/sqrt` in the interpreter would use reflection."
  (into {} (for [[name v] (dissoc (ns-publics 'clojure.math) 'random) :when (fn? @v)] [name @v])))

(def ^:private chance
  "Would make every run of a world another one."
  '[rand rand-int rand-nth random-sample random-uuid shuffle])

(defn- interpreter
  "Compile the rules. The clock is checked wherever a function starts."
  [text]
  (let [;; Viewers look while the clock steps, each on a thread of their own.
        until (ThreadLocal/withInitial (reify java.util.function.Supplier (get [_] Long/MAX_VALUE)))
        guard (fn [& _] (when (> (System/nanoTime) (long (.get until)))
                          (throw (ex-info (str "This took longer than " step-ms " ms") {:type ::slow}))))
        timed (fn [f] (fn [& args]
                        (.set until (+ (System/nanoTime) (* step-ms 1000000)))
                        (try (apply f args) (finally (.set until Long/MAX_VALUE)))))
        ;; Not a forkable interpreter: branches are values, and rules share nothing else.
        ctx (sci/init {:interrupt-fn guard :deny chance :namespaces {'clojure.math math 'clojure.core {'abs abs}}})
        space ((timed #(do (sci/eval-string* ctx text)
                           (sci/eval-string* ctx "(ns-name *ns*)"))))
        ;; The file may name its namespace, which the reader leaves at the end.
        model-ns (str (or (second (re-find #"\(ns\s+([^\s()]+)" text)) space))
        lookup #(sci/resolve ctx (symbol model-ns %))
        definition (when-let [v (lookup "simmis-study")]
                     ((timed #(study/validate @v))))
        interface (when-let [v (lookup "simmis-interface")]
                    ((timed #(presentation/validate @v))))
        required (fn [name]
                   (or (some-> (lookup name) deref)
                       (throw (ex-info (str "The rules define no function " name) {:type ::rules}))))
        view (or (some-> (lookup "view") deref) identity)
        comparisons (:comparisons definition)
        public-view (fn [world]
                      (let [v (view world)
                            v (if (seq comparisons) (study/compare-view comparisons v) v)]
                        (if (and (map? v) (contains? v :simmis-report))
                          (update v :simmis-report ui/compose)
                          v)))]
    (cond-> {:init (timed (required "init")) :step (timed (required "step"))
             :view (timed public-view)}
      definition (assoc :study definition)
      interface (assoc :interface interface)
      (:inputs interface) (assoc :model-id (str (hasch/uuid text))))))

(def ^:private transition
  {:initial {:world nil} :derived [] :inputs [:inputs :clock]
   :schedules [{:every 1 :write :world :reads [:world :inputs :clock] :rule :step}]})

(defn- state-of [tick world] (assoc (dynamics/initial transition) :tick tick :cells {:world world}))
(defn- world-of [state] (get-in state [:cells :world]))

(defn- start [{:keys [init]} seed]
  (let [{:keys [state known root]} (store/pack (init {:random (luck seed 0)}))]
    (assoc (state-of 0 state) :known known :root root)))

(defn- step-world [{:keys [step]} seed tick world inputs]
  (world-of (dynamics/step transition {:step step} (state-of (dec tick) world)
                           {:inputs inputs :clock {:tick tick :dt dt :random (luck seed tick)}})))

(defn- advance [rules seed {previous-root :root :as state} inputs]
  (let [tick (inc (:tick state))
        before (world-of state)
        after (step-world rules seed tick before inputs)
        {:keys [state known root]} (store/after-step before (:known state) after)]
    (assoc (state-of tick state) :known known :root (or root previous-root))))

(defn- root [e] (last (take-while some? (iterate ex-cause e))))
(defn- reason [^Throwable e] (or (ex-message e) (.getSimpleName (class e))))

;; Branches. Those that nobody looks at are only an entry without a `:state`.

(defn- entry [{:keys [id name from by branch kept?]}]
  {:id id :name (or name (str "Copy " id)) :from from :by by :branch branch :kept? (boolean kept?)})

(defn- complain [what ^Throwable e] (log/warn ::failed what {:reason (reason e)}))

(defn- use! "Somebody looks at a copy, or did until now." [{:keys [main]} {:keys [id branch]}]
  (when branch
    (try (store/change-copy! main id {:used (java.util.Date.)})
         (catch Throwable e (complain "The use of a copy could not be noted" e)))))

(defn- load-branch
  "Bring a branch back from the disk, up to the last thing done in it."
  [{:keys [main rules seed] :as world} {:keys [branch] :as b}]
  (use! world b)
  (let [conn (if branch (store/open-copy! main branch) main)]
    (try
      (let [{:keys [tick state running? known past failure]}
            (store/resume conn (partial step-world rules seed))
            begins (- tick (dec (count past)))]
        (assoc b :conn conn :state (state-of tick state) :known known :saved [tick running?]
               :past (into [] (map-indexed (fn [i world] (state-of (+ begins i) world))) past)
               :inputs [] :seen {} :running? running?
               :failure (some->> failure reason (str "The rules stopped: "))))
      (catch Throwable e
        (when branch (store/close! conn))
        (throw e)))))

(defn- settle!
  "Save a branch that nobody looks at any more, and forget its state. Only a
   person pauses it for longer: after a failure it tries again when it is back."
  [world {:keys [branch conn state known running? failure saved] :as b}]
  (try
    (use! world b)
    (let [running? (or running? (some? failure))]
      (when (not= saved [(:tick state) running?])
        (store/save! conn {:tick (:tick state) :state (world-of state) :known known :running? running?})))
    ;; What was done is safe. It only takes longer to come back.
    (catch Throwable e (complain "A simulation could not be saved" e))
    (finally (when branch (store/close! conn))))
  (entry b))

(defn- expired? [{:keys [kept? used]}]
  (and used (not kept?) (< (+ (inst-ms used) (long unused-ms)) (System/currentTimeMillis))))

(defn- collect!
  "Clear the store of a world on a thread of its own, once at a time."
  [{:keys [main written collecting]}]
  (reset! written 0)
  (reset! collecting (let [done (promise)]
                       (Thread/startVirtualThread
                        #(try (store/collect! main)
                              (catch Throwable e (complain "A simulation could not be cleared" e))
                              (finally (deliver done true))))
                       done)))

(defn- open-world
  "What `join!` begins with when nobody has it open. The rules and the place name
   a simulation, so other rules make another one and the old ones find the old
   one again."
  [{:keys [folder]} key text]
  (let [seed 7
        rules (interpreter text)
        id (hasch/uuid [::simulation key text])
        main (store/open! {:id id :path (when folder (str folder "/" id))}
                          {:of key :seed seed :rules text}
                          #(world-of (start rules seed)))]
    (try
      (let [gone (filter expired? (store/copies main))
            _ (run! #(store/delete-copy! main %) gone)
            world {:text text :seed seed :rules rules :main main :viewers {}
                   :written (atom (if (seq gone) litter 0)) :collecting (atom (deliver (promise) true))}]
        (assoc world :branches
               (into (sorted-map 0 (load-branch world (entry {:id 0 :name "Original"}))) (map (juxt :id entry)) (store/copies main))))
      (catch Throwable e (store/close! main) (throw e)))))

(defn- remember [past state]
  (let [past (conj past state)]
    ;; Cut rarely, so that most ticks only append.
    (if (> (count past) (* 2 kept)) (into [] (subvec past (- (count past) kept))) past)))

(defn- note-inputs [b outcome inputs]
  (update b outcome #(reduce (fn [numbers {:keys [viewer n]}] (update numbers viewer (fnil max 0) n)) % inputs)))

(defn- tick-branch
  "One tick further. If the rules fail with what people did, that is forgotten.
   So a simulation never meets again what stopped it."
  [{:keys [rules seed written]} {:keys [conn state inputs known] :as b}]
  (let [go! #(advance rules seed (assoc state :known known) (mapv :value inputs))
        next (try (try (go!)
                       ;; Perhaps only this computer was busy.
                       (catch clojure.lang.ExceptionInfo e (if (= ::slow (:type (ex-data (root e)))) (go!) (throw e))))
                  (catch Throwable e {:failed (reason e)}))
        stop #(assoc % :running? false :failure %2)
        _ (when (or (seq inputs) (zero? (mod (inc (:tick state)) store/every))) (swap! written inc))
        kept (when (and (seq inputs) (not (:failed next)))
               (try (store/record! conn (:tick next) inputs) nil
                    (catch Throwable e (str "What you did could not be saved. " (reason e)))))]
    (cond
      (:failed next) (-> (stop b (str "The rules stopped: " (:failed next)))
                         (note-inputs :ignored inputs) (assoc :taken (count inputs)))
      kept (assoc (stop b kept) :taken 0)
      :else
      (let [state (dissoc next :known :root)
            b (-> b (note-inputs :seen inputs)
                  (assoc :taken (count inputs) :state state :known (:known next))
                  (update :past remember state))]
        (if (pos? (mod (:tick next) store/every))
          b
          (try
            (let [saved (store/save! conn {:tick (:tick next) :state (world-of state) :known (:known next)})]
              (assoc b :known (:known saved) :saved [(:tick next) true]))
            (catch Throwable e (stop b (str "This simulation could not be saved. " (reason e))))))))))

(defn- looking-at
  "The branch and tick a viewer sees. Without a tick they follow the present."
  [{:keys [branches]} {:keys [branch look]}]
  (let [branch (if (contains? branches branch) branch 0)
        past (get-in branches [branch :past])]
    [branch (when (and look (seq past)) (min (max look (:tick (first past))) (:tick (peek past))))]))

(defn- together
  "Side by side."
  [fs]
  (mapv deref (mapv (fn [f] (let [p (promise)]
                              (Thread/startVirtualThread #(deliver p (f)))
                              p))
                    fs)))

(defn- viewed
  "What the rules show of a state, or why they cannot."
  [{:keys [view]} state]
  (try {:state (view (world-of state))}
       ;; Also a stack overflow, which is no Exception.
       (catch Throwable e {:failure (str "The rules cannot show this: " (reason e))})))

(defn- frame [{:keys [branches viewers rules]} views [id look] {:keys [state failure]}]
  (let [{:keys [past running? name seen] :as b} (get branches id)]
    (cond->
      {:branch id :name name :tick (or look (get-in b [:state :tick])) :hz hz
       :running running? :failure (or (:failure b) failure)
       :live (nil? look) :first (:tick (first past)) :last (:tick (peek past))
       ;; Only the present has delivery information. A replay has no viewers' queues.
       :seen (if look {} seen)
       :ignored (if look {} (or (:ignored b) {}))
       :full (>= (dec (count branches)) max-copies)
       :branches (mapv (fn [[id b]] (cond-> {:id id :name (:name b) :from (:from b) :by (:by b) :kept (:kept? b)}
                                      (:state b) (assoc :tick (get-in b [:state :tick]) :metrics (get-in views [id :state :metrics]))))
                       branches)
       :viewers (mapv (fn [[k v]] {:id k :name (:name v) :at (:at v) :branch (first (looking-at {:branches branches} v))}) viewers)
       :state (if (:simmis-report state) (dissoc state :simmis-report) state)}
      (:simmis-report state) (assoc :report (:simmis-report state))
      (:interface rules) (assoc :interface (:interface rules))
      (:model-id rules) (assoc :modelId (:model-id rules)))))

(defn- show-all! [{:keys [rules branches viewers] :as world} show!]
  (let [open (filter :state (vals branches))
        views (zipmap (map :id open) (together (for [b open] #(viewed rules (:state b)))))
        groups (group-by #(looking-at world (val %)) viewers)
        earlier (filter second (keys groups))
        views' (into (into {} (map (fn [[id v]] [[id nil] v])) views)
                     (zipmap earlier
                             (together (for [[id look] earlier
                                             :let [past (get-in branches [id :past])]]
                                         #(viewed rules (nth past (- look (:tick (first past)))))))))]
    (doseq [[[id :as at] viewers] groups]
      (show! (mapv key viewers)
             (if (get-in branches [id :state])
               (frame world views at (views' at))
               {:failure (or (get-in branches [id :failure]) "This simulation opens …")})))))

(defn- copy-for
  "The branch that a viewer ordered, from what they look at."
  [{:keys [main branches viewers] :as world} viewer]
  (let [[id look] (looking-at world (get viewers viewer))
        {:keys [conn past state] :as b} (get branches id)
        past (if look (subvec past 0 (inc (- look (:tick (first past))))) past)
        {:keys [tick] :as from} (or (peek past) state)
        by (get-in viewers [viewer :name])
        copy (store/copy! main conn {:tick tick :state (world-of from) :facts {:by by :from {:branch id :tick tick}}})
        state (state-of tick (:state copy))]
    (merge (entry copy)
           {:conn (:conn copy) :known (:known copy) :saved [tick true] :running? true :failure nil
            :state state :past (conj (pop past) state)
            ;; What was done before this and waits for the next tick belongs to both.
            :inputs (if look [] (:inputs b))
            :seen (if look {} (:seen b)) :ignored (if look {} (:ignored b))})))

(defn- make-copy! [worlds key viewer]
  (let [world (get @worlds key)
        [from] (looking-at world (get-in world [:viewers viewer]))
        copy (when (and (<= (count (:branches world)) max-copies) (get-in world [:branches from :state]))
               (try (copy-for world viewer)
                    (catch Throwable e {:issue (str "A copy could not be made. " (reason e))})))]
    (swap! worlds update key
           (fn [w]
             (cond-> w
               (:issue copy) (assoc-in [:branches from :failure] (:issue copy))
               (:conn copy) (assoc-in [:branches (:id copy)] copy)
               (and (:conn copy) (get-in w [:viewers viewer])) (update-in [:viewers viewer] #(-> % (assoc :branch (:id copy)) (dissoc :look))))))))

(defn- change-copy!
  "Keep, rename or delete a copy. Who looked at a deleted one sees the original."
  [worlds key [op id value]]
  (let [{:keys [main written] :as world} (get @worlds key)
        {:keys [state conn] :as b} (get-in world [:branches id])]
    (when (:branch b)
      (case op
        :keep (do (store/change-copy! main id {:kept? value})
                  (swap! worlds assoc-in [key :branches id :kept?] value))
        :rename (do (store/change-copy! main id {:facts (assoc (select-keys b [:by :from]) :name value)})
                    (swap! worlds assoc-in [key :branches id :name] value))
        :delete (do (swap! worlds update key
                           (fn [w] (-> w (update :branches dissoc id)
                                       (update :viewers update-vals #(cond-> % (= id (:branch %)) (-> (assoc :branch 0) (dissoc :look)))))))
                    (when state (store/close! conn))
                    (store/delete-copy! main b)
                    (swap! written + litter))))))

(defn- serve-orders! [worlds key]
  (doseq [[viewer {:keys [order]}] (get-in @worlds [key :viewers]) :when order]
    (try (if (= :copy order) (make-copy! worlds key viewer) (change-copy! worlds key order))
         (catch Throwable e (complain "A copy could not be changed" e)))
    (swap! worlds #(cond-> % (get-in % [key :viewers viewer]) (update-in [key :viewers viewer] dissoc :order)))))

(defn- save-pauses!
  "What a person paused stays so, even if the server is killed."
  [worlds key]
  (doseq [[id {:keys [conn state running? failure saved known]}] (:branches (get @worlds key))
          :when (and state (not running?) (not failure) (not= saved [(:tick state) false]))]
    (let [tick (:tick state)
          paused (try (let [{:keys [state known]} (store/save! conn {:tick tick :state (world-of state) :known known :running? false})]
                        {:state (state-of tick state) :known known :saved [tick false]})
                      (catch Throwable e {:failure (str "This simulation could not be saved. " (reason e))}))]
      (swap! worlds update-in [key :branches id]
             #(cond-> (merge % paused) (:state paused) (update :past (fn [past] (conj (pop past) (:state paused)))))))))

(defn- attend!
  "Load the branches that somebody looks at, and settle the others once they took
   what was done in them."
  [worlds key]
  (let [wanted (fn [{:keys [viewers] :as world}] (into #{} (map #(first (looking-at world %))) (vals viewers)))
        ;; From here on nobody can do anything in those that are settled. Whoever
        ;; comes back meanwhile waits until the branch is loaded again.
        {:keys [branches] :as world}
        (get (swap! worlds update key
                    (fn [{:keys [branches] :as world}]
                      (let [wanted (wanted world)]
                        (reduce (fn [world [id {:keys [state inputs]}]]
                                  (cond-> world
                                    (and state (not (wanted id)) (empty? inputs)) (assoc-in [:branches id :settling?] true)))
                                world branches))))
             key)
        wanted (wanted world)
        changed (together
                 (for [[id b] branches
                       :let [f (cond (and (wanted id) (not (:state b)) (not (:failure b)))
                                     #(try (load-branch world b) (catch Throwable e (assoc b :failure (reason e))))
                                     (:settling? b) #(settle! world b)
                                     ;; Look at it again later to try again.
                                     (and (:failure b) (not (:state b)) (not (wanted id))) #(entry b))]
                       :when f]
                   (fn [] [id (f)])))]
    (when (seq changed) (swap! worlds update-in [key :branches] into changed))))

(defn- moved
  "A branch after a tick, with what arrived meanwhile."
  [now {:keys [taken] :as after}]
  (if after
    (-> (dissoc after :taken)
        (assoc :inputs (vec (drop taken (:inputs now)))
               :running? (and (:running? now) (:running? after))
               :ignored (merge-with max (:ignored now) (:ignored after))))
    now))

(defn- close-world! [{:keys [main branches written collecting] :as world}]
  (try (dorun (together (for [b (vals branches) :when (:state b)] #(settle! world b))))
       @@collecting
       ;; A little is left for the next time, so that who comes back need not wait.
       (when (> @written 50) @(collect! world))
       (finally (store/close! main))))

(defn- lock-of ^ReentrantLock [{:keys [^ConcurrentHashMap locks]} key]
  (.computeIfAbsent locks key (reify java.util.function.Function (apply [_ _] (ReentrantLock.)))))

(defn- pump!
  "Move a world until the last viewer left or somebody asks it to stop. Only this
   thread shows frames, which keeps them in order."
  [{:keys [worlds] :as service} key done show!]
  (Thread/startVirtualThread
   (fn []
     (try
       (loop [due (System/nanoTime)]
         (let [{:keys [viewers stop? branches]} (get @worlds key)
               lock (lock-of service key)
               ended? (cond
                        stop? true
                        (seq viewers) false
                        ;; The last thing somebody did before they left.
                        (some #(and (:running? %) (seq (:inputs %))) (vals branches)) false
                        ;; Whoever joins holds the lock, and may wait for this thread.
                        (.tryLock lock)
                        (try (let [{:keys [viewers] :as world} (get @worlds key)]
                               (when (empty? viewers)
                                 (close-world! world)
                                 (swap! worlds dissoc key)
                                 true))
                             (finally (.unlock lock))))]
           (when-not ended?
             (serve-orders! worlds key)
             (attend! worlds key)
             (save-pauses! worlds key)
             (let [{:keys [branches written collecting] :as world} (get @worlds key)
                   _ (when (and (>= @written litter) (realized? @collecting)) (collect! world))
                   after (into {} (together (for [[id b] branches :when (and (:state b) (:running? b))] (fn [] [id (tick-branch world b)]))))
                   now (get (swap! worlds update-in [key :branches]
                                   (fn [now] (into (sorted-map) (map (fn [[id b]] [id (moved b (get after id))])) now)))
                            key)
                   _ (show-all! now show!)
                   due (+ due (long (/ 1e9 hz)))
                   at (System/nanoTime)]
               (when (> due at) (Thread/sleep (long (quot (- due at) 1000000))))
               ;; After a stall go on from here instead of catching up.
               (recur (max due (- at (long 1e9))))))))
       (catch Throwable e (complain "A simulation stopped" e))
       (finally
         ;; Whoever joins next starts another thread.
         (swap! worlds #(cond-> % (identical? done (get-in % [key :done])) (update key dissoc :done)))
         (deliver done true))))))

(defn service
  "Everything that runs. Simulations are kept in `folder`, or in memory without it."
  [folder]
  {:worlds (atom {}) :locks (ConcurrentHashMap.) :closed? (atom false) :folder folder})

(defn- stop! [worlds key]
  (when-let [{:keys [done]} (get (swap! worlds update key #(cond-> % % (assoc :stop? true))) key)]
    @done))

(defn close!
  "Save and end everything. Nobody can join any more."
  [{:keys [worlds ^ConcurrentHashMap locks closed?] :as service}]
  (reset! closed? true)
  ;; Whoever still joins has made its lock before it looked at `closed?`.
  (doseq [key (vec (.keySet locks))]
    (let [lock (lock-of service key)]
      (.lock lock)
      (try (stop! worlds key)
           (some-> (get @worlds key) close-world!)
           (swap! worlds dissoc key)
           (finally (.unlock lock))))))

(defn join!
  "Watch a world, which makes it move. With other rules it is another simulation,
   to which everybody goes. `viewer` is an id, `person` has a `:name` and an
   `:actor` nobody can choose for themselves. `show!` gets the ids of viewers and
   the frame they see."
  [{:keys [worlds closed?] :as service} key text viewer {:keys [actor name]} show!]
  (let [lock (lock-of service key)]
    (.lock lock)
    (try
      (when @closed? (throw (ex-info "The server is closing" {:type ::closed})))
      (when-not (= text (:text (get @worlds key)))
        ;; If the new rules fail, the others stay where they are.
        (let [fresh (open-world service key text)
              _ (stop! worlds key)
              [old] (swap-vals! worlds update key
                                (fn [w] (assoc fresh :viewers (update-vals (:viewers w) #(select-keys % [:name :actor :at])))))]
          (some-> (get old key) close-world!)))
      (let [new (swap! worlds update key
                       (fn [w]
                         (cond-> w
                           (= actor (get-in w [:viewers viewer :actor] actor))
                           (update-in [:viewers viewer] #(merge {:branch 0} % {:name name :actor actor})))))]
        (when-not (get-in new [key :done])
          (let [done (promise)]
            (swap! worlds assoc-in [key :done] done)
            (pump! service key done show!)))
        (= actor (get-in new [key :viewers viewer :actor])))
      (finally (.unlock lock)))))

(defn leave! [{:keys [worlds]} key viewer]
  (swap! worlds #(cond-> % (contains? % key) (update-in [key :viewers] dissoc viewer)))
  nil)

(defn- input [w viewer branch {:keys [value n]}]
  (let [{:keys [name actor]} (get-in w [:viewers viewer])]
    (update-in w [:branches branch]
               #(if (< (count (:inputs %)) max-inputs)
                  (update % :inputs conj {:viewer viewer :n n :actor actor :value (assoc value :by name)})
                  (update-in % [:ignored viewer] (fnil max 0) n)))))

(defn- order-for [w viewer branch order]
  (cond-> w (pos? branch) (assoc-in [:viewers viewer :order] order)))

(defn act!
  "Something a viewer did where they look. Acts of one viewer must come in
   order: an input after a copy goes to that copy. False means that the next
   tick must come first, so do the same again then. A branch that stands still
   keeps the first ones and ignores the rest."
  [{:keys [worlds]} key viewer {:keys [op value n target]}]
  (let [accepted (volatile! true)]
    (swap! worlds
           (fn [all]
             (vreset! accepted true)
             (let [w (get all key) v (get-in w [:viewers viewer])]
               (if-not v
                 all
                 (let [[branch look] (looking-at w v)
                       {:keys [inputs running? state failure settling?]} (get-in w [:branches branch])
                       wait (fn [] (vreset! accepted false) w)]
                   (assoc all key
                          (cond
                            (:order v) (wait)
                            ;; A historical frame represents a different state. Only
                            ;; returning live or forking it permits play again.
                            (and look (#{:input :run} op)) w
                            ;; An edit prepared on another copy or under older rules
                            ;; must never land on the replacement, even after a wait.
                            (and (= op :input) target (not= target [branch (get-in w [:rules :model-id])])) w
                            ;; It is still on its way to the disk or from there.
                            (and (or settling? (not (or state failure))) (#{:input :look :run :fork} op)) (wait)
                            :else
                            (case op
                              :input (cond
                                       (or (not state) (not (and (map? value) (int? n)))) w
                                       (and running? (>= (count inputs) max-inputs)) (wait)
                                       :else (input w viewer branch {:value value :n n}))
                              :presence (assoc-in w [:viewers viewer :at] value)
                              :look (update-in w [:viewers viewer] #(if (int? value) (assoc % :look value) (dissoc % :look)))
                              :show (update-in w [:viewers viewer] #(-> % (assoc :branch value) (dissoc :look)))
                              :run (cond-> w
                                     state (update-in [:branches branch] #(cond-> (assoc % :running? (boolean value)) value (dissoc :failure))))
                              :fork (cond-> w (and state (<= (count (:branches w)) max-copies)) (assoc-in [:viewers viewer :order] :copy))
                              :keep (order-for w viewer branch [:keep branch (boolean value)])
                              :rename (let [name (when (string? value) (str/trim value))]
                                        (cond-> w (and name (<= 1 (count name) 60)) (order-for viewer branch [:rename branch name])))
                              ;; The value names it, so that nobody deletes what they no longer see.
                              :delete (cond-> w (= value branch) (order-for viewer branch [:delete branch]))
                              w))))))))
    @accepted))

;; Trying a world, or something in it, without anybody watching

(def ^:private trial-ms "What a trial may take altogether." 20000)

(defn- failure [phase tick ^Throwable e]
  (let [{:keys [line column]} (ex-data e)
        names (when line (into [] (comp (keep :name) (distinct) (take 6)) (sci/stacktrace e)))
        cause (root e)
        ;; SCI can wrap a stack overflow and copy the JVM's optional diagnostic.
        message (if (instance? StackOverflowError cause)
                  "StackOverflowError"
                  (or (ex-message e) (reason cause)))]
    (cond-> {:in (if (= ::store/not-data (:type (ex-data e))) :save phase)
             :message message}
      tick (assoc :second (/ tick (double hz)))
      line (assoc :line line :column column)
      (seq names) (assoc :called (mapv str names)))))

(defn- outline
  "Enough of a value to see its shape."
  [x]
  (cond
    (map? x) (let [more (- (count x) 12)]
               (cond-> (into {} (map (fn [[k v]] [k (outline v)])) (take 12 x))
                 (pos? more) (assoc '... (str more "-more"))))
    (coll? x) (let [n (count x)]
                (cond-> (mapv outline (take 2 x)) (> n 2) (conj (symbol (str "..." (- n 2) "-more")))))
    (string? x) (if (> (count x) 120) (str (subs x 0 120) " ...") x)
    :else x))

(defn- plain?
  "Whether JSON can carry it without surprises."
  [x]
  (cond (map? x) (every? (fn [[k v]] (and (or (string? k) (keyword? k) (number? k)) (plain? v))) x)
        (coll? x) (every? plain? x)
        (instance? Double x) (Double/isFinite x)
        :else (or (nil? x) (string? x) (keyword? x) (number? x) (boolean? x))))

(defn- run-sample [rules seed seconds inputs record!]
  (let [events (group-by #(inc (long (* hz (:at %)))) inputs)
        end (* hz seconds)]
    (loop [s (start rules seed)]
      (when record! (record! (:root s)))
      (when (.isInterrupted (Thread/currentThread)) (throw (InterruptedException.)))
      (if (< (:tick s) end)
        (recur (advance rules seed s (mapv #(assoc (:value %) :by "Agent") (events (inc (:tick s))))))
        (let [metrics (:metrics ((:view rules) (world-of s)))]
          (when-not (and (map? metrics) (<= 1 (count metrics) 32)
                         (every? (fn [[k v]] (and (or (keyword? k) (string? k))
                                                 (<= 1 (count (name k)) 80)
                                                 (number? v) (Double/isFinite (double v)))) metrics)
                         (= (count metrics) (count (set (map name (keys metrics))))))
            (throw (ex-info "A batch needs 1 to 32 distinct finite numeric metrics" {:reason :invalid})))
          (into (sorted-map) (map (fn [[k v]] [(name k) (double v)])) metrics))))))

(defn sample
  "One repetition for a batch. A fresh interpreter per seed keeps one run's
   definitions out of the next. Use the live clock, state packing and luck.
   Only final public numeric metrics leave this calculation."
  [text seed seconds inputs]
  (run-sample (interpreter text) seed seconds inputs nil))

(defn verified-sample
  "Repeat from init in a fresh interpreter. Compare the content IDs already
   computed when packing each state. Keep at most two short vectors of IDs,
   never a history of the worlds themselves."
  [text seed seconds inputs]
  (let [run (fn []
              (let [rules (interpreter text)
                    ids (volatile! [])
                    metrics (run-sample rules seed seconds inputs #(vswap! ids conj %))]
                [@ids metrics (:study rules)]))
        [states metrics study] (run)
        [again replay declaration] (run)]
    (cond
      (not= study declaration)
      {:mismatch {:seed seed :phase :study :tick 0}}
      (not= states again)
      {:mismatch {:seed seed :phase :state
                  :tick (first (keep-indexed (fn [i id] (when (not= id (again i)) i)) states))}}
      (not= metrics replay)
      {:mismatch {:seed seed :phase :metrics :tick (* hz seconds)}}
      :else (cond-> {:metrics metrics} study (assoc :study study)))))

(defn trial
  "Run rules for some seconds of their time, as fast as they go, and say how
   that went. `inputs` are `{:at second :value input}`. Also gives the last
   `:frames` as viewers get them, in JSON. Never throws because of the rules."
  [text {:keys [seconds inputs] :or {seconds 20}}]
  (let [ticks (long (* hz seconds))
        until (+ (System/currentTimeMillis) (long trial-ms))
        seed 7
        input-id (str (hasch/uuid (or inputs [])))
        inputs (group-by #(max 1 (inc (long (* hz (double (:at %)))))) inputs)
        every (max 1 (quot ticks 8))
        phase (volatile! :load)
        at (volatile! nil)
        found (volatile! {:frames [] :metrics [] :checked-steps 0})
        shown (fn [{:keys [view]} state]
                (vreset! phase :view)
                (view (world-of state)))
        world (fn [state seen] {:branches (sorted-map 0 {:id 0 :name "Original" :state state :past [state] :running? true :seen {"agent" seen}})
                                :viewers {"agent" {:name "Agent" :branch 0}}})
        ran
        (try
          (let [rules (interpreter text)
                _ (when-let [study (:study rules)] (vswap! found assoc :study study :study-id (str (hasch/uuid study))))
                _ (when-let [interface (:interface rules)] (vswap! found assoc :interface interface))
                _ (vreset! phase :init)
                first-state (start rules seed)]
            (loop [state first-state spent 0 slowest 0 seen 0]
              (let [tick (:tick state)
                    _ (vreset! at tick)
                    last? (>= tick ticks)
                    late? (> (System/currentTimeMillis) until)]
                (when (or last? late? (zero? (mod tick every)) (> tick (- ticks 3)))
                  (let [view (shown rules state)
                        _ (when-not (plain? view)
                            (throw (ex-info "view must give plain data: maps, vectors, text, finite numbers, true, false or nil" {})))
                        text (json/write-value-as-string (frame (assoc (world state seen) :rules rules) {0 {:state view}} [0 nil] {:state view}))]
                    (vswap! found #(cond-> (-> (update % :frames (fn [fs] (vec (take-last 3 (conj fs text)))))
                                               (assoc :shows (outline view) :frame-bytes (count text)))
                                     (and (:metrics view) (or last? late? (zero? (mod tick every))))
                                     (update :metrics conj (assoc (:metrics view) :second (/ tick (double hz))))))))
                (vswap! found assoc :seconds (/ tick (double hz))
                        :step-ms {:mean (/ (Math/round (/ spent 1e4 (max 1 tick))) 100.0) :slowest (/ (Math/round (/ slowest 1e4)) 100.0)})
                (cond
                  late? {:failure {:in :step :second (/ tick (double hz))
                                   :message (str "Stopped after " (quot trial-ms 1000) " s of computing. A step may take 100 ms at most, better 20.")}}
                  (not last?)
                  (let [given (get inputs (inc tick))
                        values (mapv #(assoc (:value %) :by "Agent") given)
                        _ (vreset! phase :step)
                        begun (System/nanoTime)
                        next (advance rules seed state values)
                        took (- (System/nanoTime) begun)]
                    ;; The same step again must give the same state.
                    (when (zero? (mod tick every))
                      (let [again (advance rules seed state values)]
                        (vswap! found update :checked-steps inc)
                        (when (not= (get-in next [:cells :world]) (get-in again [:cells :world]))
                          (vswap! found update :step-mismatch #(or % (inc tick))))))
                    (recur next (+ spent took) (max slowest took) (+ seen (count given))))))))
          ;; Also a stack overflow, which is no Exception.
          (catch Throwable e {:failure (failure @phase @at e)}))]
    (merge {:model-id (str (hasch/uuid text)) :input-id input-id :seed seed} @found ran)))

;; Trying something in a simulation that people have

(defn- with-world
  "Call `f` with a world as it runs, or as it was left. Nobody joins or closes it
   meanwhile, so be quick."
  [{:keys [worlds closed?] :as service} key text f]
  (let [lock (lock-of service key)]
    (.lock lock)
    (try
      (when @closed? (throw (ex-info "The server is closing" {:type ::closed})))
      (let [running (get @worlds key)]
        (if (= text (:text running))
          (f running)
          (let [world (open-world service key text)]
            (try (f world) (finally (close-world! world))))))
      (finally (.unlock lock)))))

(defn- with-branch
  "Call `f` with a branch of a world and its state, looked at or not."
  [world id f]
  (let [b (or (get-in world [:branches id]) (throw (ex-info (str "There is no copy " id) {:type ::missing})))]
    (if (:state b)
      (f b)
      (let [{:keys [branch conn] :as b} (load-branch world b)]
        (try (f b) (finally (when branch (store/close! conn))))))))

(defn- input-history [rules past counts]
  ;; Past is an immutable slice from this copy. Run view outside the world lock.
  (let [first-tick (:tick (first past))
        show (memoize
              (fn [tick]
                (when-let [state (get past (- tick first-tick))]
                  (:state (viewed rules state)))))]
    (mapv (fn [{:keys [tick] :as row}]
            (assoc row :before (show (dec tick)) :after (show tick)))
          counts)))

(defn observe
  "The public view of one immutable tick, optionally with the last few ticks
   that took inputs. Opening a saved copy counts as use. No viewer joins,
   no inputs are queued and no new copy is made."
  ([service key text copy] (observe service key text copy nil))
  ([service key text copy recent]
   (when (and (some? recent) (not (and (pos-int? recent) (<= recent 8))))
     (throw (ex-info "recent must be 1 to 8" {:type ::invalid})))
   (let [[rules branch past counts]
         (with-world service key text
           (fn [world]
             (with-branch world copy
               (fn [{:keys [conn state past] :as b}]
                 [(:rules world) (select-keys b [:id :name :state :failure :running?])
                  past (when recent (store/recent-inputs conn (:tick state) recent))]))))
         {:keys [state failure]} branch
         result (viewed rules state)
         tick (:tick state)
         ;; A detached frame of this copy alone. Never include who is there,
         ;; their positions, input acknowledgements or other copies.
         snapshot {:branches {copy (assoc branch :past [state] :seen {})} :viewers {} :rules rules}]
     (if-let [problem (or failure (:failure result))]
       {:copy copy :tick tick :hz hz :failure problem}
       (cond-> {:copy copy :tick tick :hz hz :frame (frame snapshot {copy result} [copy tick] result)}
         recent (assoc :recent (input-history rules past counts)))))))

(defn- run-on
  "Go on for some ticks as fast as it goes, exactly as a simulation would.
   `inputs` are values by tick. Gives the end and the `:figures` on the way."
  [{:keys [rules seed]} {:keys [tick state]} inputs ticks until]
  (let [end (+ tick ticks) every (max 1 (quot ticks 6))
        at (volatile! tick) phase (volatile! :step)
        figures (fn [t world]
                  (vreset! phase :view)
                  (let [metrics (:metrics ((:view rules) world))]
                    (vreset! phase :step)
                    (when (map? metrics) (assoc (into {} (take 12) metrics) :second (/ (- t tick) (double hz))))))]
    (try
      (loop [t tick world state known nil found [(figures tick state)]]
        (if (= t end)
          {:tick t :state world :known known :figures (into [] (remove nil?) found)}
          (let [next (inc t)
                _ (vreset! at (- t tick))
                _ (when (> (System/currentTimeMillis) (long until))
                    (throw (ex-info (str "Stopped after " (quot trial-ms 1000) " s of computing. Try fewer seconds.") {})))
                after (advance rules seed (assoc (state-of t world) :known known) (get inputs next []))
                world (world-of after) known (:known after)]
            (recur next world known
                   (cond-> found (or (= next end) (zero? (mod (- next tick) every))) (conj (figures next world)))))))
      (catch Throwable e {:failure (failure @phase @at e)}))))

(defn try!
  "Run a simulation on with `inputs`, `{:at second :value input}`, and keep that
   as a copy with a `:title`. Also runs it on without them, from the same moment
   and with the same luck. Begins now, or at its `:start?`, in the `:copy` with
   this id if there is one. Gives the `:id` of the copy and the figures `:with` and
   `:without`, or a `:failure`, which keeps no copy. The original stays where it is."
  [service key text {:keys [title name actor copy start? seconds inputs] :or {copy 0}}]
  (let [until (+ (System/currentTimeMillis) (long trial-ms))
        ticks (long (* hz seconds))
        {:keys [tick state] :as world}
        (with-world service key text
          (fn [{:keys [rules seed] :as world}]
            (when (>= (count (:branches world)) (inc max-copies))
              (throw (ex-info (str "There are " max-copies " copies already, which is as many as one can have. People can delete some in the scene.") {:type ::full})))
            (with-branch world (if start? 0 copy)
              (fn [{:keys [state]}]
                (let [state (if start? (start rules seed) state)]
                  {:rules rules :seed seed :tick (:tick state) :state (world-of state)})))))
        inputs (group-by #(+ tick (min ticks (max 1 (inc (long (* hz (double (:at %)))))))) inputs)
        given (update-vals inputs (fn [all] (mapv #(assoc (:value %) :by name) all)))
        [with without] (together [#(run-on world world given ticks until)
                                  #(run-on world world nil ticks until)])]
    (if-let [failure (or (:failure with) (:failure without))]
      {:failure failure}
      (with-world service key text
        (fn [{:keys [main] :as world}]
          (with-branch world (if start? 0 copy)
            (fn [{:keys [conn]}]
              (let [made (store/copy! main conn {:tick tick :state state
                                                 :facts {:name title :by name :from {:branch (if start? 0 copy) :tick tick}}})]
                (try
                  (doseq [[tick values] (sort-by clojure.core/key given)]
                    (store/record! (:conn made) tick (map (fn [value] {:value value :actor actor}) values)))
                  (store/save! (:conn made) (select-keys with [:tick :state :known]))
                  (store/close! (:conn made))
                  ;; Half of what was tried would look like all of it.
                  (catch Throwable e
                    (store/close! (:conn made))
                    (store/delete-copy! main made)
                    (throw e)))
                (swap! (:worlds service)
                       #(cond-> % (= text (get-in % [key :text])) (assoc-in [key :branches (:id made)] (entry made))))
                {:id (:id made) :from (/ tick (double hz)) :seconds (/ ticks (double hz))
                 :with (:figures with) :without (:figures without)}))))))))
