(ns shop.repair)
(require '[llm] '[dvergr.agent :as agent]
         '[org.replikativ.spindel.core :refer [task await]]
         '[org.replikativ.foerster.effects :refer [sample]]
         '[dist] '[infer])

;; A small deterministic proposer for an experiment. Use the same Attempt
;; interface for a model-written patch. No room writes inside inference.
(defn assess [env source]
  (let [team (agent/make-agent (agent/roster)
               {:id :simulator :tools #{} :sandbox #{}
                :program {:kind :sci :entrypoint 'shop.model/main
                          :source source :args [] :timeout-ms 30000}})
        result @(agent/evaluate team (agent/lookup team :simulator) env)]
    (select-keys result [:checks :passed? :attempt :reward])))

(defn revise [choice]
  (let [available (if (= :arrivals choice) "arrivals" "(+ waiting arrivals)")
        amount (if (= :no-cap choice) "available" "(min available (max 0 capacity))")]
    (str "(ns shop.model)\n"
         "(defn main [weeks]\n"
         "  (mapv (fn [[waiting arrivals capacity]]\n"
         "          (let [available " available "] " amount ")) weeks))\n")))

(defn author [model source checks strategy]
  ;; Only development feedback goes to the model. The reply is data until
  ;; evaluated by a separate, unprivileged child in its own world.
  (:text (llm/call
           "Return only raw Clojure source starting (ns shop.model), no fences or commentary."
           (str "Repair (defn main [weeks] ...) for SCI. Return a vector of shipped counts. "
                "Each independent week is [waiting arrivals capacity], nonnegative integers. "
                "Fill as many waiting and new orders as possible within capacity. No IO or dependencies. "
                "Use " strategy ". Original source:\n" source "\nChecks: " (pr-str checks))
           {:model model :max-tokens 1024})))

(defn environment [rows]
  (agent/environment {:id :shop/shipments :task rows
                      :verifier {:id :shop/shipments :version 2}
                      :world {:isolation :ctx :settlement :discard}}))

(defn trial [dev validation source]
  (let [result (assess dev source)]
    (cond-> result
      (:passed? result) (assoc :validation (assess validation source)))))

(defn accepted? [result]
  (true? (get-in result [:validation :passed?])))

(defn main [{:keys [task-data validation source model]}]
  (let [dev (environment task-data)
        confirm (environment validation)
        before (trial dev confirm source)]
    (if (accepted? before)
      {:attempts [before] :status :unchanged}
      (let [partial-edit (if (:capacity (:checks before)) :no-cap :arrivals)
            choices (if model ["mapv with destructuring" "reduce into a vector"] [partial-edit :available])
            search (fn [] (task (sample (dist/categorical (mapv #(vector % 1.0) choices)) :id :repair)))
            posterior @(task (await (infer/run search {:method :enumerate :max-branches 2 :seed 17})))
            attempt (fn [choice]
                      (let [edit (if model (author model source (:checks before) choice) (revise choice))]
                        (if (and (string? edit) (seq edit) (< (count edit) 8192))
                          (trial dev confirm edit)
                          {:passed? false :reason :invalid-source})))
            alternatives (mapv attempt (:posterior/values posterior))
            winner (first (filter accepted? alternatives))]
        {:attempts (into [before] alternatives)
         :status (if winner :review :unresolved)
         :selected (:attempt winner)
         :validated (get-in winner [:validation :attempt])}))))
