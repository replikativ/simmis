(ns is.simm.intake.room-test
  (:require [clojure.test :as t :refer [is deftest]]
            [dvergr.agent.run :as run]
            [is.simm.examples.funding :as funding]
            [dvergr.effects :as effects]
            [dvergr.resource :as r]
            [dvergr.resource.lifecycle :as lifecycle]
            [is.simm.intake.host :as host]
            [is.simm.intake.inference :as smc]
            [is.simm.intake.process-test]
            [is.simm.intake.process :as process]
            [is.simm.intake.ui-test]
            [is.simm.simulation.search-test :as fixture]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.savepoint :as sv]))

(def sample {:id #uuid "94e01fd6-1494-43d3-b189-66833d7f353a"
             :name "Example A" :summary "Request for a callback."})

(defn- in-world [env f]
  (let [world (sp/world)]
    (try (host/bind-world! world env)
         (f world)
         (finally (host/close! world)))))

(defn- request [world choice input]
  (binding [host/*preference* choice] (host/once world input)))

(defn funded! [grant f]
  (fixture/with-stores
   nil :install
   (fn [_ room _]
     (host/install! (get-in room [:store :conn]))
     (doseq [u (keys grant)] (r/install-unit! room {:symbol u :precision 0}))
     (r/mint! room {:id (random-uuid) :resources grant})
     (funding/with-run! room nil grant
       (fn [parent]
         (is (= grant (r/run-balance room parent)))
         (funding/with-run! room parent grant
           (fn [child]
             (is (= grant (r/run-balance room child)))
             (is (empty? (r/balance room)))
             (is (empty? (r/run-balance room parent)))
             (f room child))))))))

(deftest preference-between-events
  (let [first-call (promise)
        signal (fn [request plan] (deliver first-call true) (host/stub request plan))]
    (in-world
     (assoc host/simulation :initial {:handler signal})
     (fn [w]
       (let [{:keys [events start preference]} (host/prepare w)
             task (binding [host/*preference* :initial] (start))]
         (sp/append! events sample)
         (is (= true (deref first-call 5000 nil)))
         (reset! preference :brief)
         (sp/append! events (assoc sample :id (random-uuid) :contact "test@example.invalid"))
         (sp/close! events)
         (let [out (sp/value task 5000 nil)]
           (is (= [:initial :brief] (mapv #(get-in % [:suggestion :route]) out)))
           (is (= [:clarify :review] (mapv :route out)))))))))

(defn- close-session! [session]
  (let [done (promise)]
    ((sv/close-op session) (fn [_] (deliver done :closed)) #(deliver done %))
    (is (= :closed (deref done 5000 :timeout)))))

(defn- branch! [w child-env & [route]]
  (let [published (promise)
        session (sv/open! w {:handlers {:intake/plan #(deliver published %)}})]
    (try
      (let [{:keys [events start]} (host/prepare w)
            task (sv/start! session start)
            _ (sp/append! events sample)
            point (or (deref published 5000 nil) (throw (ex-info "No savepoint" {})))
            branch (sv/fork! point)
            child (:savepoint/world branch)]
        (try
          (when child-env (host/bind-world! child child-env))
          ;; Both versions of the input stream were open at the cut.
          (sp/close! (sp/in-world child events))
          (sp/close! events)
          (sv/resume! branch (assoc (:savepoint/payload point) :route (or route :hold)))
          (sv/resume! point (:savepoint/payload point))
          [(first (sp/value task 5000 nil))
           (first (sp/value (sp/in-world child task) 5000 nil))]
          (finally (host/unbind! child) (sv/dispose! point))))
      (finally (close-session! session)))))

(deftest forked-interpretation
  (in-world host/simulation
    (fn [w]
      (let [[live fork] (branch! w {:stub (:brief host/simulation)})]
        (is (= [:clarify :hold] (mapv :route [live fork])))
        (is (= "Check the intake details." (get-in fork [:suggestion :content])))
        (is (= (in-world host/simulation #(host/once % sample)) live)))))
  (in-world host/simulation
    (fn [w] (is (thrown-with-msg? Exception #"denied" (branch! w nil))))))

(deftest restricted-simulation
  (in-world host/simulation
    (fn [w]
      (is (thrown-with-msg? Exception #"denied" (request w :luna sample)))
      (doseq [k [:payer :budget :handler :resources]]
        (is (thrown-with-msg? Exception #"invalid-request"
                              (host/once w (assoc sample k :forged))))))))

(deftest conserved-authority
  (funded! {host/unit 1M}
    (fn [room child]
      (let [calls (atom 0)
            endpoint {:run child :control room
                      :handler (fn [req plan] (swap! calls inc) (host/stub req plan))}]
        (let [env {:stub endpoint}
              [original fork] (in-world env #(branch! % host/simulation))]
          (is (= :hold (:route fork)))
          (in-world env
            (fn [w]
              (is (= original (host/once w sample)))
              (is (empty? (r/run-balance room child)))
              (is (thrown-with-msg? Exception #"conflict" (host/once w (assoc sample :name "B"))))
              (is (thrown? Exception (host/once w (assoc sample :id (random-uuid)))))
              (is (= 1 @calls)))))))))

(deftest replay-is-scoped-and-never-falls-through-to-a-funded-executor
  (funded! {host/unit 2M}
    (fn [control child]
      (let [calls (atom 0)
            endpoint {:control control :run child :revision :v1
                      :handler (fn [request plan] (swap! calls inc) (host/stub request plan))}
            env {:stub endpoint}
            recording (effects/recording!)]
        (try
          (let [original (in-world env
                           (fn [w]
                             (effects/install-world! w [[:record {:id recording}]])
                             (host/once w sample)))
                entries (effects/recorded recording)
                replay (effects/replay! entries)]
            (try
              (is (= 1 (count entries)))
              (in-world env
                (fn [w]
                  (effects/install-world! w [[:replay {:id replay}]])
                  (let [sink (host/bind-world! w env)]
                    (is (thrown-with-msg? Exception #"Replay diverged"
                                          (host/once w (assoc sample :id (random-uuid)))))
                    (is (= original (host/once w sample)))
                    (is (= :replay (:by (last @sink))))
                    (is (= {:agent :manager :room (:id control)} (:subject (last @sink))))
                    (is (thrown-with-msg? Exception #"Replay diverged" (host/once w sample))))))
              (is (= 1 @calls))
              (is (= {host/unit 1M} (r/run-balance control child)))
              (finally (effects/release! replay))))
          (finally (effects/release! recording)))))))

(deftest controller-policy-precedes-debit
  (funded! {host/unit 1M}
    (fn [control child]
      (effects/install-world! (:ctx control) [[:read-only]])
      (in-world {:stub {:control control :run child :handler host/stub}}
        (fn [w]
          (is (thrown-with-msg? Exception #"read-only" (host/once w sample)))
          (is (= {host/unit 1M} (r/run-balance control child))))))))

(deftest cancelling-the-payer-holds-the-grant-through-native-exit
  (funded! {host/unit 2M}
    (fn [control child]
      (let [entered (promise) release (promise) interrupted (promise)
            wallet (r/run-wallet-id child)
            slow (fn [request plan]
                   (deliver entered true)
                   (loop []
                     (when-not (try @release (catch InterruptedException _ (deliver interrupted true) false))
                       (recur)))
                   (host/stub request plan))]
        (in-world {:stub {:control control :run child :handler slow}}
          (fn [w]
            (let [{:keys [events start]} (host/prepare w)
                  task (start)]
              (try
                (sp/append! events sample)
                (sp/close! events)
                (is (true? (deref entered 10000 false)))
                (run/cancel-run! child)
                (is (true? (deref interrupted 5000 false)))
                (lifecycle/close-wallet! control wallet)
                (is (= :pending (:state (lifecycle/await-closed! control wallet 50))))
                (is (= {host/unit 1M} (r/run-balance control child)))
                (is (false? (sp/await-joined task 50 false)))
                (deliver release true)
                (is (true? (sp/await-joined task 10000 false)))
                (is (= :sealed (:state (lifecycle/await-closed! control wallet 10000))))
                (is (empty? (r/run-balance control child)))
                (finally (deliver release true))))))))))

(deftest fork-reuses-one-admission
  (funded! {host/unit 1M}
    (fn [room child]
      (let [calls (atom 0)
            env {:stub {:control room :run child
                        :handler (fn [req plan] (swap! calls inc) (host/stub req plan))}}
            ;; Explicitly authorize the same operation in both continuations.
            [a b] (in-world env #(branch! % env :clarify))]
        (is (= :clarify (:route a)))
        (is (= a b))
        (is (= 1 @calls))
        (is (empty? (r/run-balance room child)))))))

(deftest uncertain-outcome
  (funded! {host/unit 1M}
    (fn [room child]
      (let [calls (atom 0)]
        (in-world {:stub {:run child :control room
                          :handler (fn [_ _] (swap! calls inc) (throw (ex-info "lost" {})))}}
          (fn [w]
            (is (thrown-with-msg? Exception #"lost" (host/once w sample)))
            (is (thrown-with-msg? Exception #"uncertain" (host/once w sample)))
            (is (= 1 @calls))))))))

(deftest two-roots-and-concurrent-replay
  (funded! {host/unit 1M}
    (fn [room child]
      (let [calls (atom 0)
            env {:metered {:control room :run child
                           :handler (fn [req plan] (swap! calls inc) (host/stub req plan))}}]
        (in-world env
          (fn [a]
            (in-world host/simulation
              (fn [b]
                (is (thrown-with-msg? Exception #"denied" (request b :metered sample)))
                (is (zero? @calls))
                (host/bind-world! b env)
                (let [jobs (mapv #(future (request % :metered sample)) [a b])]
                  (is (apply = (mapv deref jobs)))
                  (is (= 1 @calls))
                  (is (empty? (r/run-balance room child))))))))))))

(defn live! []
  ;; Explicit opt-in. One stream, two events, one actual provider admission.
  (funded! {host/unit 1M r/model-dispatches 1M}
    (fn [room child]
      (let [seen (promise)
            local (fn [req plan] (deliver seen true) (host/stub req plan))
            env (assoc host/simulation :stub {:handler local} :luna (host/luna room child))]
        (in-world env
          (fn [w]
            (let [{:keys [events start preference]} (host/prepare w)
                  task (start)]
              (sp/append! events (assoc sample :id (random-uuid)))
              (is (= true (deref seen 5000 nil)))
              (is (= 1M (get (r/run-balance room child) r/model-dispatches)))
              (reset! preference :luna)
              (sp/append! events sample)
              (sp/close! events)
              (let [[first-draft answer] (sp/value task 90000 nil)]
                (is (= :stub (get-in first-draft [:suggestion :route])))
                (is (= :luna (get-in answer [:suggestion :route])))
                (is (seq (get-in answer [:suggestion :content])))
                (is (empty? (r/run-balance room child)))
                (is (= answer (request w :luna sample)))
                (prn :provider (get-in answer [:suggestion :model]))))))))))

(defn -main [& args]
  (if (= ["live"] (vec args))
    (binding [t/*report-counters* (ref t/*initial-report-counters*)]
      (live!)
      (prn @t/*report-counters*)
      (System/exit (if (t/successful? @t/*report-counters*) 0 1)))
    (System/exit (if (t/successful? (t/run-tests 'is.simm.intake.room-test 'is.simm.intake.ui-test 'is.simm.intake.process-test)) 0 1))))

(deftest resampling-intake
  (let [grant {host/unit 1M r/model-dispatches 1M}
        calls (atom 0)]
    (funded! grant
      (fn [room child]
        (in-world
         {:stub {:run child :control room
                 :handler (fn [req plan] (swap! calls inc) (host/stub req plan))}}
         (fn [w]
           (sp/with-world w
             (let [run #(smc/infer smc/example %)
                   result (run smc/settings)
                   opposite (run {:seed 17 :revision :opposite-v1
                                  :grade (fn [req plan candidate]
                                           (- -8.0 (smc/agreement req plan candidate)))})
                   baseline (in-world host/simulation
                              (fn [world] (mapv #(dissoc (host/once world %) :suggestion)
                                                smc/example)))]
               (is (= result (run smc/settings)))
               (is (= 32 (count (:drafts result)) (count (:log-weights result))))
               (is (= 2 (count (:history result))))
               (doseq [{:keys [resampled? ancestors]} (:history result)]
                 (is resampled?)
                 (is (= 32 (count ancestors)))
                 (is (< 1 (count (set ancestors)) 32)))
               (is (every? #(= baseline (mapv (fn [d] (dissoc d :suggestion)) %))
                           (concat (:drafts result) (:drafts opposite))))
               (is (= #{[:clarify :review]} (set (map smc/actions (:drafts result)))))
               (is (= #{[:review :clarify]} (set (map smc/actions (:drafts opposite)))))
               (is (zero? @calls))
               (is (= grant (r/run-balance room child)))))))))))

(deftest inference-rejects-ambiguous-events
  (is (thrown? Exception (smc/infer [sample sample] smc/settings)))
  (is (thrown? Exception (smc/infer [(assoc sample :grant 1)] smc/settings)))
  (is (thrown? Exception (smc/infer [sample] (assoc smc/settings :grade (constantly ##NaN))))))

(deftest nested-fork-cannot-spend-a-replaced-grant
  (funded! {host/unit 1M}
    (fn [control run]
      (let [calls (atom 0)
            opts {:control control :run run :workflow (random-uuid)
                  :route :stub :revision :nested-v1 :authorized? (constantly false)
                  :handler (fn [req plan] (swap! calls inc) (host/stub req plan))}
            desk (process/open! opts)
            req (second smc/example)]
        (try
          (process/submit! desk (random-uuid) req)
          (in-world host/simulation
            (fn [w]
              (let [first-cut (promise) second-cut (promise)
                    session (sv/open! w {:handlers {:intake/plan #(deliver first-cut %)}})]
                (try
                  (let [{:keys [events start]} (host/prepare w)
                        task (sv/start! session start)
                        _ (sp/append! events sample)
                        point (deref first-cut 5000 nil)
                        child (sv/fork! point {:handlers {:intake/plan #(deliver second-cut %)}})
                        cw (:savepoint/world child)]
                    (try
                      (host/bind-world! cw host/simulation)
                      (sp/append! (sp/in-world cw events) req)
                      (sv/resume! child (:savepoint/payload point))
                      (let [next-point (deref second-cut 5000 nil)
                            nested (sv/fork! next-point)
                            nw (:savepoint/world nested)]
                        (try
                          ;; Deliberately grant the old endpoint, then supersede it.
                          (host/bind-world! nw {:stub (:endpoint desk)})
                          (sp/close! (sp/in-world nw events))
                          (let [owner (process/open! (assoc opts :replace (get-in desk [:ticket :generation])))]
                            (try
                              (sv/resume! nested (:savepoint/payload next-point))
                              (is (thrown-with-msg? Exception #"stale"
                                                    (sp/value (sp/in-world nw task) 10000 nil)))
                              (is (zero? @calls))
                              (is (= {host/unit 1M} (r/run-balance control run)))
                              (is (= :pending (:outcome (process/pending owner))))
                              (is (= :result (:op (process/step! owner))))
                              (is (= 1 @calls))
                              (is (empty? (r/run-balance control run)))
                              (finally (process/close! owner))))
                          (finally (host/unbind! nw) (sv/dispose! next-point))))
                      (finally (host/unbind! cw) (sv/dispose! point))))
                  (finally (close-session! session))))))
          (finally (process/close! desk)))))))
