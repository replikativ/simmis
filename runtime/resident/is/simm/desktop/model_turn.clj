(ns is.simm.desktop.model-turn
  "Explicit, bounded room hires. The supervisor owns the routes and grant.
   Journal the intent before egress and the answer before public delivery."
  (:require [is.simm.desktop.access :as access]
            [clojure.string :as str]
            [dvergr.activity :as activity]
            [dvergr.agent.checkpoint :as checkpoint]
            [is.simm.desktop.incident :as incident]
            [replikativ.metrics :as metrics]
            [dvergr.agent.program :as program]
            [dvergr.agent.run :as run]
            [dvergr.room.operation :as operation]
            [dvergr.resource.statement :as statement]
            [dvergr.agent.workspace :as ws]
            [dvergr.agent.harness :as harness]
            [dvergr.discourse :as d]
            [dvergr.discourse.enrichment :as enrichment]
            [dvergr.tools :as tools]
            [is.simm.desktop.model-context :as context]
            [is.simm.desktop.discovery :as discovery]
            [is.simm.desktop.programs :as programs]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.large :as large]
            [is.simm.desktop.memory-fs :as memory-fs]
            [is.simm.desktop.maintenance :as maintenance]
            [is.simm.desktop.coverage :as coverage]
            [is.simm.desktop.rollup :as rollup]
            [is.simm.desktop.rehearsal :as rehearsal]
            [is.simm.desktop.requests :as requests]
            [is.simm.desktop.receipts :as receipts]
            [is.simm.desktop.research :as research]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.models :as catalog]
            [is.simm.desktop.allowance :as allowance]
            [org.replikativ.spindel.core :as sp]
            [hasch.core :as hasch]
            [is.simm.desktop.speaker :as speaker]
            [is.simm.desktop.steps :as steps]
            [is.simm.desktop.run-family :as family]
            [is.simm.desktop.world-tools :as world-tools]
            [is.simm.rooms.journal :as journal]))

(def routes {"rehearsal" "local-rehearsal" "luna" "codex-subscription-luna-6"})
(def ^:dynamic *live?* false)
(def ^:dynamic *extra-models* [])
(def ^:dynamic *preferences* {})

(defn offered
  "The routes rooms may choose from."
  [luna? models]
  (into (cond-> ["rehearsal"] luna? (conj "luna")) models))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(declare install!)

(defn- tool-events [turn messages]
  ;; The activity envelope can contain arguments, results and reasoning.
  ;; Only names of tools offered to this assignment leave the private trace.
  (let [allowed (set (get-in turn [:context :tools]))
        run (parse-uuid (:run turn))]
    (->> messages
         (filter #(and (= run (activity/message-run-id %)) (= (:endpoint turn) (:from %))))
         (mapcat activity/message-activities)
         (keep #(when (and (= run (:activity/run-id %)) (= :tool (:activity/kind %)))
                  (when-let [tool (allowed (:activity/tool-name %))]
                    (cond-> {:tool tool}
                      (#{:failed :cancelled} (:activity/status %))
                      (assoc :failure (case (:activity/outcome %)
                                        "clojure-eval/web-helper-unavailable" :web-helper
                                        "http/domain-denied" :domain
                                        "clojure-eval/cancelled" :cancelled
                                        :evaluation))))))
         (take-last 32) vec)))

(defn open! [control notify! personal?]
  (do
    (install!)
    (let [active (atom nil)]
      ;; Owned and drained by the room. The durable activity log supplies
      ;; the final projection even if the last notification arrives late.
      (d/on-each-message
       control
       (fn [message]
         (when-let [{:keys [turn]} @active]
           (let [names (mapv :tool (tool-events turn [message]))]
             (when (seq names)
               (let [[before after] (swap-vals! active
                                                (fn [a]
                                                  (if (= (:run turn) (:run a))
                                                    (update a :recent-tools #(vec (take-last 32 (into % names)))) a)))]
                 (when (not= before after) (notify!))))))))
      {:preferences *preferences* :personal? personal?
       :aliases routes
       :routes (offered *live?* *extra-models*)
       :families (atom {}) :active active :blocked? (atom false) :recovery-since (atom nil)})))

(defn route-spec [models route]
  (when (some #{route} (:routes models))
    (context/resolve-model {:route route :model (get (:aliases models) route route)})))

(defn fold [s {:keys [op run result position] :as row}]
  (let [s (assoc s :position position)]
    (case op
      :ask-model (-> (reduce #(assoc-in %1 [:wiki-runs (:id %2)] run) s (get-in row [:maintenance :posts]))
                     (receipts/record row)
                     (assoc-in [:turns run] (assoc row :status :running))
                     (cond-> (not (:wiki-cursor row)) (assoc-in [:trigger-run (:trigger row)] run))
                     (update :run-order conj run)
                     (cond-> (:wiki-cursor row) (update :wiki-index coverage/admit row))
                     (cond-> (:wiki-cursor row)
                       (update-in [:activities (:activation row) :plan]
                                  #(maintenance/schedule (assoc % :cursor (:wiki-cursor row) :last-run run)
                                                         (:started row)))))
      :steer-model (-> s (receipts/record row)
                       (update-in [:turns run :guidance] (fnil conj []) (select-keys row [:command :text])))
      :guidance-taken (update-in s [:turns run :guidance]
                                 (partial mapv #(if (:step %) % (assoc % :step (:step row)))))
      :stop-model (-> s (receipts/record row)
                      (assoc-in [:turns run :status] :stopping))
      :model-evaluated
      (cond-> (assoc-in s [:turns run :measurement] result)
        (and (get-in s [:turns run :batch-basis])
             (or (get-in result [:job :mismatch])
                 (not (#{:batch-busy :sampling :batch-stopped} (:phase result)))))
        (update :experiments disj run))
      :model-result
      (let [pending (:pending-route s)
            ;; The assignment revision also fences workspace access. Advance it
            ;; only after the old Run has finished its tools and archived edits.
            s (if (and pending (= run (:after-run pending)))
                (agents/change (dissoc s :pending-route) (assoc pending :position position))
                s)
            {:keys [submitted]} result
            s (requests/admit s run (:asked result))
            s (if (seq submitted) s
                (reduce #(update %1 :wiki-runs dissoc (:id %2)) s (get-in s [:turns run :maintenance :posts])))]
        (reduce (fn [state {:keys [workspace memory] :as submission}]
                  ;; The next Run in this workspace goes on from here.
                  ;; It is the same for all who ask, but what each asked for stays apart.
                  (cond-> state
                    workspace
                    (update-in [:submitted [workspace memory]]
                               (fn [prior]
                                 (let [actor (get-in s [:turns run :actor])]
                                   (assoc submission :by (cons (assoc (select-keys submission [:proposal :oid]) :actor actor)
                                                               (remove (comp #{actor} :actor) (:by prior)))))))))
                (update-in s [:turns run] merge
                           (cond-> (dissoc result :asked :submitted)
                             (seq submitted) (assoc :reviews (into [] (comp (map :proposal) (distinct)) submitted))))
                submitted))
      :model-published
      (let [{:keys [actor agent session requests ended]} (get-in s [:turns run])]
        (cond-> (assoc-in s [:turns run :published?] true)
          (seq requests) (update :pending-answers merge (zipmap (filter #(= :open (get-in s [:requests % :status])) requests) (repeat ended)))
          (get-in s [:turns run :batch-basis]) (update :experiments (fnil conj #{}) run)
          (get-in s [:turns run :suggestion]) (assoc-in [:suggestions run] (get-in s [:turns run :suggestion]))
          session (assoc-in [:direct-head [actor agent session]] run))))))

(defn receipt [{:keys [state models]} id]
  (when-let [turn (get-in @state [:turns id])]
    (let [{:keys [run recent-tools preview step waiting-for-helpers?]} @(:active models)]
      (cond-> (select-keys turn [:run :command :agent :handle :route :model :model-spec :status :started :ended
                                 :budget-at-start :handoff :guidance :usage :usage-incomplete? :charged :accounting :settlement-status :execution-status :settled? :published? :trigger :direct :silent? :continue-from :history :trimmed? :context :presented :project :harness :recent-tools :tool-events :suggestion :review-unavailable :source :citation])
        (and (:parent turn) (not (:direct turn))) (assoc :request-thread (:parent turn))
        (and (= run id) waiting-for-helpers? (= :running (:status turn))) (assoc :waiting-for-helpers? true)
        (and (= run id) (seq preview) (= :running (:status turn))) (assoc :preview (steps/prose preview) :step step)
        (= :failed (:status turn)) (assoc :failure (steps/failure turn))
        ;; What the provider or Dvergr reported, for the person who can act on it.
        (and (= :failed (:status turn)) (string? (:reason turn)))
        (assoc :failure-detail (subs (:reason turn) 0 (min 400 (count (:reason turn)))))
        (and (= run id) (seq recent-tools)) (assoc :recent-tools recent-tools)
        (:maintenance turn) (assoc :wiki-sources (mapv :id (get-in turn [:maintenance :posts]))
                                   :wiki-basis (select-keys (:maintenance turn) [:memory :basis :policy :journal]))
        (seq (:reviews turn)) (assoc :reviews (:reviews turn))
        (:published? turn) (assoc :message (:response turn))))))

(defn history [{:keys [state]} {:keys [before]}]
  ;; Admission order survives replay and ties in the clock. Keep prompts,
  ;; tool arguments and workspace contents out of this listing.
  (let [{:keys [run-order turns]} @state
        ids (if before
              (let [tail (drop-while #(not= before %) run-order)]
                (check (seq tail) :invalid)
                (next tail))
              run-order)
        page (vec (take 31 ids))]
    {:older (when (> (count page) 30) (nth page 29))
     :rows (mapv (fn [id]
                   (let [t (get turns id)]
                     (cond-> (select-keys t [:run :handle :status :started :ended :trigger :settled? :charged])
                       (:published? t) (assoc :response (:response t)))))
                 (take 30 page))}))

(defn- guest-view
  "The part of `view` that people need who do not own the room, once the owner
   lets them start one of its agents. Drafts only of their own Runs, and never
   what the owner has or spends."
  [{:keys [models state] :as host} actor]
  (let [s @state
        open (filter #(and (:active %) (access/shared? host (:id %))) (vals (:roster s)))]
    (when-let [routes (when (seq open)
                        (vec (distinct (filter (set (:routes models)) (map #(:route (agents/effective s %)) open)))))]
      {:personal? false
       :routes routes :catalog (catalog/catalog (:aliases models) routes)
       :blocked? @(:blocked? models)
       :runs (mapv (fn [id]
                     (let [mine? (= actor (get-in s [:turns id :actor]))]
                       (cond-> (select-keys (receipt host id)
                                            (cond-> [:run :agent :handle :trigger :status :published? :silent? :failure]
                                              mine? (conj :request-thread :preview :step :guidance :waiting-for-helpers?)))
                         mine? (assoc :mine? true))))
                   (take 12 (:run-order s)))})))

(defn- owner-view [{:keys [models state control] :as host} actor]
  (let [defaults (into {} (keep (fn [w]
                                  (when (:workspace/default? w)
                                    [(:workspace/actor w) (str (:workspace/id w))])))
                       (ws/workspaces control))]
    {:workspaces (into {} (for [[id a] (:roster @state)
                                :let [workspace (defaults (:actor a))] :when workspace]
                            [id workspace]))
     :position (:position @state)
     :active (when-let [run (:run @(:active models))]
               (select-keys (get-in @state [:turns run]) [:agent :run :route :model-spec]))
     :pending (some-> (:pending-route @state) (select-keys [:agent :route :after-run]))
     :routes (:routes models) :personal? (:personal? models)
     :catalog (catalog/catalog (:aliases models) (:routes models))
     :route (:room-route @state) :version (:model-version @state 0)
     :blocked? @(:blocked? models)
     :runs (mapv #(cond-> (receipt host %)
                    (= actor (get-in @state [:turns % :actor])) (assoc :mine? true))
                 (take 12 (:run-order @state)))}))

(defn capture-view
  "Capture live controls once. Apply the host's review visibility rules
   before deferring any reads. Only pinned data and the settled cache are
   needed to finish the view."
  [{:keys [models control organization conn] :as host} actor admin? authorize]
  (when models
    (let [active @(:active models)
          host (assoc-in host [:models :active] (delay active))
          view ((if admin? owner-view guest-view) host actor)]
      (when view
        (let [view (if admin? (authorize host view) view)
              org @organization
              account {:organization (delay org) :room-id (:room-id host)}
              db @conn
              room-id (:id control)
              cache (:families models)]
          (delay
            (let [{:keys [available unfunded budget]} (allowance/funds account)]
              (cond-> (assoc view :unfunded unfunded)
                admin? (assoc :microdollars available :budget budget
                              :runs (family/recent db room-id cache (:runs view)))))))))))

(defn view
  "Models, money and recent Runs for a trusted synchronous caller."
  [host actor]
  (some-> (capture-view host actor (access/can? host actor :admin) (fn [_ view] view)) deref))

(defn- request! [room {:keys [actor endpoint text trigger run message parent direct wiki-cursor maintenance unaddressed]}]
  (let [id (parse-uuid trigger)]
    (cond
      wiki-cursor
      (let [source (peek (:posts maintenance))
            post (speaker/lookup-message room (parse-uuid (:id source)))]
        (check (= [(:author source) (:text source)] [(str (:from post)) (:content post)]) :stale)
        post)
      message
      (let [post (speaker/lookup-message room id)]
        (check (= [(keyword actor) :team text] ((juxt :from :to :content) post)) :stale)
        post)
      :else
      (let [meta {:role :user :audience (if unaddressed #{} #{endpoint}) :object {:kind ::request :id (parse-uuid run)}}
            ;; What somebody says in the room begins a thread of its own. The
            ;; exchange before it is what the agent recalls, not its place.
            msg (if (and parent (not direct))
                  (let [prior (speaker/lookup-message room (parse-uuid parent))]
                    (check prior :stale)
                    (d/reply (keyword actor) nil text prior meta))
                  (assoc (d/message (keyword actor) nil text nil meta) :thread-root-id id))]
        (speaker/ensure-post! room (d/with-recipients (assoc msg :id id) #{:team endpoint}))))))

(defn- entitled?
  "Whether the person a Run works for may still start this agent."
  [host turn]
  (access/asks? host (:actor turn) (:agent turn)))

(defn- phase! [{:keys [models]} run phase]
  (when-let [active (:active models)]
    (swap! active #(if (= run (:run %))
                     (assoc % :phase phase :since-ns (System/nanoTime))
                     %))))

(defn- stage! [host run stage elapsed-ns]
  (phase! host run (if elapsed-ns :execute stage))
  (when elapsed-ns
    (metrics/observe! :simmis_run_stage_seconds {:stage stage} (/ elapsed-ns 1e9))))

(defn- publish! [{:keys [control] :as host} {:keys [run endpoint answer status published? response] :as turn}]
  (when (and (= status :completed) (not (:silent? turn)) (not published?)
             (incident/at! :publish run #(entitled? host turn)))
    (phase! host run :publish)
    (let [parent (incident/at! :request run #(request! control turn))
          reply (incident/at! :reply run #(d/reply endpoint :team answer parent
                                                   {:role :assistant :run-id (parse-uuid run)}))]
      ;; The post may already exist even when its acknowledgement is lost.
      (incident/at! :post run #(speaker/ensure-post! control (assoc reply :id (parse-uuid response))))
      (incident/at! :acknowledge run #(journal/record! host fold {:op :model-published :run run})))))

(defn- reconcile
  "A Run can finish before the answer reaches the journal. Report the
   durable execution and its debit independently of answer publication."
  [room id result]
  (let [{:keys [run settled?] :as facts} (harness/receipt room id)
        ;; A receipt covers the coordinator's own wallet. Read the ledger once
        ;; at settlement for the total, including nested and discarded helpers.
        ;; The bounded tree shown in the UI can omit some of them.
        family (when (and settled? run (seq (run/runs room {:parent-run-id run :limit 1})))
                 (statement/subtree room run))]
    (merge {:settled? false} result
           (statement/plain
            (cond-> (dissoc facts :run)
              (:subtree-charged family) (assoc-in [:accounting :family-charged] (:subtree-charged family))
              (pos? (:subtree-unpaid family 0)) (assoc :usage-incomplete? true))))))

(defn- result! [{:keys [state control] :as host} id result]
  (phase! host id :record)
  (let [run-id (parse-uuid id)
        turn (get-in @state [:turns id])
        events (incident/at! :evidence id #(tool-events turn (d/messages control {:run-ids #{run-id} :limit 32})))
        receipt (incident/at!
                 :receipt id
                 #(let [r (reconcile control run-id result)]
                    (cond-> r
                      (seq events) (assoc :recent-tools (mapv :tool events) :tool-events events)
                      (and (= :credit (steps/failure r)) (:limited? (allowance/funds host)))
                      (assoc :room-limit? true))))]
    (incident/at! :record-result id
                  #(journal/record! host fold {:op :model-result :run id
                                               :result (assoc receipt :ended (System/currentTimeMillis))})))
  (publish! host (get-in @state [:turns id])))

(defn- changed-hands?
  "Whether a Run worked for an earlier owner of the room."
  [host turn]
  (not= (:room-owner turn) (access/owner host)))

(defn- block! [models]
  (reset! (:blocked? models) true)
  (when-let [since (:recovery-since models)]
    (compare-and-set! since nil (System/currentTimeMillis))))

(defn- start-afresh!
  "End what the agents of a room keep: their workspaces, REPL sessions and
   programs. All of it can quote Memories that only an earlier owner may read,
   so without this no agent works again."
  [{:keys [control models] :as host}]
  (try (programs/end! host)
       (run! ws/discard! (ws/workspaces control))
       (catch Exception e
         (block! models)
         (incident/report! :restore nil e))))

(defn recover! [{:keys [state] :as host}]
  ;; The room has already reconciled native orphan Runs and wallet leases.
  ;; Uncertain dispatches must never be retried automatically.
  (doseq [[id turn] (:turns @state)]
    (case (:status turn)
      (:running :stopping) (result! host id {:status :interrupted :usage-incomplete? true})
      :completed (publish! host turn)
      nil))
  ;; Programs outlast the server, which may have stopped while the room changed hands.
  (when-let [last-run (get-in @state [:turns (first (:run-order @state))])]
    (when (changed-hands? host last-run) (start-afresh! host)))
  ;; The ledger has closed the wallets of Runs that a restart interrupted.
  (allowance/settle! host))

(defonce ^:private suggestions (atom {}))

(defn- offer! [id offer]
  (let [[before _] (swap-vals! suggestions
                               #(if (and (contains? % id) (nil? (get % id)))
                                  (assoc % id offer) %))]
    (and (contains? before id) (nil? (get before id)))))

(def suggestion-tool
  (assoc research/tool
         :effect :reads
         :authorize (fn [_ _] {:decision :authorized :sources #{::proposal}})
         :execute (fn [input {:keys [run-id]}]
                    (let [spec (research/suggestion (or (:source input) (get input "source"))
                                                    (or (:frequency input) (get input "frequency")))]
                      (if (and spec (offer! run-id spec))
                        {:type :success :content "Suggested for review in Activity → Automations. Nothing is scheduled."}
                        {:type :error :error "Choose a listed source and frequency. One proposal per Run."})))))

(defn install! []
  (rehearsal/install!)
  (tools/register! suggestion-tool)
  (tools/register! requests/event-tool)
  (tools/register! requests/tool))

(defn- usage [{:keys [run/metrics]}]
  (let [{:keys [used by-type unreported-types]} (:usage metrics)]
    {:model (:model metrics)
     :harness (select-keys metrics [:inputs-id :prompt-id :model-steps])
     :usage-incomplete? (boolean (seq unreported-types))
     :usage (cond-> {:tokens (or by-type {})}
              used (assoc :microdollars (long used)))}))

(defn- outcome [result suggestion]
  (let [value (:run/value result)]
    (merge
     (usage result)
     (case (:run/status result)
       :completed
       (cond
         suggestion
         {:status :completed :suggestion suggestion
          :answer (str "I suggest checking " (:title suggestion) " via " (:provider suggestion)
                       ". " (:label suggestion) ". The room administrator can review the schedule here.")}
         (enrichment/silent-reply? value) {:status :completed :silent? true}
         (and (string? value) (not (str/blank? value)) (<= (count value) 16000))
         {:status :completed :answer value}
         :else {:status :failed :reason :invalid})
       :cancelled {:status :cancelled}
       {:status :failed :reason (or (:run/error result) (:run/reason result) (:run/status result))})
     (when (= :review (:run/settlement-status result))
       {:edits :dropped}))))

(defn- subject
  "What a proposal and its commits are called: how the request begins, after the
   names of those it is for."
  [{:keys [text maintenance]}]
  (let [text (str/replace (or text "") #"^\s*(@[\w-]+[,:]?\s+)+" "")
        line (some->> (str/split-lines text) (map str/trim) (remove str/blank?) first)]
    (cond maintenance "Update the wiki"
          (nil? line) "Changes of a Run"
          (<= (count line) 100) line
          :else (str (subs line 0 99) "…"))))

(defn- submit!
  "Make what a finished Run wrote to its Memories proposals. `seed` says from
   which proposal it started. Otherwise it continues what its workspace has
   proposed before, on the state of the Memory that the workspace has caught up
   with. Nothing that it wrote is left out: what cannot be accepted
   as it is says so in the proposal."
  [{:keys [file-conn state propose!] :as host} w {:keys [run actor agent handle revision-plan maintenance] :as turn} result seed]
  (when (and (= :completed (:run/status result)) (= :merged (:run/settlement-status result)))
    (try
      (let [{:keys [changes project]} (memory-fs/review-input w file-conn (:memory-authority turn))
            workspace (str (:workspace/id w))
            changes (for [{:keys [memory basis] :as change} changes
                          :when (or (nil? seed) (= memory (:memory seed)))]
                      (let [change (if maintenance
                                     (memory-fs/complete-markdown! w change
                                       (partial maintenance/journal-links
                                        (assoc maintenance :summaries (rollup/render run (:siblings maintenance) (:run/value result)))))
                                     change)
                            prior (when-not seed (get-in @state [:submitted [workspace memory]]))
                            _ (check (discovery/may-propose? (:memory-authority turn) memory) :denied)
                            writes (memory-fs/written change (:revision (or seed prior) basis))]
                        (merge change
                               {:ran (programs/ran (parse-uuid run) memory) :files writes}
                               (cond seed {:from {:oid (:tip revision-plan)}
                                           (if (:stack revision-plan) :builds-on :proposal) (:review revision-plan)}
                                     prior (let [{[{:keys [proposal oid] :as mine}] true others false} (group-by #(= actor (:actor %)) (:by prior))]
                                             (assoc (if mine {:from {:oid oid :onto basis} :proposal proposal} {:from {:revision basis}})
                                                    :others others))
                                     :else {:from {:revision (memory-fs/first-proposal-basis change writes)}}))))
            changes (into [] (filter (comp seq :files)) changes)
            _ (check (<= (count changes) 8) :limit)
            answer (when maintenance
                     (maintenance/assess
                      (assoc maintenance :snapshot (:before (first changes)))
                      (for [{:keys [before basis files] :as change} changes]
                        (assoc change :notes (for [[path bytes] files]
                                               {:path path :before (files/source before path basis) :after (files/decode bytes)})))))
            title (subject turn)
            name (str/replace handle #"^@" "")
            submitted (into []
                        (keep (fn [{:keys [memory files from proposal others builds-on revision ran]}]
                                (when-let [made (propose! actor memory
                                                  {:from from :files files :ran ran :proposal proposal :parent (some-> builds-on parse-uuid)
                                                   :others others :asked? (not (or maintenance (:activation turn)))
                                                   :title title :message (str title "\n\nRun " run)
                                                   :branch (str name "/" (or (not-empty (files/slug title)) "changes"))
                                                   :agent name :author (str name " <" agent "@agents.simmis.invalid>")
                                                   :run run :room (:room-id host)
                                                   ;; Only a new, unambiguous conversation can become a review
                                                   ;; thread. Existing threads retain their original routing.
                                                   :thread (when-not (or seed (next changes) (:message turn)
                                                                         (and (:parent turn) (not (:direct turn))))
                                                             (:trigger turn))})]
                                  {:proposal (:id made) :memory memory :oid (:own made) :version (:version made)
                                   :workspace workspace :revision revision})))
                        changes)]
        (cond-> (or answer {})
          (and project (not maintenance)) (assoc :project project)
          (seq submitted) (assoc :submitted submitted)))
      (catch Exception e
        ;; A projection failure must not lose an already settled answer.
        (when-not (:reason (ex-data e))
          (incident/report! :proposal run e))
        (cond-> {:review-unavailable (or (:reason (ex-data e)) :unavailable)}
          maintenance (assoc :answer "Wiki draft withheld. Check source links and the current Memory revision."))))))

(defn- preview! [{:keys [models notify!]} run step delta]
  ;; Only the current step, bounded and transient. The final answer goes
  ;; through normal publication. Throttle invalidations, never provider IO.
  (when (and (string? delta) (seq delta))
    (let [now (System/nanoTime)
          [old new] (swap-vals! (:active models)
                                 (fn [a]
                                   (if (and (= run (:run a)) (>= step (:step a 0)))
                                     (let [before (if (= step (:step a)) (:preview a) "")
                                           text (str before (subs delta 0 (min (count delta) (- 8000 (count before)))))]
                                       (cond-> (assoc a :preview text :step step :progress-ns now)
                                         (and (not= text before)
                                              (or (nil? (:notice a)) (> (- now (:notice a)) 150000000)))
                                         (assoc :notice now)))
                                     a)))]
      (when (not= (:notice old) (:notice new)) (notify!)))))

(defn- waiting! [{:keys [models notify!]} run waiting?]
  (let [[before after] (swap-vals! (:active models)
                                   #(if (and (= run (:run %)) (not= waiting? (:waiting-for-helpers? %)))
                                      (let [now (System/nanoTime)]
                                        (assoc % :waiting-for-helpers? waiting? :since-ns now :progress-ns now))
                                      %))]
    (when (not= before after) (notify!))))

(defn- next-step!
  "Between two model calls: fetch more credit if needed and return what the
   person has added meanwhile."
  [{:keys [models state notify!] :as host} run step]
  (let [turn (get-in @state [:turns run])]
    (when-not (:max-microdollars turn)
      (allowance/refill! host (get-in turn [:model-spec :model]))))
  (locking state
    (let [turn (get-in @state [:turns run])
          notes (seq (remove :step (:guidance turn)))]
      (when (and (= run (:run @(:active models))) (= :running (:status turn)))
        (swap! (:active models) assoc :preview "" :step step :progress-ns (System/nanoTime))
        (when notes
          (journal/record! host fold {:op :guidance-taken :run run :step step})
          (notify!)
          (str/join "\n\n" (map :text notes)))))))

(defn- work! [{:keys [control workspace!] :as host} {:keys [endpoint] :as turn} stop? enter!]
  (let [id (parse-uuid (:run turn))]
    (request! control turn)
    (let [[system & conversation] (context/messages host turn)
          presented (context/presented (into [system] conversation))
          w (workspace! endpoint (context/separate? turn))]
      (swap! suggestions assoc id nil)
      (requests/open! id)
      (try
        (when-not (context/separate? turn)
          (enter! :restore)
          (programs/go-on! host w endpoint)
          (enter! :prepare))
        (memory-fs/catch-up! w (:file-conn host) (memory-fs/writable (:memory-authority turn)))
        (let [seed (when-let [{:keys [memory review tip] :as plan} (:revision-plan turn)]
                     (assoc plan :revision
                            (memory-fs/seed! w memory (partial (:copy-proposal! host) memory review tip))))
              workflow (:workflow turn)
              definition (if workflow
                           (context/workflow-agent turn (memory-fs/seeded-file w seed (:path workflow)))
                           (context/agent-def turn (context/prompt host w system (:memory-authority turn))))
              _ (enter! :execute)
              handle (sp/with-world (:ctx control)
                       ;; One journaled identity for admission, the Run and its wallet.
                       (program/hire-in!
                        control control definition endpoint
                        {:task (if workflow system (context/task-text (butlast conversation) (last conversation)))
                         :op-id id :from (keyword (:actor turn)) :workspace (:workspace/id w)}
                        {:id id :allocation (allowance/draw-policy control)
                         :guidance-ready? (:guidance-ready? @(:active (:models host)))
                         :on-stage (operation/named ::stage (partial stage! host (:run turn)))
                         :on-wait (operation/named ::wait (partial waiting! host (:run turn)))
                         :on-text (operation/named ::preview (partial preview! host (:run turn)))
                         :take-guidance! (operation/named ::guidance (partial next-step! host (:run turn)))}))]
          ;; An operation replay is a durable view, never a new handle.
          ;; Without the journaled answer we cannot reconstruct a proposal.
          (if-not (program/run-handle? handle)
            {:status :interrupted :usage-incomplete? true}
            (do
              (when @stop? (program/cancel! control id))
              (let [result (sp/with-world (:ctx control) @handle)]
                (when (= :review (:run/settlement-status result))
                  (harness/abandon-automatic! control id))
                ;; Like its files and its REPL session, what it left running is there for the next Run.
                (when (and (= :completed (:run/status result)) (= :merged (:run/settlement-status result)) (not (context/separate? turn)))
                  (enter! :handover)
                  (programs/hand-over! host id w endpoint)
                  (enter! :execute))
                (let [reply (merge (outcome result (get @suggestions id))
                                   {:presented presented :workspace (str (:workspace/id w))}
                                   (when-let [tried (seq (world-tools/tried id))] {:tried (vec tried)})
                                   (submit! host w turn result seed))
                      asked (requests/of-run id)
                      reply (cond-> reply
                              (and (seq asked) (= :completed (:status reply)) (not (:silent? reply))) (assoc :asked asked))]
                  (if (and (:maintenance turn) (= :completed (:status reply)))
                    (assoc reply :silent? (boolean (and (:wiki-cursor turn)
                                                        (not (:submitted reply))
                                                        (not (:review-unavailable reply))
                                                        (= :merged (:run/settlement-status result))))
                                 :answer (if (= :merged (:run/settlement-status result))
                                                         (:answer reply) "Wiki work could not settle. No changes submitted."))
                    reply))))))
        (finally
          (swap! suggestions dissoc id)
          (requests/forget! id)
          (programs/forget! id)
          (world-tools/forget! id)
          (when (context/separate? turn)
            (try (ws/discard! w)
                 (catch Exception e (incident/report! :discard id e))))
          ;; Completed Runs relinquish their checkpoint in the terminal
          ;; transaction. Leave held records and other rooms' pins alone.
          (try (checkpoint/sweep-embedded! control)
               (catch Exception e
                 (incident/report! :checkpoint id e))))))))

(defn- perform!
  "Do the work of a Run. What goes wrong before the hire is a failure like any
   other: nothing was sent that needs recovery, and other Runs can go on."
  [host turn stop?]
  (let [stage (volatile! :prepare)]
    (try (work! host turn stop? #(do (phase! host (:run turn) %) (vreset! stage %)))
         (catch Exception e
           (when-not (#{:prepare :restore} @stage) (throw e))
           (incident/report! @stage (:run turn) e)
           ;; `:invalid` would say that the answer was too long.
           {:status :failed :settled? true :reason (or (#{:stale :denied :missing} (:reason (ex-data e))) :unavailable)}))))

(defn- request-repair!
  "A follow-up is a fresh room command. Recovery never replays paid work."
  [{:keys [repair!]} {:keys [repair run agent route review]} {:keys [submitted]}]
  (when (and repair repair! (= 1 (count submitted)))
    (let [{:keys [proposal oid]} (first submitted)]
      (when (or (nil? review) (= review proposal))
        (repair! {:run run :tip oid}
                 {:command (str (hasch/uuid [::repair run proposal oid]))
                  :agent agent :route route :review proposal :repair repair
                  :text "Automatic repair requested by the owner. Fix the failing required checks and rerun the relevant tests."})))))

(defn record-measurement! [{:keys [state measure! notify!] :as host} {:keys [run measurement] :as turn}]
  (let [result (try (measure! turn)
                    (catch Exception e
                      (when-not (= :check-failed (:phase measurement))
                        (incident/report! :evaluate run e))
                      {:phase :check-failed}))]
    (when (not= result measurement)
      (locking state
        (journal/record! host fold {:op :model-evaluated :run run :result result}))
      (notify!))
    result))

(defn- launch! [{:keys [state models notify!] :as host} {:keys [run] :as turn}]
  (let [active (:active models) stop? (atom false)]
    (reset! active {:run run :phase :prepare :since-ns (System/nanoTime) :progress-ns (System/nanoTime) :stop? stop?
                    :guidance-ready? (atom false) :recent-tools []
                    :turn (select-keys turn [:run :endpoint :context])})
    (swap! active assoc :worker
           (future
             (let [outcome (try (family/during! (:control host) run notify! #(perform! host turn stop?))
                                (catch Throwable e
                                  (incident/report! (:phase @active) run e)
                                  {:status :interrupted :usage-incomplete? true}))]
               (metrics/inc! :simmis_runs_total {:status (:status outcome)})
               (try
                 (locking state
                   (when (= :interrupted (:status outcome)) (block! models))
                   (result! host run outcome)
                   (when (get-in @state [:turns run :settled?])
                     (phase! host run :settle)
                     (allowance/try-settle! host)))
                 ;; Direct checks belong to this worker. The instance follows
                 ;; verified batches from publication, even after a reopen.
                 (when (and (:evaluation turn) (not (:batch-basis turn)))
                   (phase! host run :evaluate)
                   (incident/at! :evaluate run #(do (notify!) (record-measurement! host turn))))
                 (catch Throwable failure
                   ;; A lost journal acknowledgement requires recovery before another hire.
                   (block! models)
                   (throw failure))
                 (finally
                   (locking state
                     (when (changed-hands? host turn) (start-afresh! host))
                     (reset! active nil) (notify!))))
               ;; Outside the lock of the room, as it commits to a Memory.
               (when-let [do-allowed! (:do-allowed! host)] (do-allowed! run))
               (when-not @stop? (request-repair! host turn outcome)))))))

(defn- cancel! [control {:keys [stop? run]}]
  (reset! stop? true)
  (program/cancel! control (parse-uuid run)))

(defn stop-unentitled!
  "End the active Run if its person was suspended or handed the room over.
   Its tools are refused by themselves, but it would keep spending."
  [{:keys [models state control] :as host}]
  (when models
    (locking state
      (when-let [{:keys [run] :as active} @(:active models)]
        (when-not (entitled? host (get-in @state [:turns run]))
          (cancel! control active))))))

(defn change-hands!
  "The room has a new owner. End the active Run, whoever it is for, as it would
   go on at the cost of the old one. The agents stay, without what they kept."
  [{:keys [models state control] :as host}]
  (when models
    (locking state
      (if-let [active @(:active models)]
        (cancel! control active)
        (start-afresh! host)))))

(defn retire! [{:keys [models control state] :as host} agent]
  (when models
    (when-let [a (get-in @state [:roster agent])]
      (when-not (:active a)
        ;; What a paused or removed agent defined and did not propose ends.
        (run! ws/discard! (ws/workspaces control (:actor a)))
        (programs/forget-saved! host (:actor a))))))

(defn close! [{:keys [models state control]}]
  (when models
    (when-let [worker (locking state
                        (reset! (:blocked? models) true)
                        (when-let [active @(:active models)]
                          (cancel! control active)
                          (:worker active)))]
      @worker)
    ;; Workspaces are process-local and end with their room's desk.
    (run! ws/discard! (ws/workspaces control))))

(defn- direct-context [state a {:keys [actor agent route text message citation continue-from direct]}]
  (check (and (= "contextual" (:policy a)) (= (:session a) direct) (= route (:route a))
              text (not (or message citation continue-from))) :denied)
  (let [prior (get-in state [:direct-head [actor agent (:session a)]])]
    (cond-> {:session (:session a)}
      prior (assoc :continue-from prior))))

(defn- revision-plan
  "The version of a proposal from which a Run starts, to revise it or to build
   another one on it."
  [{:keys [proposal draft-check]} {:keys [review stack evaluation workflow]}]
  (let [{:keys [id memory status tip paths space thread-id started? check-failure version] :as row} (proposal review)
        output (:output workflow)]
    (when output (files/check-path! output))
    (check (and (#{:draft :open} status) (= :review space)) :stale)
    (cond-> {:review id :stack (boolean stack) :memory memory :tip tip :status status :paths paths
             :thread thread-id :started? started? :check-failure check-failure}
      (or evaluation output) (assoc :version version)
      evaluation (assoc :evaluation (draft-check (cond-> row output (assoc :paths [output])) evaluation)))))

(defn- plain-request?
  "What people other than the owner can ask for: their own words to the agent
   as the owner set it up, in the room, one of its threads, or about a proposal
   of their own."
  [{:keys [proposal]} {:keys [actor review] :as request}]
  (and (every? #{:op :command :actor :agent :text :route :direct :thread :review :unaddressed :context-digest} (keys request))
       (or (nil? review) (= actor (:author (proposal review))))))

(defn- repair-plan
  "The parent and tip come from the worker, never from command arguments.
   Check them under the admission locks before reserving any more credit."
  [s {:keys [run tip]} {:keys [actor agent route revision-plan] :as request}]
  (let [parent (get-in s [:turns run])
        limit (min (or (:repair-limit parent) (:repair parent) 0) (or (get-in revision-plan [:check-failure :attempts]) 0))
        attempt (inc (or (:repair-attempt parent) 0))]
    (check (and (:repair parent) (= run (first (:run-order s)))
                (:settled? parent) (:published? parent) (= :completed (:status parent))
                (= actor (:actor parent) (:room-owner parent))
                (= agent (:agent parent)) (= route (:route parent))
                (= (:agent-version s) (:assignment-version parent))
                (= tip (:tip revision-plan)) (<= attempt limit)) :stale)
    (assoc request :repair-attempt attempt :repair-limit limit :repair-parent run)))

(defn- request-context [{:keys [state models control] :as host}
                        {:keys [actor agent route message text citation direct] :as request}]
  (let [s @state
        owner? (access/can? host actor :admin)
        open? (steps/open-to? host actor)
        _ (check (and (access/asks? host actor agent) (or owner? (plain-request? host request))) :denied)
        a (agents/effective s (get-in s [:roster agent]))
        request (if (or (:activation request) (:messages request))
                  (maintenance/prepare host a request) request)
        request (if-let [thread (:thread request)]
                  (do
                    (check (and text (not (some request [:activation :messages :message :direct :handoff
                                                         :continue-from :citation :review]))) :invalid)
                    (assoc request :parent thread :route (or route (:route a))))
                  request)
        _ (when (:evaluation request)
            (check (and owner? (:review request) (not (:stack request)) (not (:repair request))) :invalid))
        _ (when (:max-microdollars request)
            (check (and owner? (:review request) (not (some request [:repair :helper-reserve]))) :invalid))
        _ (when (:repair request)
            (check (and owner? (= actor (access/owner host)) text
                        (not (some request [:stack :activation :messages :message :handoff :direct :continue-from :citation])))
                   :denied))
        _ (when (:stack request) (check (:review request) :invalid))
        request (if (:review request)
                  (do
                    (check (and text (not (some request [:activation :messages :message :direct :handoff :continue-from :citation]))) :invalid)
                    (assoc request :revision-plan (revision-plan host request)
                                   :route (or route (:route a))))
                  request)
        request (if-let [thread (get-in request [:revision-plan :thread])] (assoc request :parent thread) request)
        _ (when-let [{:keys [path batch output]} (:workflow request)]
            (when batch
              (check (and (:evaluation request) output (str/ends-with? output ".model.clj")) :invalid))
            (let [{:keys [status paths]} (:revision-plan request)]
              (check (and owner? (:max-microdollars request) (= :draft status)
                          (not (:stack request)) (some #{path} paths)
                          (or (= :model-context (:op request)) (:context-digest request))) :invalid)))
        request (cond-> request
                  (get-in request [:workflow :batch])
                  (assoc :batch-basis ((:batch-basis! host) (get-in request [:revision-plan :memory]))))
        request (if (or (:thread request) (:review request) (:route request)) request
                  (assoc request :route (:route a) :direct (or direct (:session a))))
        {:keys [route direct handoff text]} request]
    (check (and (:active a) (some #{route} (:routes models)) (or owner? (= route (:route a)))) :denied)
    (check (not (and (:unaddressed request) (not direct))) :invalid)
    (check (not= (some? text) (some? message)) :invalid)
    (when handoff
      (let [source (get-in s [:turns handoff])]
        (check (and text (not direct) (not= agent (:agent source))
                    (= actor (:actor source)) (:published? source) (string? (:answer source))
                    (= :completed (:status source))) :denied)))
    (let [post (when message (speaker/lookup-message control (parse-uuid message)))]
      (when message
        (check (and (= "contextual" (:policy a)) (= (keyword actor) (:from post))
                    (= :team (:to post)) (some #{(:actor a)} (get-in post [:metadata :audience]))) :denied)
        (check (nil? (get-in @state [:trigger-run message])) :conflict))
      (context/prepare
       host (merge (if-let [from (:repair-from host)] (repair-plan s from request) request)
                   (when direct (direct-context @state a request))
                   ;; Bind the same policy for direct, threaded and one-off
                   ;; requests. Wiki upkeep and reviewed programs run separately.
                   (when-not (or (:maintenance request) (:workflow request))
                     (select-keys a [:compact]))
                   (select-keys a [:persona :handle])
                   (when-not open? {:closed-records? true})
                   ;; What agents keep began with this owner, see `change-hands!`.
                   (when-not (or owner? open?) {:apart? true})
                   {:assignment-version (:agent-version @state)
                    :prompt (agents/prompt a) :model (get (:aliases models) route route)
                    :model-spec (or (route-spec models route)
                                    (throw (ex-info "Model unavailable" {:reason :unavailable})))
                    :endpoint (:actor a) :text (or text (:content post))})))))

(defn preview [host actor cmd]
  (let [plan (request-context host (assoc cmd :actor actor))
        basis (context/review-basis plan)
        output (get-in plan [:workflow :output])]
    (cond-> (select-keys plan [:agent :handle :assignment-version :model :context :history :trimmed? :source])
      (:workflow plan)
      (assoc :access (->> (get-in plan [:memory-authority :bounds])
                          (map (fn [[[memory _] {:keys [rights]}]]
                                 {:memory memory :propose? (contains? rights :propose)}))
                          (sort-by :memory) vec))
      output (assoc :evaluations ((:draft-choices host) (assoc (:revision-plan plan) :id (:review plan) :paths [output])))
      basis (assoc-in [:context :review-basis] basis))))

(defn command! [{:keys [state models control notify!] :as host} actor
                {:keys [op command run message] :as cmd}]
  (check models :denied)
  (let [request (assoc cmd :actor actor)
        active @(:active models)
        prior (get-in @state [:receipts command])]
    (if prior
      (do (check (= request (:intent prior)) :conflict)
          (journal/acknowledge-duplicate! host)
          (when (= op :ask-model) (publish! host (get-in @state [:turns (:run prior)]))))
      (case op
        :ask-model
        (do
          (check (nil? active) :busy)
          (check (not (large/full? (:organization host))) :space)
          (check (not @(:blocked? models)) :busy)
          (let [plan (request-context host request)
                ;; The live Run must neither retain these DBs nor reuse a
                ;; prepared read at the independent pre-dispatch check.
                host (dissoc host :model-inputs)
                id (random-uuid)
                {balance :available :keys [unfunded]} (allowance/funds host)
                _ (check (nil? unfunded) unfunded)
                plan (cond-> plan (:wiki-cursor host) (assoc :wiki-cursor (:wiki-cursor host)))
                limit (:max-microdollars request)
                row (assoc plan :run (str id) :room-owner (access/owner host) :budget-at-start (min balance (or limit balance)) :intent request
                           :trigger (or message (when (:wiki-cursor plan)
                                                  (:id (peek (get-in plan [:maintenance :posts]))))
                                        (str (hasch/uuid [::request id])))
                           :response (str (hasch/uuid [::response id]))
                           :started (System/currentTimeMillis))]
            (when (:review row)
              ((:discuss! host) (:review row)))
            (if limit
              (allowance/open-limited! host limit)
              (allowance/open! host (get-in plan [:model-spec :model]) (get cmd :helper-reserve 0)))
            (launch! host (try (journal/record! host fold row)
                               (catch Throwable e (allowance/try-settle! host) (throw e))))))
        :steer-model
        (let [turn (get-in @state [:turns run])
              notes (:guidance turn)]
          (check (and (= run (:run active)) (= actor (:actor turn)) (= :running (:status turn))) :stale)
          (check (not (:workflow turn)) :invalid)
          (check (< (count notes) 16) :limit)
          (journal/record! host fold (assoc request :intent request))
          ;; Journal first. Dvergr reads the actual guidance through next-step!.
          (reset! (:guidance-ready? active) true))
        :stop-model
        (do (check (or (access/can? host actor :admin) (= actor (get-in @state [:turns run :actor]))) :denied)
            (check (and (= run (:run active)) (#{:running :stopping} (get-in @state [:turns run :status]))) :stale)
            (journal/record! host fold (assoc request :intent request))
            (cancel! control active))))
    (notify!)
    {:receipt {:command command :run (get-in @state [:receipts command :run])}}))
