(ns is.simm.shop.autonomous
  "Bounded development in a room. Independent confirmation after the builder exits."
  (:require [clojure.edn :as edn]
            [dvergr.agent.episode :as episode]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [hasch.core :as hasch]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.files :as files]
            [is.simm.shop.benchmark :as benchmark]
            [is.simm.shop.company :as company]
            [is.simm.shop.design :as design]
            [is.simm.shop.experiment :as shop]
            [is.simm.shop.forecast :as fc]
            [is.simm.shop.policy :as policy]))

(defn verify! [{:keys [planning opts demands]} result]
  (let [paths (:paths result)
        arrivals (mapv #(mapv first %) paths)]
    (when-not (and (vector? paths) (= (:particles opts) (count paths))
                   (or demands (< 1 (count (distinct arrivals)))))
      (throw (ex-info "Missing forecast variation" {:reason :forecast})))
    (let [score (design/verify! planning (or demands arrivals) result)]
      (when-not (and (= (:within result) (:within score))
                     (= (:total-cost result) (reduce + (map last (mapcat identity paths)))))
        (throw (ex-info "Incorrect aggregation" {:reason :summary})))
      score)))

(def verifier
  (evaluation/make-evaluator
    {:id :shop/staffing :version 1
     :observe (fn [facts] (:default facts))
     :verify (fn [env {:keys [result]}]
               (try (verify! (:environment/task env) result)
                    {:checks {:simulation true} :reward 1.0}
                    (catch Exception e
                      {:checks {(or (:reason (ex-data e)) :replay) false} :reward 0.0})))}))

(defn task [rows seed n]
  {:orders (mapv second rows)
   :planning (assoc (:planning (benchmark/inputs)) :waiting (nth (peek rows) 4))
   :probes design/probes
   :opts {:method :smc :world-policy :fresh :particles n :seed seed}})

(defn fixture [db]
  (let [snap (atom db)
        basis (files/head snap)
        read! #(files/source snap % basis)
        brief (read! company/brief-path)
        rows (:rows (edn/read-string (read! company/orders-path)))
        _ (when-not (and (= rows (:history company/fixture))
                         (= brief (get (company/templates false) company/brief-path)))
            (throw (ex-info "Expected the synthetic Juniper fixture" {:basis basis})))
        development (task (subvec rows 0 5) 11 16)]
    {:basis basis :brief brief :development development}))

(defn run-driver! [room driver input author]
  (let [{:keys [model provider resources]} (when author (shop/author-grant author))
        search? (= "search" driver)
        calls (if search? 4 2)
        source (str (fc/source "trial") "\n" (when search? (fc/source "planner")) "\n" (fc/source driver))
        team (roster/make-agent (roster/make-roster)
               {:id :designer :tools #{} :sandbox #{:foerster/inference}
                :program (cond-> {:kind :sci :source source
                                  :entrypoint 'shop.autonomous/main :args [] :timeout-ms (if (and search? model) 420000 220000)}
                           model (assoc :models #{model} :max-model-calls calls))})
        result @(program/hire-prepared-in!
                  room room team :designer
                  (cond-> {:task (assoc input :model model :calls (if model calls 0)) :settlement :discard}
                    resources (assoc :resources resources))
                  nil nil {:allocation allowance/policy
                           :delegation-policy {:providers (if provider #{provider} #{})
                                               :tools #{} :program-kinds #{:sci}
                                               :sandboxes (if search? #{#{} #{:foerster/inference}} #{#{:foerster/inference}})
                                               :max-attempts (or (:max-trials input) 2) :max-parallelism 1}
                           :experiment-capabilities {:evaluators {(evaluation/evaluator-ref verifier) verifier}
                                                     :world-setups {}}})]
    (when-not (= :completed (:run/status result))
      (throw (ex-info "Builder failed" (select-keys result [:run/error :run/id]))))
    (when-not (= :discarded (:run/settlement-status result))
      (throw (ex-info "Builder did not settle" {:run (:run/id result)})))
    (merge (:run/value result) {:basis (:basis input) :model model :run (:run/id result)
                                :metrics (select-keys (:run/metrics result) [:model-calls :spend])})))

(defn build! [room db author]
  (run-driver! room "autonomous" (assoc (fixture db) :prelude (fc/source "forecast")) author))

(defn selected [{:keys [attempts selected]}]
  (nth attempts (or selected (dec (count attempts))) nil))

(defn certify! [room {:keys [run source] :as builder}]
  (let [attempt (:attempt (selected builder))
        {child :episode/run env :episode/environment agent :episode/agent receipt :episode/receipt}
        (when (uuid? attempt) (episode/export room attempt))]
    (when-not (and (uuid? run) (= run (:run/parent child)) (= :completed (:run/status child))
                   (= :discarded (:run/settlement-status child))
                   (= :completed (:attempt/status receipt)) (experiment/passed? receipt)
                   (= {:simulation true} (:attempt/checks receipt))
                   (= (evaluation/evaluator-ref verifier) (:environment/verifier env))
                   (= (task (subvec (:history company/fixture) 0 5) 11 16) (:environment/task env))
                   (= #{:foerster/inference} (:agent/sandbox agent))
                   (empty? (:agent/tools agent)) (not (roster/granted-models agent))
                   (= 'shop.predict/main (get-in agent [:agent/program :entrypoint]))
                   (= source (get-in agent [:agent/program :source])))
      (throw (ex-info "Uncertified staffing experiment" {:attempt attempt})))
    builder))

(defn replay! [room source input observed]
  (let [result (fc/execute! room source input)
        score (verify! input result)
        paths (:paths result)
        n (count paths)]
    {:run (:run result) :code (:code result) :checks (:checks result)
     :score score :fixed (mapv #(policy/assess (:planning input) paths %) [0 1 2])
     :forecast (when-not (:demands input)
                 (fc/summarize (assoc result :posterior/values (mapv #(mapv first %) paths)
                                             :posterior/weights (vec (repeat n (/ 1.0 n)))
                                             :posterior/ess (double n))
                               observed))}))

(defn confirmation-inputs [room]
  (let [rows (:history company/fixture)
        challenge [[700 700 700 700] [700 700 900 950] [700 500 400 350] [900 950 1000 1050]]
        full (task rows 97 128)
        growth (fc/validate! (fc/predict! room (fc/source "demand") (:orders full) 97 256))
        stress (mapv #(mapv first %) (policy/simulate (:planning full) growth 197 128))]
    {:forecast full :demand-run (:run growth)
     :stress (assoc full :demands stress)
     :challenge (assoc (task rows 97 4) :demands challenge)}))

(defn confirm!
  "Independent runs on new seeds and counterfactuals. No provider grants."
  [room builder]
  (let [{:keys [source]} (certify! room builder)
        {:keys [forecast stress challenge demand-run]} (confirmation-inputs room)
        check #(replay! room source % nil)]
    {:builder builder
     :holdout (replay! room source (task (subvec (:history company/fixture) 0 5) 17 128)
                       (subvec (:orders (benchmark/inputs)) 5))
     :forecast (check forecast)
     :stress (assoc (check stress) :demand-run demand-run)
     :challenge (check challenge)}))

(defn changes [{:keys [builder holdout forecast stress challenge]}]
  (let [{:keys [source run]} builder
        weeks (get-in holdout [:forecast :weeks])
        score #(format "%.1f" (/ (reduce + (map % weeks)) 3.0))
        line (fn [label result n]
               (str "- " label " — " (get-in result [:score :within]) "/" n
                    " within target, mean cost C$" (get-in result [:score :cost]) "\n"))]
    (when-not (and (seq source) (uuid? run) (true? (:passed? (selected builder)))
                   (= (subvec (:orders (benchmark/inputs)) 5) (mapv :observed weeks))
                   (every? #(and (uuid? (:run %)) (= (hasch/uuid source) (:code %)))
                           [holdout forecast stress challenge]))
      (throw (ex-info "Inconsistent autonomous recording" {})))
    [{:path "Experiments/Shop/independent.clj" :before nil :after source}
     {:path "Notes/Independent-test.md" :before nil
      :after (str "# Can the shop keep the queue under control?\n\n"
                  "Independent replay of the agent’s four-week experiment. Target at most 1,000 orders waiting.\n\n"
                  (line "Agent forecast" forecast 128)
                  (line "Continued growth" stress 128)
                  (line "Hand-picked cases" challenge 4)
                  "\n## How well did it predict unseen weeks?\n\n"
                  "Mean CRPS in orders (lower is better) — agent " (score :crps)
                  ", continuing average growth " (score :drift) ". Three observations cannot establish calibration. "
                  "Each result depends on its demand assumptions. The four hand-picked cases are diagnostics only.\n\n"
                  "Builder Run " run " · Attempt " (:attempt (selected builder)) "\n")}]))
