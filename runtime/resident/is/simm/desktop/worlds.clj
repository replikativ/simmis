(ns is.simm.desktop.worlds
  "Experiment. Shared worlds that people and agents write as files of a Memory.

   `town.world.clj` holds the rules, `town.scene.js` beside it draws them. The
   rules are three pure functions, evaluated in an interpreter without host
   access:

     (init {:keys [random]})              => state
     (step state inputs {:keys [dt tick random]}) => state
     (view state)                         => what viewers get, as plain data

   `inputs` are what people did since the last tick, each with `:by`. `random`
   takes any key and always gives the same number in [0, 1) for the same seed,
   tick and key. Branches of a world therefore meet the same luck, and differ
   only by what was changed in them.

   The host owns the clock. It runs only while somebody watches. A state is an
   immutable value, so a branch or a look back copies nothing.

   This namespace knows no network. Each viewer looks at one branch, now or at
   an earlier tick, and `show!` hands every viewer the frame of what they look
   at after each tick. A frame is complete, so a viewer may miss any of them."
  (:require [is.simm.simulation.dynamics :as dynamics]
            [clojure.math]
            [jsonista.core :as json]
            [sci.core :as sci])
  (:import [java.util SplittableRandom]))

(def hz 10)
(def ^:private dt (/ 1.0 hz))
(def ^:private kept "Ticks one can look back, five minutes." (* 300 hz))
(def ^:private max-branches 8)
(def ^:private max-inputs 64)
(def ^:private step-ms "A slower step stops the world." 1000)

(defn- luck [seed tick]
  (fn [k] (.nextDouble (SplittableRandom. (hash [seed tick k])))))

(def ^:private math
  "Called directly. `Math/sqrt` in the interpreter would use reflection."
  (into {} (for [[name v] (ns-publics 'clojure.math) :when (fn? @v)] [name @v])))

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
        found (fn [name] (sci/eval-string* ctx (str "(some-> (resolve '" (or (second (re-find #"\(ns\s+([^\s()]+)" text)) space)
                                                    "/" name ") deref)")))]
    (into {} (for [name ["init" "step" "view"]]
               (if-let [f (found name)]
                 [(keyword name) (timed f)]
                 (if (= name "view") [:view identity]
                     (throw (ex-info (str "The rules define no function " name) {:type ::rules}))))))))

(def ^:private transition
  {:initial {:world nil} :derived [] :inputs [:inputs :clock]
   :schedules [{:every 1 :write :world :reads [:world :inputs :clock] :rule :step}]})

(defn- start [{:keys [init]} seed]
  (assoc-in (dynamics/initial transition) [:cells :world] (init {:random (luck seed 0)})))

(defn- advance [{:keys [step]} seed state inputs]
  (let [t (inc (:tick state))]
    (dynamics/step transition {:step step} state
                   {:inputs inputs :clock {:tick t :dt dt :random (luck seed t)}})))

(defn- new-branch [id name state & {:as origin}]
  (merge {:id id :name name :state state :past [state] :inputs [] :seen {} :running? true} origin))

(defn- remember [past state]
  (let [past (conj past state)]
    ;; Cut rarely, so that most ticks only append.
    (if (> (count past) (* 2 kept)) (into [] (subvec past (- (count past) kept))) past)))

(defn- tick-branch [rules seed {:keys [state inputs] :as b}]
  (try
    (let [next (advance rules seed state (mapv :value inputs))]
      (assoc b :state next :past (remember (:past b) next) :inputs []
             :seen (reduce (fn [seen {:keys [viewer n]}] (update seen viewer (fnil max 0) n)) (:seen b) inputs)))
    (catch Throwable e
      (assoc b :running? false :failure (or (ex-message e) (str (class e)))))))

(defn- open-world [text]
  (let [seed 7
        rules (interpreter text)]
    {:text text :seed seed :rules rules
     :branches (sorted-map 0 (new-branch 0 "Main" (start rules seed)))
     :viewers {}}))

(defn- looking-at
  "The branch and tick a viewer sees. Without a tick they follow the present."
  [{:keys [branches]} {:keys [branch look]}]
  (let [branch (if (contains? branches branch) branch 0)
        past (get-in branches [branch :past])]
    [branch (when look (min (max look (:tick (first past))) (:tick (peek past))))]))

(defn- together
  "Pure functions, side by side."
  [fs]
  (mapv deref (mapv (fn [f] (let [p (promise)]
                              (Thread/startVirtualThread #(deliver p (f)))
                              p))
                    fs)))

(defn- viewed
  "What the rules show of a state, or why they cannot."
  [{:keys [view]} state]
  (try {:state (view (get-in state [:cells :world]))}
       ;; Also a stack overflow, which is no Exception.
       (catch Throwable e {:failure (or (ex-message e) (str (class e)))})))

(defn- frame [{:keys [branches viewers]} views [id look] {:keys [state failure]}]
  (let [{:keys [past running? name seen] :as b} (get branches id)]
    {:branch id :name name :tick (or look (get-in b [:state :tick])) :hz hz
     :running running? :failure (or (:failure b) failure)
     :live (nil? look) :first (:tick (first past)) :last (:tick (peek past))
     ;; Up to which number the inputs of each viewer were taken.
     :seen seen
     :full (>= (count branches) max-branches)
     :branches (mapv (fn [[id b]] {:id id :name (:name b) :tick (get-in b [:state :tick]) :from (:from b)
                                   :metrics (get-in views [id :state :metrics])})
                     branches)
     :viewers (mapv (fn [[k v]] {:id k :name (:name v) :at (:at v) :branch (first (looking-at {:branches branches} v))}) viewers)
     :state state}))

(defn- show-all! [{:keys [rules branches viewers] :as world} show!]
  (let [views (zipmap (keys branches) (together (for [b (vals branches)] #(viewed rules (:state b)))))
        groups (group-by #(looking-at world (val %)) viewers)
        earlier (filter second (keys groups))
        views' (into (into {} (map (fn [[id v]] [[id nil] v])) views)
                     (zipmap earlier
                             (together (for [[id look] earlier
                                             :let [past (get-in branches [id :past])]]
                                         #(viewed rules (nth past (- look (:tick (first past)))))))))]
    (doseq [[at viewers] groups]
      (show! (mapv key viewers) (frame world views at (views' at))))))

(defn- merge-tick
  "The moved branches, with what arrived while they moved. A branch that was
   stopped meanwhile stays where it was."
  [now before moved]
  (into (sorted-map)
        (map (fn [[id b]]
               (let [m (get moved id) old (get before id)]
                 [id (if (and m (:running? b) (identical? (:state b) (:state old)))
                       (assoc m :inputs (vec (drop (count (:inputs old)) (:inputs b))))
                       b)])))
        now))

(defn- pump!
  "One thread moves all branches of a world until the last viewer left. It is
   also the only one that shows frames, which keeps them in order."
  [worlds key show!]
  (Thread/startVirtualThread
   (fn []
     (loop [due (System/nanoTime)]
       (let [world (get (swap! worlds update key #(cond-> % (empty? (:viewers %)) (dissoc :pumping?))) key)]
         (when (:pumping? world)
           (let [{:keys [rules seed branches]} world
                 moved (into {} (together (for [[id b] branches :when (:running? b)] (fn [] [id (tick-branch rules seed b)]))))
                 now (get (swap! worlds update key
                                 #(cond-> % (= (:rules %) rules) (update :branches merge-tick branches moved)))
                          key)
                 _ (show-all! now show!)
                 due (+ due (long (/ 1e9 hz)))
                 at (System/nanoTime)]
             (when (> due at) (Thread/sleep (long (quot (- due at) 1000000))))
             ;; After a stall go on from here instead of catching up.
             (recur (max due (- at (long 1e9)))))))))))

(defn join!
  "Watch a world, which starts it. Changed rules start it anew. `viewer` is an
   id, `person` has a `:name` and an `:actor` nobody can choose for themselves.
   `show!` gets the ids of viewers and the frame they see."
  [worlds key text viewer {:keys [actor name]} show!]
  (let [current (get @worlds key)
        fresh (when-not (= text (:text current)) (open-world text))
        [old new] (swap-vals! worlds update key
                              (fn [w]
                                (let [w (if (= text (:text w)) w (merge fresh (select-keys w [:viewers :pumping?])))]
                                  (if (= actor (get-in w [:viewers viewer :actor] actor))
                                    (-> w (update-in [:viewers viewer] #(merge {:branch 0} % {:name name :actor actor}))
                                        (assoc :pumping? true))
                                    w))))]
    (when (and (get-in new [key :pumping?]) (not (get-in old [key :pumping?]))) (pump! worlds key show!))
    (= actor (get-in new [key :viewers viewer :actor]))))

(defn leave! [worlds key viewer]
  (swap! worlds update key #(cond-> % % (update :viewers dissoc viewer)))
  nil)

(defn- fork [{:keys [branches] :as w} viewer branch look]
  (let [b (get branches branch) id (inc (apply max (keys branches)))
        past (cond-> (:past b) look (subvec 0 (inc (- look (:tick (first (:past b)))))))
        state (peek past)]
    (if (>= (count branches) max-branches)
      w
      (-> w
          (assoc-in [:branches id]
                    (assoc (new-branch id (str "Branch " id) state :from {:branch branch :tick (:tick state)})
                           ;; What was done before this and waits for the next tick belongs to both.
                           :past past :inputs (if look [] (:inputs b)) :seen (:seen b)))
          (update-in [:viewers viewer] #(-> % (assoc :branch id) (dissoc :look)))))))

(defn- input [w viewer branch {:keys [value n]}]
  (update-in w [:branches branch]
             #(if (< (count (:inputs %)) max-inputs)
                (update % :inputs conj {:viewer viewer :n n :value (assoc value :by (get-in w [:viewers viewer :name]))})
                (assoc-in % [:seen viewer] n))))

(defn act!
  "Something a viewer did where they look. Acts of one viewer must come in
   order: an input after a branch goes to that branch. False means that the
   next tick must take inputs first, so do the same again then. A branch that
   stands still keeps the first ones and ignores the rest."
  [worlds key viewer {:keys [op value n] :as act}]
  (let [accepted (volatile! true)]
    (swap! worlds update key
           (fn [w]
             (vreset! accepted true)
             (if-let [v (get-in w [:viewers viewer])]
               (let [[branch look] (looking-at w v)
                     {:keys [inputs running?]} (get-in w [:branches branch])]
                 (case op
                   :input (cond
                            (not (and (map? value) (int? n))) w
                            (and running? (>= (count inputs) max-inputs)) (do (vreset! accepted false) w)
                            :else (input w viewer branch act))
                   :presence (assoc-in w [:viewers viewer :at] value)
                   :look (update-in w [:viewers viewer] #(if (int? value) (assoc % :look value) (dissoc % :look)))
                   :show (update-in w [:viewers viewer] #(-> % (assoc :branch value) (dissoc :look)))
                   :run (update-in w [:branches branch] #(cond-> (assoc % :running? (boolean value)) value (dissoc :failure)))
                   :fork (fork w viewer branch look)
                   w))
               w)))
    @accepted))

;; Trying a world without anybody watching

(def ^:private trial-ms "What a trial may take altogether." 20000)

(defn- failure [phase tick ^Throwable e]
  (let [{:keys [line column]} (ex-data e)
        names (when line (into [] (comp (keep :name) (distinct) (take 6)) (sci/stacktrace e)))]
    (cond-> {:in phase :message (let [root (last (take-while some? (iterate ex-cause e)))]
                                  (or (ex-message e) (ex-message root) (.getSimpleName (class root))))}
      tick (assoc :second (/ tick (double hz)))
      line (assoc :line line :column column)
      (seq names) (assoc :called (mapv str names)))))

(defn- outline
  "Enough of a value to see its shape."
  [x]
  (cond
    (map? x) (let [more (- (count x) 12)]
               (cond-> (into {} (map (fn [[k v]] [k (outline v)])) (take 12 x))
                 (pos? more) (assoc '... (symbol (str more "-more")))))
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

(defn trial
  "Run rules for some seconds of their time, as fast as they go, and say how
   that went. `inputs` are `{:at second :value input}`. Also gives the last
   `:frames` as viewers get them, in JSON. Never throws because of the rules."
  [text {:keys [seconds inputs] :or {seconds 20}}]
  (let [ticks (long (* hz seconds))
        until (+ (System/currentTimeMillis) (long trial-ms))
        inputs (group-by #(max 1 (inc (long (* hz (double (:at %)))))) inputs)
        every (max 1 (quot ticks 8))
        phase (volatile! :load)
        at (volatile! nil)
        found (volatile! {:frames [] :metrics []})
        shown (fn [{:keys [view]} state]
                (vreset! phase :view)
                (view (get-in state [:cells :world])))
        world (fn [state seen] {:branches (sorted-map 0 (assoc (new-branch 0 "Main" state) :seen {"agent" seen}))
                                :viewers {"agent" {:name "Agent" :branch 0}}})
        ran
        (try
          (let [rules (interpreter text)
                _ (vreset! phase :init)
                first-state (start rules 7)]
            (loop [state first-state spent 0 slowest 0 seen 0]
              (let [tick (:tick state)
                    _ (vreset! at tick)
                    last? (>= tick ticks)
                    late? (> (System/currentTimeMillis) until)]
                (when (or last? late? (zero? (mod tick every)) (> tick (- ticks 3)))
                  (let [view (shown rules state)
                        _ (when-not (plain? view)
                            (throw (ex-info "view must give plain data: maps, vectors, text, finite numbers, true, false or nil" {})))
                        text (json/write-value-as-string (frame (world state seen) {0 {:state view}} [0 nil] {:state view}))]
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
                        next (advance rules 7 state values)
                        took (- (System/nanoTime) begun)]
                    ;; The same step again must give the same state.
                    (when (and (zero? (mod tick every))
                               (not= (get-in next [:cells :world]) (get-in (advance rules 7 state values) [:cells :world])))
                      (vswap! found assoc :repeatable? false))
                    (recur next (+ spent took) (max slowest took) (+ seen (count given))))))))
          ;; Also a stack overflow, which is no Exception.
          (catch Throwable e {:failure (failure @phase @at e)}))]
    (merge {:repeatable? true} @found ran)))
