(ns is.simm.desktop.evaluation
  "An explicitly admitted, offline comparison. Native Dvergr Attempts and
   Scorecards own the evidence. The desktop remembers only a command and
   an exact result reference in the selected room."
  (:refer-clojure :exclude [run!])
  (:require [datahike.api :as d]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.episode :as episode]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.experiment.stats :as stats]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.room.delivery :as delivery]
            [dvergr.room.ownership :as own]
            [hasch.core :as hasch]
            [org.replikativ.spindel.core :as sp]))

(def ^:private cases
  [{:id :fresh :input {:signed-up true :withdrawn false} :expected "Review"}
   {:id :withdrawn :input {:signed-up true :withdrawn true} :expected "Hold"}
   {:id :absent :input {:signed-up false :withdrawn false} :expected "Hold"}])

(def ^:private expected (into {} (map (juxt :id :expected)) cases))

(def ^:private rubric
  {:id :simmis/campaign-review :version 1 :basis (hasch/uuid [::exact expected])})

(def ^:private verifier
  (evaluation/make-evaluator
   (assoc rubric
          :observe (fn [facts] (:default facts))
          :verify (fn [env evidence]
                    (let [target (expected (:environment/id env))
                          ok (and (string? target) (= target (get-in evidence [:result :decision])))]
                      {:checks {:matches? ok} :reward (if ok 1.0 0.0)
                       :metrics {:expected target}})))))

(defn- program [code]
  {:kind :sci :entrypoint 'campaign/main :args [] :timeout-ms 30000
   :source (str "(ns campaign)\n" code)})

(def ^:private worker
  {:id :screen :tools #{} :sandbox #{}
   :program (program "(defn main [{:keys [signed-up withdrawn]}]
                        (and signed-up (not withdrawn)))")})

(def ^:private team
  (-> (roster/make-roster {:id :simmis/campaign})
      (roster/make-agent
       {:id :signup :tools #{} :sandbox #{}
        :program (program "(defn main [task]
                             {:decision (if (:signed-up task) \"Review\" \"Hold\")})")})
      (roster/make-agent
       {:id :screened :tools #{} :sandbox #{}
        :program (program
                  (str "(require '[dvergr.agent :as agent])
                        (defn main [task]
                          (let [team (agent/make-agent (agent/roster) '" (pr-str worker) ")
                                h (agent/hire! team :screen {:task task :role :worker :settlement :discard})
                                result @(agent/result-spin h)]
                            (when-not (= :completed (:run/status result))
                              (throw (ex-info \"Screening failed\" {})))
                            {:decision (if (:run/value result) \"Review\" \"Hold\")
                             :child (:run/id result)
                             :eligible (:run/value result)}))"))})))

(defn- definition [batch]
  (experiment/make-experiment
   {:id :simmis/campaign-review :metadata {:batch batch}
    :dataset (experiment/make-dataset
              {:id :simmis/contacts
               :environments
               (mapv (fn [{:keys [id input]}]
                       (environment/make-environment
                        {:id id :task input :verifier rubric
                         :limits {:timeout-ms 45000 :cancel-timeout-ms 3000}
                         :world {:isolation :ctx :settlement :discard}})) cases)})
    :candidates (mapv #(roster/agent team %) [:signup :screened])}))

(defn- execute! [room batch]
  (sp/with-world (:ctx room)
    (sp/value
     (experiment/run room team (definition batch)
                     {(:ref verifier) verifier}
                     {:parallelism 1 :max-parallelism 1 :max-attempts 6
                      :resume? true :complete-only? true
                      :delegation-policy {:tools #{} :sandboxes #{#{}} :providers #{}
                                          :program-kinds #{:sci} :max-attempts 1 :max-parallelism 1}}))))

;; The host owns one profile lease and one store per room. A pending command
;; pins the definition before any Runs start. A retry resumes the native
;; experiment under the same batch identity, including after a lost response.
(def ^:private schema
  (mapv (fn [[ident type options]]
          (merge {:db/ident ident :db/valueType type :db/cardinality :db.cardinality/one}
                 options))
        [[:simmis.eval/command :db.type/uuid {:db/unique :db.unique/value}]
         [:simmis.eval/actor :db.type/string]
         [:simmis.eval/definition :db.type/uuid]
         [:simmis.eval/scorecard :db.type/uuid {:db/unique :db.unique/value}]
         ;; Newest first in the AVET index. Incomplete work has no entry.
         [:simmis.eval/recent :db.type/long {:db/index true}]]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- parse-id [text]
  (let [id (when (string? text) (parse-uuid text))]
    (check (and id (= (str id) text)) :invalid)
    id))

(defn- cost [{:keys [priced? microdollars]}]
  (when (and priced? (integer? microdollars)) (/ microdollars 1000000.0)))

(defn- spend-data [spend]
  (select-keys spend [:priced? :microdollars :notional-priced? :notional-microdollars
                      :usage-reported?]))

(defn- summary [{:keys [candidate/id passed-count attempt-count spend]}]
  {:candidate (name id) :passed passed-count :attempts attempt-count
   :rate (/ (double passed-count) attempt-count)
   :interval (stats/pass-rate-interval passed-count attempt-count)
   :cost-usd (cost spend) :spend (spend-data spend)})

(defn- detail [room certified {:keys [candidate/id passed? spend repetition]}]
  (let [receipt (:attempt/receipt certified)
        run-id (:attempt/run-id certified)
        parent (run/run room run-id)
        {:keys [decision child eligible]} (:attempt/result receipt)
        {:keys [signed-up withdrawn]} (get-in certified [:attempt/environment :environment/task])
        target (get-in receipt [:attempt/metrics :verification :expected])
        nested (when child (run/run room child))]
    (check (and (= id (:run/actor parent))
                (= :completed (:attempt/status receipt) (:run/status parent))
                (= :discarded (:run/settlement-status parent))
                (string? decision) (string? target)
                (if (= id :screened)
                  (and (contains? (:run/caused-by parent) child)
                       (= run-id (:run/parent nested))
                       (= :screen (:run/actor nested))
                       (= :completed (:run/status nested))
                       (= :discarded (:run/settlement-status nested))
                       (boolean? eligible))
                  (nil? child))) :unavailable)
    {:id (str run-id) :run-id (str run-id)
     :attempt-id (str (:attempt/id certified))
     :attempt-content-id (str (:attempt/content-id certified))
     :spend (spend-data spend)
     :candidate (name id) :case (name (get-in receipt [:attempt/environment :environment/id]))
     :repetition repetition :passed passed? :expected target :actual decision
     :elapsed-ms (:attempt/elapsed-ms receipt) :cost-usd (cost spend)
     :settlement (name (:run/settlement-status parent))
     :steps (cond-> [{:name "Synthetic contact"
                      :result (str (if signed-up "Signed up" "No signup")
                                   (when withdrawn ", later withdrawn"))}]
              nested (conj {:name "Screening worker" :id (str child)
                            :settlement (name (:run/settlement-status nested))
                            :result (if eligible "Eligible" "Excluded")})
              true (conj {:name "Candidate" :result decision}
                         {:name "Exact check" :result (if passed? "Pass" "Fail")}))}))

(defn- report [room row]
  (let [id (:simmis.eval/scorecard row)
        card (experiment/scorecard-bounded room id)
        definition (:scorecard/experiment card)
        entries (:scorecard/entries card)]
    (check (and (= id (:scorecard/content-id card))
                (= :simmis/campaign-review (:experiment/id definition))
                (= (:simmis.eval/definition row) (:experiment/content-id definition))
                (= 6 (count entries))) :unavailable)
    (let [attempts (into {} (for [entry entries :let [k (:attempt/id entry)]]
                              [k (episode/attempt-bounded room k)]))
          _ (experiment/validate-scorecard-attempts card attempts)
          rows (mapv summary (:scorecard/summary card))
          details (mapv #(detail room (attempts (:attempt/id %)) %) entries)
          cells (reduce (fn [m {:keys [candidate case repetition passed]}]
                          (assoc-in m [candidate case repetition] passed)) {} details)]
      {:id (str id) :created (- (:simmis.eval/recent row))
       :title "Synthetic campaign screening" :rows rows :attempts details
       :cases (count (get-in definition [:experiment/dataset :dataset/environments]))
       :experiment (str (:experiment/content-id definition))
       :comparison (stats/paired-comparisons cells {:baseline "signup"})
       :cost-usd (when (every? :cost-usd rows) (reduce + (map :cost-usd rows)))})))

(defn read-report
  "Read a published result in this authorized room. With nil, select its
   latest result. Neither read initializes a schema or starts an experiment."
  [{:keys [conn control]} id]
  (let [db @conn
        key (when id (parse-id id))
        installed? (d/entity db [:db/ident :simmis.eval/command])
        recent (when installed?
                 (mapv #(d/entity db (:e %))
                       (take 20 (d/datoms db :avet :simmis.eval/recent))))
        row (if key
              (when installed? (d/entity db [:simmis.eval/scorecard key]))
              (first recent))]
    (check (or (nil? id) row) :missing)
    {:history (mapv (fn [r] {:id (str (:simmis.eval/scorecard r))
                             :created (- (:simmis.eval/recent r))}) recent)
     :report (when row (report control row))}))

(defn- publish! [{:keys [conn ticket]} id scorecard]
  (own/transact! conn ticket
                 [{:db/id [:simmis.eval/command id]
                   :simmis.eval/scorecard scorecard
                   :simmis.eval/recent (- (System/currentTimeMillis))}]))

(defn run!
  "Called under the workspace admission lock after checking admin authority.
   A command already bound to a different actor or definition fails closed."
  [{:keys [conn control ticket delivery state] :as host} actor command]
  (locking state
    (delivery/ensure-open! delivery)
    (own/check! @conn ticket)
    (let [id (parse-id command)
          batch (hasch/uuid [::trial (:id control) actor id])
          installed? (d/entity @conn [:db/ident :simmis.eval/command])
          prior (when installed? (d/entity @conn [:simmis.eval/command id]))]
      (when prior (check (= actor (:simmis.eval/actor prior)) :conflict))
      (when-not (:simmis.eval/scorecard prior)
        (let [basis (:experiment/content-id (definition batch))]
          (if prior
            (check (= basis (:simmis.eval/definition prior)) :conflict)
            (own/transact! conn ticket
                           (conj (if installed? [] schema)
                                 {:simmis.eval/command id :simmis.eval/actor actor
                                  :simmis.eval/definition basis})))
          (let [result (execute! control batch)
                scorecard (get-in result [:scorecard :scorecard/content-id])]
            (check (uuid? scorecard) :incomplete)
            (publish! host id scorecard))))
      (let [row (d/entity @conn [:simmis.eval/command id])
            saved (report control row)]
        {:receipt {:command command :scorecard (:id saved)} :report saved}))))
