(ns is.simm.shop.policy
  "A finite dispatch room per sampled trajectory. The planning effect has
   its own predictive draws and cannot inspect the selected trajectory."
  (:require [dvergr.room.program :as program]
            [is.simm.shop.forecast :as fc]
            [org.replikativ.foerster.core :as f]
            [org.replikativ.foerster.dist :as dist]
            [org.replikativ.foerster.measure :as m]
            [org.replikativ.spindel.core :as sp]))

(def ^:dynamic *scenario* nil)

(sp/defeffect draw [_ _]
  (let [paths (:paths *scenario*)]
    [:await (sp/task (f/sample paths :id :orders))]))

(sp/defeffect plan [[week] _]
  (let [{:keys [paths seed]} *scenario*
        model (fn [] (sp/task (nth (f/sample paths :id :possible-orders) week)))]
    [:await
     (sp/task
       (let [predictive (sp/await (f/importance-sampling model 8 {:seed (+ seed week 1) :world-policy :fresh}))
             xs (sort (map m/get-value (m/get-contexts predictive)))]
         (nth xs 5)))]))

(defn simulate [planning posterior seed n]
  (let [source (fc/source "dispatch")
        scenario {:seed seed :paths (dist/categorical
                                     (mapv vector (:posterior/values posterior) (:posterior/weights posterior)))}
        model (fn []
                (binding [*scenario* scenario]
                  (let [{:keys [events start]} (program/prepare (sp/current-world)
                                                {:source source :initial planning
                                                 :effects {'warehouse/draw 'is.simm.shop.policy/draw
                                                           'warehouse/plan 'is.simm.shop.policy/plan}})]
                    (doseq [week (range 4)] (sp/append! events week))
                    (sp/close! events)
                    (start))))
        driver (sp/world)]
    (try
      (sp/with-world driver
        (let [result (sp/value (f/smc-infer model n {:seed seed :world-policy :fresh}) 60000 nil)]
          (when-not result (throw (ex-info "Room simulation timed out" {})))
          (mapv m/get-value (m/get-contexts result))))
      (finally (sp/release-world! driver)))))

(defn assess [planning paths fixed]
  (let [{:keys [slots waiting per-shift shift-cost target]} planning
        outcomes (for [path paths]
                   (reduce (fn [[queue cost] [orders chosen sent left spent]]
                             (let [shifts (or fixed chosen)
                                   capacity (+ slots (* per-shift shifts))
                                   shipped (min capacity (+ queue orders))
                                   backlog (- (+ queue orders) shipped)
                                   price (* shift-cost shifts)]
                               (when-not (or fixed (and (#{0 1 2} shifts)
                                                        (= [shipped backlog price] [sent left spent])))
                                 (throw (ex-info "Invalid dispatch decision" {})))
                               [backlog (+ cost price)]))
                           [waiting 0] path))
        n (count outcomes)]
    {:shifts (or fixed :adaptive)
     :interval (fc/interval (map first outcomes) (repeat n (/ 1.0 n)))
     :within (count (filter #(<= (first %) target) outcomes))
     :cost (/ (double (reduce + (map second outcomes))) n)}))

(defn compare-policies [planning posterior seed n]
  (let [paths (simulate planning (fc/validate! posterior) seed n)]
    (when-not (and (= n (count paths)) (every? #(= 4 (count %)) paths))
      (throw (ex-info "Incomplete room simulation" {})))
    {:seed seed :trials n :planning planning
     :policies (mapv #(assess planning paths %) [0 1 2 nil])}))
