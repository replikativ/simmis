(ns is.simm.examples.review-host
  "One host binding for an independently authorized review program."
  (:require [is.simm.simulation.history :as history]
            [is.simm.simulation.search :as search]))

(defn review!
  "Only offer this operation over the host's selected population. Send
   the controller a projection, keeping the test inputs in the archive."
  [{:keys [base archive] :as host} population panel
   {:keys [revision assess summarize]} ids]
  (let [allowed (set (:parents population))]
    (when-not (and (vector? ids) (seq ids) (= ids (vec (distinct ids)))
                   (every? allowed ids) (keyword? revision))
      (throw (ex-info "Unauthorized review" {})))
    (let [trials (mapv #(history/read-cut archive %) ids)
          designs (mapv :design trials)
          training (set (mapcat #(map :inputs (:scenarios %)) trials))]
      (when-not (and (every? #(and (= base (:base %)) (pos-int? (:offspring %))) trials)
                     (not-any? #(contains? training (:inputs %)) panel))
        (throw (ex-info "Wrong base or reused scenario" {})))
      (let [summaries
            (fn [results]
              (mapv (fn [id design outcomes]
                      (let [report (summarize (:layout design) outcomes)
                            passed? (true? (:passed? report))]
                        (cond-> {:evaluates id
                                 :result (assoc report :evaluates id :revision revision :passed? passed?)}
                          (not passed?) (assoc :rejection {:kind :constraint :actor revision
                                                           :reason "Constraint failed"}))))
                    ids designs results))
            {:keys [receipt rows]}
            (search/evaluate! (assoc host :scenarios panel)
                              {:revision revision :trials ids}
                              designs assess summaries)]
        {:receipt receipt :reviews (mapv #(select-keys % [:id :evaluates :passed?]) rows)}))))
