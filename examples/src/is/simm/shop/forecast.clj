(ns is.simm.shop.forecast
  "A recorded SCI candidate and out-of-sample demand evaluation."
  (:require [clojure.java.io :as io]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [hasch.core :as hasch]
            [is.simm.simulation.result :as result]
            [org.replikativ.foerster.measure :as m]))

(defn source [file] (slurp (io/resource (str "is/simm/shop/" file ".sci"))))

(defn executable [candidate]
  (str (source "forecast") "\n" candidate
                  "\n(defn main [{:keys [orders opts]}]
                     (let [post @(task (await (infer/run (fn [] (forecast orders)) opts)))]
                       (select-keys post [:posterior/values :posterior/weights :posterior/ess])))"))

(defn execute! [room code input]
  (let [team (roster/make-agent (roster/make-roster)
               {:id :forecast :tools #{} :sandbox #{:foerster/inference}
                :program {:kind :sci :source code :entrypoint 'shop.predict/main
                          :args [] :timeout-ms 60000}})
        run @(program/hire-in! room room team :forecast {:task input :settlement :discard}
               {:delegation-policy {:providers #{} :tools #{} :sandboxes #{#{:foerster/inference}}
                                    :program-kinds #{:sci}}})]
    (when-not (and (= :completed (:run/status run)) (= :discarded (:run/settlement-status run)))
      (throw (ex-info "Forecast failed" (select-keys run [:run/error :run/id :run/status]))))
    (assoc (:run/value run) :run (:run/id run) :code (hasch/uuid code) :input input)))

(defn predict! [room candidate orders seed n]
  (execute! room (executable candidate)
            {:orders orders :opts {:seed seed :particles n :method :smc :world-policy :fresh}}))

(defn validate! [{:posterior/keys [values weights ess] :keys [input] :as posterior}]
  (when-not (and (= (get-in input [:opts :particles]) (count values) (count weights))
                 (<= 1 (count values) 2048)
                 (every? #(and (vector? %) (= 4 (count %))
                               (every? (fn [x] (and (integer? x) (<= 0 x 1000000))) %)) values)
                 (every? #(and (number? %) (<= 0 % 1)) weights)
                 (< (abs (- 1.0 (reduce + weights))) 1e-7)
                 (number? ess) (<= 0.99999 ess (+ (count values) 1e-6))
                 (< (abs (- ess (/ 1.0 (reduce + (map #(* % %) weights))))) 1e-5))
    (throw (ex-info "Invalid weighted demand paths" {})))
  posterior)

(defn interval [xs weights]
  (mapv (m/weighted-quantiles xs weights) [0.1 0.5 0.9]))

(defn crps
  "Weighted empirical E|X-y| - E|X-X'|/2, accumulating sorted pairs."
  [xs weights y]
  (loop [pairs (seq (sort-by first (map vector xs weights))) mass 0.0 sum 0.0 score 0.0]
    (if-let [[x w] (first pairs)]
      (recur (next pairs) (+ mass w) (+ sum (* x w))
             (+ score (* w (- (abs (- x y)) (- (* mass x) sum)))))
      score)))

(defn summarize [posterior observed]
  (let [{:posterior/keys [values weights ess] :keys [run input code]} (validate! posterior)
        orders (:orders input)
        prior (peek orders)
        drift (/ (- prior (first orders)) (double (dec (count orders))))]
    ;; Agent programs return values and weights. They have no authority to
    ;; attest to a guarantee, even if they add a field claiming one.
    {:run run :code code :input-id (hasch/uuid input) :opts (:opts input) :ess ess
     :path-count (count values) :explanation (result/inference-explanation nil)
     :weeks (mapv (fn [i]
                    (let [xs (mapv #(nth % i) values)
                          y (get observed i)]
                      (cond-> {:week (inc i) :interval (interval xs weights)}
                        y (assoc :observed y :crps (crps xs weights y)
                                 :persistence (abs (- prior y))
                                 :drift (abs (- (+ prior (* (inc i) drift)) y))))))
                  (range (if observed (count observed) 4)))}))
