(ns is.simm.desktop.model-turn
  "Explicit, bounded room hires. The supervisor owns the routes and grant.
   Journal the intent before egress and the answer before public delivery."
  (:require [clojure.string :as str]
            [dvergr.agent.program :as program]
            [dvergr.agent.workspace :as ws]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.discourse.enrichment :as enrichment]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as r]
            [dvergr.room.registry :as rreg]
            [dvergr.rooms.forks :as forks]
            [dvergr.tools :as tools]
            [is.simm.desktop.memory-fs :as memory-fs]
            [is.simm.desktop.model-context :as context]
            [is.simm.desktop.rehearsal :as rehearsal]
            [is.simm.desktop.participant :as participant]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.notebook :as notebook]
            [is.simm.desktop.allowance :as allowance]
            [org.replikativ.spindel.core :as sp]
            [hasch.core :as hasch]
            [is.simm.desktop.speaker :as speaker]
            [is.simm.rooms.journal :as journal]))

(def routes {"rehearsal" "local-rehearsal" "luna" "codex-subscription-luna-6"})
(def ^:dynamic *live?* false)
(def ^:dynamic *personal?* false)
(def ^:dynamic *extra-models* [])
(def ^:dynamic *preferences* {})

(defn configured-models []
  ;; Exact Dvergr registry IDs only. Provider resolution stays in model/chat.
  (let [ids (remove str/blank? (map str/trim (str/split (or (System/getenv "SIMMIS_MODELS") "") #",")))]
    (when (some #{"luna" "rehearsal" "off"} ids)
      (throw (ex-info "Reserved model route" {})))
    (vec (distinct ids))))
(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(declare install!)

(defn open! [control]
  (when (or *personal?* (= :desktop-studio (:id control)))
    (install!)
    (allowance/provision! control)
    {:preferences *preferences*
     :routes (into (cond-> ["rehearsal"] *live?* (conj "luna")) *extra-models*) :listeners (atom {}) :active (atom nil) :blocked? (atom false)}))

(defn fold [s {:keys [op run command result position] :as row}]
  (let [s (assoc s :position position)]
    (case op
      :ask-model (-> s (assoc-in [:receipts command] row)
                     (assoc-in [:turns run] (assoc row :status :running))
                     (assoc-in [:trigger-run (:trigger row)] run)
                     (update :run-order conj run))
      :stop-model (-> s (assoc-in [:receipts command] row)
                      (assoc-in [:turns run :status] :stopping))
      :model-result (update-in s [:turns run] merge result)
      :model-published
      (let [{:keys [actor agent session]} (get-in s [:turns run])]
        (cond-> (assoc-in s [:turns run :published?] true)
          session (assoc-in [:direct-head [actor agent session]] run))))))

(defn receipt [{:keys [state models] :as host} id]
  (when-let [turn (get-in @state [:turns id])]
    (let [{:keys [run preview]} @(:active models)]
      (cond-> (select-keys turn [:run :command :agent :handle :route :model :status :started :ended
                                 :allocation :usage :usage-incomplete? :charged :settled? :published? :trigger :direct :silent? :continue-from :history :trimmed? :context :presented :source :citation :proposal])
        (and (= run id) (not (enrichment/silent-reply? preview))) (assoc :preview preview)
        (:proposal turn) (assoc :review (:execution (notebook/lookup host (:actor turn) id)))
        (:published? turn) (assoc :message (:response turn))))))

(defn view [{:keys [models state control] :as host}]
  (when models
    {:routes (:routes models)
     :microdollars (long (allowance/balance control))
     :blocked? @(:blocked? models)
     :runs (mapv #(receipt host %) (take 12 (:run-order @state)))}))

(defn- ensure-post! [room msg]
  (if-let [prior (speaker/lookup-message room (:id msg))]
    (let [fields (juxt :from :to :content :in-reply-to :thread-root-id)]
      (check (= (fields msg) (fields prior)) :conflict)
      prior)
    (do (d/post! room msg) msg)))

(defn- request! [room {:keys [actor endpoint text trigger run message parent]}]
  (let [id (parse-uuid trigger)]
    (if message
      (let [post (speaker/lookup-message room id)]
        (check (= [(keyword actor) :team text] ((juxt :from :to :content) post)) :stale)
        post)
      (let [meta {:role :user :audience #{endpoint} :object {:kind ::request :id (parse-uuid run)}}
            msg (if parent
                  (let [prior (speaker/lookup-message room (parse-uuid parent))]
                    (check prior :stale)
                    (d/reply (keyword actor) nil text prior meta))
                  (assoc (d/message (keyword actor) nil text nil meta) :thread-root-id id))]
        (ensure-post! room (d/with-recipients (assoc msg :id id) #{:team endpoint}))))))

(defn- publish! [{:keys [control] :as host} {:keys [run endpoint answer status published? response] :as turn}]
  (when (and (= status :completed) (not (:silent? turn)) (not published?))
    (let [parent (request! control turn)
          reply (d/reply endpoint :team answer parent {:role :assistant :run-id (parse-uuid run)})]
      (ensure-post! control (assoc reply :id (parse-uuid response)))
      (journal/record! host fold {:op :model-published :run run}))))

(defn- result! [{:keys [state] :as host} id result]
  (journal/record! host fold {:op :model-result :run id :result (assoc result :ended (System/currentTimeMillis))})
  (publish! host (get-in @state [:turns id])))

(defn recover! [{:keys [state] :as host}]
  ;; The room has already reconciled native orphan Runs and wallet leases.
  ;; Uncertain dispatches must never be retried automatically.
  (doseq [[id turn] (:turns @state)]
    (case (:status turn)
      (:running :stopping) (result! host id {:status :interrupted :usage-incomplete? true})
      :completed (publish! host turn)
      nil)))

(def tools
  "What an agent works with in its workspace: files (its own and the room's
   Memories under /memories), a shell over the same files, and its REPL."
  #{:read-file :write-file :edit-file :glob :grep :shell :clojure-eval})

(def max-model-steps 12)

(defonce ^:private proposals (atom {}))

(def proposal-tool
  "`model-context/proposal-tool` as a Dvergr tool: the Run records one
   expression for review and goes on; nothing runs."
  (assoc context/proposal-tool
         :effect :reads
         :authorize (fn [_ _] {:decision :authorized :sources #{::proposal}})
         :execute (fn [{:strs [code] :as input} {:keys [run-id]}]
                    (let [code (or code (:code input))]
                      (if (and (string? code) (not (str/blank? code)) (<= (count code) 4000)
                               (contains? @proposals run-id)
                               (nil? (get @proposals run-id)))
                        (do (swap! proposals assoc run-id code)
                            {:type :success :content "Proposed for review. It has not run."})
                        {:type :error :error "One proposal of at most 4000 characters per Run."})))))

(defn install! []
  (rehearsal/install!)
  (tools/register! proposal-tool))

(defn model-policy
  "Which provider and model a turn's route calls."
  [{:keys [route model]}]
  (case route
    "rehearsal" {:provider ::rehearsal/provider :model rehearsal/model}
    ;; the Codex subscription at low reasoning effort, as one candidate id
    "luna" {:provider :codex-subscription :model (registry/resolve-candidate model "low")}
    {:provider (:provider (registry/get-model model)) :model model}))

(defn- agent-def
  "The assignment as a Dvergr AgentDef for this one Run: the projected
   system message and workspace status as its prompt, its tools, its model
   and the room allocation as its budget."
  [{:keys [endpoint proposals allocation] :as turn} prompt]
  (roster/make-agent
   (roster/make-roster)
   {:id endpoint :prompt prompt
    :tools (cond-> tools proposals (conj :propose-sci))
    :model-policy (model-policy turn)
    :program {:kind :llm :max-model-steps max-model-steps :auto-compact? false
              :budget-dollars (/ (double (get allocation r/microdollars 0M)) 1e6)}}))

(defn- task-text
  "The conversation so far and the request, as the Run's task."
  [pairs {:keys [content]}]
  (str (when (seq pairs)
         (str "Earlier in this conversation:\n\n"
              (str/join "\n\n" (map (fn [{:keys [role content]}] (str (if (= "user" role) "Request: " "You answered: ") content)) pairs))
              "\n\nNow the request:\n\n"))
       content))

(defn- usage [{:keys [run/metrics]}]
  (let [{:keys [used by-type unreported-types]} (:usage metrics)]
    {:model (:model metrics)
     :usage-incomplete? (boolean (seq unreported-types))
     ;; the Run's chat budget counts microdollars
     :usage (cond-> {:tokens (or by-type {})}
              used (assoc :microdollars (long used)))
     :charged (long (or used 0))}))

(defn- outcome [result proposal]
  (let [value (:run/value result)]
    (merge
     (usage result)
     (case (:run/status result)
       :completed
       (cond
         proposal {:status :completed :proposal proposal
                   :answer "I proposed a Clojure expression for review. It has not run."}
         (enrichment/silent-reply? value) {:status :completed :silent? true}
         (and (string? value) (not (str/blank? value)) (<= (count value) 16000))
         {:status :completed :answer value}
         :else {:status :failed :reason :invalid})
       :cancelled {:status :cancelled}
       {:status :failed :reason (or (:run/error result) (:run/status result))})
     (when (= :review (:run/settlement-status result))
       {:edits :dropped}))))

(defn- release!
  "Free the workspace of a Run that holds it: a Run waiting for budget is
   cancelled, a Run whose merge into the workspace failed is discarded, with
   its edits (the receipt says so)."
  [control {:keys [run/id run/status run/settlement-status run/world]}]
  (when (= :waiting status)
    (run/cancel-run! id))
  (when (= :review settlement-status)
    (when-let [held (rreg/lookup world)]
      (sp/with-world (:ctx control) (forks/discard! held)))))

(defn- perform! [{:keys [control models workspace! file-conn] :as host} {:keys [endpoint] :as turn} stop?]
  (let [id (parse-uuid (:run turn))]
    (request! control turn)
    (let [[system & conversation] (context/messages host turn)
          presented (context/presented (into [system] conversation))
          w (workspace! endpoint)
          prompt (str (:content system) "\n\n" (memory-fs/status-line (memory-fs/status w file-conn)))]
      (swap! proposals assoc id nil)
      (try
        (let [handle (sp/with-world (:ctx control)
                       ;; Dvergr's preset Run id: the journal names the Run before it is admitted
                       (program/hire-prepared-in!
                        control control (agent-def turn prompt) endpoint
                        {:task (task-text (butlast conversation) (last conversation))
                         :from (keyword (:actor turn)) :workspace (:workspace/id w)
                         :resources (:allocation turn)}
                        nil nil {:id id}))]
          (when @stop? (run/cancel-run! id))
          (let [result (sp/with-world (:ctx control) @handle)]
            (release! control result)
            (assoc (outcome result (get @proposals id))
                   :presented presented :settled? true
                   :workspace (str (:workspace/id w)))))
        (finally (swap! proposals dissoc id))))))

(defn- launch! [{:keys [state models notify!] :as host} {:keys [run] :as turn}]
  (let [active (:active models) stop? (atom false)]
    (reset! active {:run run :stop? stop? :preview ""})
    (swap! active assoc :worker
           (future
             (let [outcome (try (perform! host turn stop?)
                                (catch Throwable _ {:status :interrupted :usage-incomplete? true}))]
               (locking state
                 (when (= :interrupted (:status outcome)) (reset! (:blocked? models) true))
                 (try (result! host run outcome)
                      (finally (reset! active nil) (notify!)))))))))

(defn- cancel! [{:keys [stop? run]}]
  (reset! stop? true)
  (run/cancel-run! (parse-uuid run)))

(defn retire! [{:keys [models control state]} agent]
  (when models
    (when-let [a (get-in @state [:roster agent])]
      (when-not (:active a)
        (participant/retire! control (:listeners models) (:actor a))
        ;; a paused or removed assignment's session and unadopted files end
        (run! ws/discard! (ws/workspaces control (:actor a)))))))

(defn close! [{:keys [models state control]}]
  (when models
    (when-let [worker (locking state
                        (when-let [active @(:active models)]
                          (when-not (:finishing? active) (cancel! active))
                          (:worker active)))]
      @worker)
    (try (participant/close! control (:listeners models))
         ;; Workspaces are process-local and end with their room's desk.
         (finally (run! ws/discard! (ws/workspaces control))))))

(defn- direct-context [state a {:keys [actor agent route text message citation continue-from direct]}]
  (check (and (= "contextual" (:policy a)) (= (:session a) direct) (= route (:route a))
              text (not (or message citation continue-from))) :denied)
  (let [prior (get-in state [:direct-head [actor agent (:session a)]])]
    (cond-> {:session (:session a)}
      prior (assoc :continue-from prior))))

(defn- request-context [{:keys [state models control] :as host}
                        {:keys [actor agent route message text citation direct] :as request}]
  (let [a (get-in @state [:roster agent])]
    (check (and (:active a) (some #{route} (:routes models))) :denied)
    (check (not= (some? text) (some? message)) :invalid)
    (let [post (when message (speaker/lookup-message control (parse-uuid message)))]
      (when message
        (check (and (= "contextual" (:policy a)) (= (keyword actor) (:from post))
                    (= :team (:to post)) (some #{(:actor a)} (get-in post [:metadata :audience]))) :denied)
        (check (nil? (get-in @state [:trigger-run message])) :conflict))
      (context/prepare
       host (merge request
                   (when direct (direct-context @state a request))
                   (select-keys a [:persona :handle :proposals])
                   {:assignment-version (:agent-version @state)
                    :prompt (agents/prompt a) :model (get routes route route)
                    :endpoint (:actor a) :text (or text (:content post))})))))

(defn preview [host actor cmd]
  (select-keys (request-context host (assoc cmd :actor actor))
               [:agent :handle :assignment-version :model :context :history :trimmed? :source]))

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
          (check (and (nil? active) (nil? (:endpoint @(:notebook host)))) :busy)
          (check (not @(:blocked? models)) :busy)
          (let [plan (request-context host request)
                id (random-uuid)
                allocation (allowance/split control)
                _ (check allocation :limit)
                row (assoc plan :run (str id) :allocation allocation :intent request
                           :trigger (or message (str (hasch/uuid [::request id])))
                           :response (str (hasch/uuid [::response id]))
                           :started (System/currentTimeMillis))]
            (launch! host (journal/record! host fold row))))
        :stop-model
        (do (check (and (= run (:run active)) (not (:finishing? active))) :stale)
            (journal/record! host fold (assoc request :intent request))
            (cancel! active))))
    (notify!)
    {:receipt {:command command :run (get-in @state [:receipts command :run])}}))
