(ns shop.autonomous)
(require '[dvergr.agent :as agent])

(defn test-program [source task]
  (let [team (agent/make-agent (agent/roster)
               {:id :simulation :tools #{} :sandbox #{:foerster/inference}
                :program {:kind :sci :entrypoint 'shop.predict/main
                          :source source :args [] :timeout-ms 45000}})
        env (agent/environment {:id :shop/staffing :task task
                                :verifier {:id :shop/staffing :version 1}
                                :world {:isolation :ctx :settlement :discard}})]
    (select-keys @(agent/evaluate team (agent/lookup team :simulation) env)
                 [:passed? :checks :attempt :value])))
