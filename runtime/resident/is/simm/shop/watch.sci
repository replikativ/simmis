;; The host resolves authorized source revisions and supplies a contiguous
;; series of observations. Hold a forecast before seeing its outcome.
(require '[org.replikativ.spindel.core :as sp] '[room :as room])

(defn transition [{:keys [next-week model pending misses held] :as state}
                  {:keys [kind week basis revision interval shipped]}]
  (cond
    held [state :held]
    (or (not= model revision) (not= next-week week) (not basis)) [state :stale]
    (= kind :forecast)
    (cond pending [state :already-forecast]
          (and (vector? interval) (= 2 (count interval)) (every? number? interval)
               (<= 0 (first interval) (second interval)))
          [(assoc state :pending {:basis basis :interval interval}) :recorded]
          :else [state :invalid])
    (and (= kind :observation) pending (not= (:basis pending) basis)
         (number? shipped) (<= 0 shipped))
    (let [[lo hi] (:interval pending)
          streak (if (<= lo shipped hi) 0 (inc misses))
          review? (>= streak 2)]
      [(assoc state :pending nil :misses streak :next-week (inc week) :held review?)
       {:action (if review? :request-model-review :refresh-inference)
        :week week :revision model :forecast (:basis pending) :observation basis
        :miss? (pos? streak)}])
    :else [state :invalid]))

(sp/task
  (loop [cursor inbox state initial]
    (when-let [[event tail] (sp/await cursor)]
      (let [[updated output] (transition state event)]
        (room/commit (:id event) updated output)
        (recur tail updated)))))
