(ns is.simm.simulation.coupled
  "One host coordinates nested network clocks. Couplings are data.
   Only the live adapter holds room handles or resumes questions."
  (:require [is.simm.simulation.dynamics :as dyn]
            [is.simm.simulation.network :as net]
            [is.simm.simulation.room :as room]
            [org.replikativ.foerster.effects :as fx]
            [org.replikativ.spindel.core :as sp]))

(defn- check [ok reason detail]
  (when-not ok (throw (ex-info (name reason) {:type reason :detail detail}))))

(defn- periods [every]
  (check (and (map? every) (seq every)
              (every? #(and (vector? %) (seq %) (every? keyword? %)) (keys every))
              (every? pos-int? (vals every))) ::invalid-clock every)
  (let [roots (filter #(= 1 (count %)) (keys every))]
    (check (and (= 1 (count roots)) (= 1 (get every (first roots)))) ::invalid-root roots)
    (reduce (fn [out path]
              (let [parent (if (= 1 (count path)) 1 (get out (pop path)))]
                (check parent ::missing-parent path)
                (assoc out path (* parent (every path)))))
            (sorted-map) (sort-by count (keys every)))))

(defn- ports [specs fields]
  (set (for [[path spec] specs field (fields spec)] [path field])))

(defn- transition [{:keys [spec rules]}]
  (let [d (:dynamics spec)
        used (map :rule (concat (:derived d) (:schedules d)))]
    {:dynamics d :rules (select-keys rules used)}))

(defn- build-plan [{:keys [every links] :as layout} networks]
  (let [period (periods every)
        paths (vec (keys period))]
    (check (and (= #{:every :links} (set (keys layout))) (map? links)
                (= (set paths) (set (keys networks)))) ::invalid-layout layout)
    (let [parts (update-vals networks transition)
          inputs (ports parts #(get-in % [:dynamics :inputs]))
          outputs (ports parts #(dyn/validate! (:dynamics %)))]
      (doseq [[in out] links]
        (check (and (inputs in) (outputs out)) ::invalid-link [in out]))
      {:paths paths :parts parts :links links :period period
       :external (vec (sort (remove #(contains? links %) inputs)))})))

(defn compose
  "Bind an exact set of path → room bindings to a clock tree. :every
   is relative to the parent. :links maps destination input to source
   output. Unlinked inputs must be supplied by the caller when due."
  [layout bindings]
  (let [networks (update-vals bindings :network)
        ids (map #(get-in % [:room :id]) (vals networks))]
    (check (and (every? some? ids) (= (count ids) (count (distinct ids)))) ::invalid-layout layout)
    {:layout layout :bindings bindings :networks networks
     :plan (build-plan layout networks)}))

(defn- locked [nets f]
  (if-let [n (first nets)]
    (locking n (locked (next nets) f))
    (f)))

(defn- basis [plan states]
  (let [t (:tick (states (first (:paths plan))))]
    (doseq [[path period] (:period plan)]
      (check (= (quot t period) (:tick (states path))) ::clock-drift path))
    {:tick t :states states}))

(defn simulation
  "Prepare a replay from portable room exports and approved pure rules by
   path. No room, interpreter, participant or wallet is created."
  [{:keys [layout members]} rules]
  (let [nets (into {}
                   (for [[path body] members
                         :let [components (room/plan (:room/schema body))
                               spec (some #(when (= :network (:kind %)) %) components)
                               {:keys [dynamics speakers]} spec
                               registry (get rules path)]]
                     (do
                       (check spec ::missing-network path)
                       (doseq [node (concat (:derived dynamics) (:schedules dynamics) speakers)]
                         (check (fn? (get registry (:rule node))) ::missing-rule [path (:rule node)]))
                       [path {:spec spec :rules registry}])))
        plan (build-plan layout nets)
        states (into {} (for [[p {:keys [spec]}] nets]
                          [p (get-in members [p (:id spec) :state])]))]
    {:plan plan :start (basis plan states)}))

(defn- fenced [{:keys [networks plan]} f]
  (locked (sort-by #(str (get-in % [:room :id])) (vals networks))
          (fn []
            (doseq [[path n] networks] (check @(:active n) ::inactive path))
            (f (basis plan (update-vals networks #(deref (:state %))))))))

(defn checkpoint
  "Export every member at one clock boundary for history/capture!.
   The host also fences non-network writers."
  [{:keys [layout bindings] :as system}]
  (fenced system (fn [_] {:layout layout :members (update-vals bindings room/export)})))

(defn recover!
  "Reopen an approved checkpoint. Validate all members and clocks before
   the first activation. Keep intake fenced until the whole tree is ready."
  [{:keys [layout bindings plan] :as system} {:keys [members] :as body}]
  (check (and (= layout (:layout body)) (= (set (keys bindings)) (set (keys members))))
         ::incompatible-checkpoint layout)
  (doseq [[path b] bindings] (room/check-recovery! b (members path)))
  (basis plan (into {} (for [[path b] bindings
                             :let [id (get-in b [:network :spec :id])]]
                         [path (get-in members [path id :state])])))
  (doseq [path (:paths plan)] (room/recover! (bindings path) (members path)))
  system)

(defn snapshot
  "Read a consistent simulation basis under the same locks as tick!."
  [system]
  (fenced system identity))

(defn views [{:keys [parts paths]} {:keys [states]}]
  (into {} (for [path paths
                 :let [{:keys [dynamics rules]} (parts path)]]
             [path (dyn/view dynamics rules (states path))])))

(defn- due? [plan t path]
  (zero? (mod t (get-in plan [:period path]))))

(defn required-inputs
  "External ports due at root tick t, in stable order."
  [plan t]
  (filterv #(due? plan t (first %)) (:external plan)))

(defn check-inputs! [plan t inputs]
  (let [expected (required-inputs plan t)]
    (check (and (map? inputs) (= (set expected) (set (keys inputs))))
           ::wrong-inputs {:tick t :expected expected})))

(defn step
  "Pure simultaneous transition. Every link samples the previous view."
  [{:keys [links paths parts] :as plan} {:keys [tick states] :as basis} inputs]
  (let [t (inc tick) before (views plan basis)]
    (check-inputs! plan t inputs)
    {:tick t
     :states
     (reduce (fn [out path]
               (if (due? plan t path)
                 (let [{:keys [dynamics rules]} (parts path)
                       local (into {} (for [k (:inputs dynamics)
                                           :let [port [path k]]]
                                       [k (if-let [source (links port)]
                                            (get-in before source)
                                            (inputs port))]))]
                   (assoc out path (dyn/step dynamics rules (states path) local)))
                 out))
             states paths)}))

(defn tick!
  "Advance exactly the requested next root tick. All transitions are
   computed before publishing state. A failed delivery is retried via
   network/resume!, never by advancing a second time."
  [{:keys [networks plan] :as system} t inputs]
  (fenced system
          (fn [basis]
            (check (= t (inc (:tick basis))) ::stale-tick t)
            (let [after (step plan basis inputs)
                  due (filterv #(due? plan t %) (:paths plan))]
              (doseq [p due] (reset! (:state (networks p)) (get-in after [:states p])))
              (doseq [p due] (net/resume! (networks p)))
              after))))

(defn- model [plan start horizon prior distributions score]
  (fn []
    (sp/task
     (let [shared (fx/sample prior :id [:shared (:tick start)])]
       (loop [basis start left horizon]
         (if (zero? left)
           {:shared shared :views (views plan basis)}
           (let [t (inc (:tick basis))
                 before (views plan basis)
                 inputs (loop [ports (required-inputs plan t) draws {}]
                          (if (seq ports)
                            (let [[path k :as port] (first ports)
                                  dist ((distributions port) shared t before)
                                  v (fx/sample dist :id [:input path t k])]
                              (recur (next ports) (assoc draws port v)))
                            draws))
                 after (step plan basis inputs)]
             (fx/factor (score shared t (views plan after)) :id [:score t] :barrier true)
             (recur after (dec left)))))))))

(defn forecast
  "Freeze the tree. Sample one shared latent per trajectory and local
   inputs only at their owning clock's ticks. score returns one incremental
   log potential per root tick. Host callbacks must be pure."
  [{:keys [plan] :as system} horizon prior distributions score]
  (check (and (pos-int? horizon) (map? distributions)
              (= (set (:external plan)) (set (keys distributions)))
              (every? fn? (vals distributions)) (fn? score)) ::invalid-model nil)
  (model plan (snapshot system) horizon prior distributions score))
