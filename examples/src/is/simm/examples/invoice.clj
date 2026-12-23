(ns is.simm.examples.invoice
  "An embedded invoice-policy simulation. The host owns a company's active
   policy and review decisions. Dvergr owns the scored attempts in its room."
  (:require [clojure.java.io :as io]
            [datahike.api :as db]
            [dvergr.discourse :as discourse]
            [dvergr.room.store.datahike :as datahike]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.roster :as roster]
            [dvergr.catalog.checker :as checker]
            [dvergr.catalog.workspace :as workspace]
            [is.simm.examples.invoice.review :as review]
            [is.simm.simulation :as simulation]
            [org.replikativ.spindel.core :as spindel]))

(defn company [room]
  (review/open room (slurp (io/resource "is/simm/examples/invoice/policy.clj"))))

(def active-policy review/active)
(def proposal review/proposal)
(def pending-ids review/pending-ids)
(def decide! review/decide!)

(defn- with-company [cfg room-id f after-release!]
  (let [conn (try (db/connect cfg)
                  (catch Throwable t
                    (try (after-release!)
                         (catch Throwable e (.addSuppressed t e)))
                    (throw t)))
        cleanup-lock (Object.)
        cleanup (volatile! (list #(db/release conn) after-release!))]
    (letfn [(close! []
              (locking cleanup-lock
                (loop []
                  (when-let [step (first @cleanup)]
                    (let [report (try (step)
                                      (catch Throwable e
                                        (throw (ex-info "Company cleanup requires recovery"
                                                        {:type ::close-pending :room-id room-id
                                                         :retry-close! close!} e))))]
                      (when (= :stuck (:status report))
                        (throw (ex-info "Company room close requires recovery"
                                        {:type ::close-pending :room-id room-id
                                         :report report :retry-close! close!}))))
                    (vswap! cleanup rest)
                    (recur)))))]
      (let [[result body-error]
            (try
              (let [room (discourse/make-room {:id room-id :ctx (ctx/world) :store (datahike/make conn)})]
                (vswap! cleanup conj #(discourse/close-room! room))
                (let [repo (workspace/open-memory-workspace! room)
                      repo-cfg (:config @repo)]
                  (vswap! cleanup #(list* (first %) (fn [] (db/release repo))
                                         (fn [] (db/delete-database repo-cfg)) (rest %))))
                (let [company (company room)]
                  ;; Predict the coding prompt against the same baseline the candidate forks.
                  (workspace/seed! room {"/repo/policy.clj" (:source (active-policy company))})
                  [(f company) nil]))
              (catch Throwable t [nil t]))]
        (try (close!)
             (catch Throwable t
               (when body-error (.addSuppressed t body-error))
               (throw t)))
        (when body-error (throw body-error))
        result))))

(defn with-stored-company
  "Open an existing host database and close the room and connection after f.
   If the room close needs recovery, throws with :retry-close! in ex-data.
   Invoke that function from the host to retry close and dispose of the
   retained resources. It is safe to call again after success."
  [cfg room-id f]
  (with-company cfg room-id f (constantly nil)))

(defn with-demo-company
  "Run f in a temporary company. Supports the same close recovery as with-stored-company."
  [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :keep-history? false :schema-flexibility :write :value-caps :default}]
    (db/create-database cfg)
    (with-company cfg (keyword (str "invoice-" (random-uuid))) f #(db/delete-database cfg))))

(defn coder [source]
  (roster/make-agent (roster/make-roster {:id :invoice/team})
                     {:id :coder :tools #{} :sandbox #{}
                      :program {:kind :sci :source source :entrypoint 'invoice.coder/main
                                :args [] :timeout-ms 30000}}))

(defn coder-source []
  (slurp (io/resource "is/simm/examples/invoice/coder.clj")))

(defn default-coder []
  (coder (coder-source)))

(defn requires-approval?
  "Execute a captured policy in Dvergr's bounded checker SCI context."
  [source amount-cents]
  (let [runner "\n(defn check [amount] {:checks {:approval (requires-approval? amount)} :reward 0})"
        verdict (checker/run-checker (str source runner) amount-cents)]
    (get-in verdict [:checks :approval])))

(defn- evaluator [threshold]
  (evaluation/make-evaluator
   {:id :invoice/threshold :version 1
    :basis [:invoice/approval-boundary-v1 threshold]
    :capture (fn [{room :world/room}]
               (get (workspace/read-tree room "/out" {:strict? true}) "/out/policy.clj"))
    :observe (fn [{:keys [default result] source :execution/evidence}]
               (assoc default :source source :completed? (= :completed (:run/status result))))
    :verify (fn [_ {:keys [source completed?]}]
              (let [passes? (fn [amount expected]
                              (and completed? (string? source)
                                   (try (= expected (requires-approval? source amount))
                                        (catch Exception _ false))))
                    checks {:below (passes? (dec threshold) false)
                            :at (passes? threshold true)
                            :above (passes? (inc threshold) true)}]
                {:checks checks :reward (if (every? true? (vals checks)) 1.0 0.0)}))}))

(defn- experiment-value! [task]
  ;; The company world has its own scope. Interrupting this host read alone
  ;; would leave the experiment running after its payer has been released.
  (try
    (let [result (spindel/value task)]
      (spindel/await-joined task)
      result)
    (catch Throwable e
      (when (instance? InterruptedException e) (spindel/cancel-task! task))
      (loop []
        (when-not (try (spindel/await-joined task)
                       (catch InterruptedException _ (spindel/cancel-task! task) false))
          (recur)))
      (throw e))))

(defn propose!
  "Run the host-selected coding agent on a snapshot. The receipt identifies
   the exact source available for host review, even if another proposal wins."
  ([company team threshold] (propose! company team threshold nil))
  ([{:keys [room] :as company} team threshold proposed-source]
   (when-not (and (integer? threshold) (<= 1 threshold 1000000000))
     (throw (ex-info "threshold-cents must be an integer between 1 and 1000000000" {})))
   (when-not (or (nil? proposed-source)
                 (and (string? proposed-source) (<= 1 (count proposed-source) 16384)))
     (throw (ex-info "proposedSource must contain 1 to 16384 characters" {})))
   (let [{:keys [revision source]} (active-policy company)
         files {"workflow.edn" (slurp (io/resource "is/simm/examples/invoice/workflow.edn"))
                "fixtures/repo/policy.clj" source
                "fixtures/request.edn" (pr-str (cond-> {:threshold-cents threshold}
                                                  proposed-source (assoc :proposed-source proposed-source)))}
         {:keys [attempts scorecard]}
         (spindel/with-world (:ctx room)
           (experiment-value! (simulation/simulate room team
                                               {:name "invoice-approval" :files files :candidates [:coder]}
                                               (evaluator threshold))))
         [attempt] attempts
         id (:attempt/id attempt)
         entry (first (:scorecard/entries scorecard))]
     (when-not (and id (= id (:attempt/id entry)))
       (throw (ex-info "Evaluation produced no scored proposal" {})))
     (let [proposal {:id id :base revision :scorecard (:scorecard/content-id scorecard)
                     :checks (get-in attempt [:attempt/receipt :attempt/checks]) :passed? (:passed? entry) :reward (:reward entry)
                     :diff {:path "/repo/policy.clj" :before source
                            :after (get-in attempt [:attempt/evidence :source])}}]
       (review/record! company proposal)))))
