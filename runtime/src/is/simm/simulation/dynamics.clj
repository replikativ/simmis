(ns is.simm.simulation.dynamics
  "A synchronous logical clock over immutable state. The same transition
   runs live, in a direct simulation or inside a Foerster particle."
  (:require [org.replikativ.foerster.effects :as fx]
            [org.replikativ.spindel.core :as sp]))

(defn- check [ok item]
  (when-not ok (throw (ex-info "Invalid dynamics declaration" {:item item}))))

(defn validate!
  "Derived values are declared in dependency order. All due writes see
   the same pre-tick view. One writer per cell."
  [{:keys [initial derived schedules inputs] :as spec}]
  (check (and (= #{:initial :derived :schedules :inputs} (set (keys spec)))
              (map? initial) (every? keyword? (keys initial))
              (vector? inputs) (every? keyword? inputs) (= inputs (vec (distinct inputs)))
              (vector? derived) (vector? schedules)) spec)
  (let [known (reduce (fn [names {:keys [id reads rule] :as node}]
                        (check (and (= #{:id :reads :rule} (set (keys node)))
                                    (keyword? id) (not (names id)) (keyword? rule)
                                    (vector? reads) (every? names reads)) node)
                        (conj names id))
                      (set (keys initial)) derived)]
    (check (not-any? known inputs) inputs)
    (check (= (count schedules) (count (set (map :write schedules)))) schedules)
    (doseq [{:keys [every write reads rule] :as s} schedules]
      (check (and (= #{:every :write :reads :rule} (set (keys s)))
                  (pos-int? every) (contains? initial write) (keyword? rule)
                  (vector? reads) (every? (into known inputs) reads)) s))
    known))

(defn initial [spec] {:tick 0 :cells (:initial spec)})

(defn evaluate [rules values {:keys [reads rule]}]
  (apply (get rules rule) (mapv values reads)))

(defn view [spec rules {:keys [cells]}]
  (reduce (fn [v node] (assoc v (:id node) (evaluate rules v node)))
          cells (:derived spec)))

(defn step [spec rules {:keys [tick cells] :as state} inputs]
  (check (= (set (:inputs spec)) (set (keys inputs))) inputs)
  (let [t (inc tick) before (merge (view spec rules state) inputs)]
    {:tick t
     :cells (reduce (fn [out {:keys [every write] :as s}]
                      (if (zero? (mod t every))
                        (assoc out write (evaluate rules before s))
                        out))
                    cells (:schedules spec))}))

(defn model
  "Lift a validated transition into a Foerster model. A distribution
   function per input receives [tick previous-view]. score returns a log
   potential for [tick next-view]. Neither callback receives a live room."
  [spec rules start n distributions score]
  (validate! spec)
  (check (and (pos-int? n) (= (set (:inputs spec)) (set (keys distributions)))) distributions)
  (fn []
    (sp/task
     (loop [state start remaining n]
       (if (zero? remaining)
         (view spec rules state)
         (let [t (inc (:tick state))
               prior (view spec rules state)
               inputs (loop [xs (:inputs spec) values {}]
                        (if (seq xs)
                          (let [id (first xs)
                                x (fx/sample ((distributions id) t prior) :id [:input t id])]
                            (recur (next xs) (assoc values id x)))
                          values))
               after (step spec rules state inputs)]
           (fx/factor (score t (view spec rules after)) :id [:score t] :barrier true)
           (recur after (dec remaining))))))))
