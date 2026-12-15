;; This is the room author's whole program, evaluated in Spindel SCI.
;; The host supplies an inbox position, a preference signal and three effects.
(require '[org.replikativ.spindel.core :as sp]
         '[intake :as intake])

(def model (sp/spin (latest (sp/track preference))))

(sp/task
  (loop [cursor inbox drafts []]
    (if-let [[request tail] (sp/await cursor)]
      (let [missing (vec (remove #(seq (get request %)) [:name :contact :summary]))
            draft {:id (:id request) :missing missing
                   :route (if (seq missing) :clarify :review)}
            plan (intake/plan draft)
            result (intake/suggest (sp/await model) request plan)]
        (recur tail (intake/emit drafts (assoc plan :suggestion result))))
      drafts)))
