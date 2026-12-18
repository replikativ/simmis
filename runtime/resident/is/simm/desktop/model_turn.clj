(ns is.simm.desktop.model-turn
  "Explicit, bounded room hires. The supervisor owns the routes and grant.
   Journal the intent before egress and the answer before public delivery."
  (:require [clojure.string :as str]
            [dvergr.agent.run :as run]
            [dvergr.agent.spend :as spend]
            [dvergr.discourse :as d]
            [dvergr.discourse.enrichment :as enrichment]
            [dvergr.model.chat :as model]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as r]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [is.simm.desktop.model-context :as context]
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

(defn open! [control]
  (when (or *personal?* (= :desktop-studio (:id control)))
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

(defn exchange! [{:keys [route model messages run proposals]} stopped? emit!]
  (if (not= route "rehearsal")
    (model/chat messages
                (cond-> {:model model :max-tokens context/output-limit :prompt-cache-key (str "simmis-" run)
                         :cancel? stopped? :on-text emit!}
                  proposals (assoc :tools [context/proposal-tool])
                  (= route "luna") (assoc :provider :codex-subscription :effort "low")
                  ;; One CLI call per model step: Dvergr keeps the loop and can bound its cost.
                  (= :claude-code (:provider (registry/get-model model))) (assoc :execution-mode :text)))
    (let [chunks ["Local rehearsal. " "Nothing was charged. " "No prompt left this machine."]]
      (dispatch/admit-model-dispatch!)
      (doseq [chunk chunks :while (not (stopped?))]
        (emit! chunk)
        (Thread/sleep 500))
      {:content (apply str chunks)})))

(defn- answer [turn {:keys [id stop-reason tool-calls content model usage priced usage-final? usage-incomplete?]}]
  ;; The native Responses adapter sets id only on response.completed.
  ;; Bare EOF can otherwise have text and the default :end-turn reason.
  (when (not= "rehearsal" (:route turn))
    (check (and (string? id) (seq id)) :incomplete))
  (let [{:keys [name input]} (first tool-calls)
        code (:code input)
        proposal? (and (:proposals turn) (= :tool-use stop-reason) (= 1 (count tool-calls))
                       (= name (:name context/proposal-tool)) (= #{:code} (set (keys input)))
                       (string? code) (not (str/blank? code)) (<= (count code) 4000))]
    (check (or proposal? (and (empty? tool-calls)
                              (or (= "rehearsal" (:route turn)) (= :end-turn stop-reason)))) :incomplete)
    (check (or proposal? (and (string? content) (not (str/blank? content)) (<= (count content) 16000))) :invalid)
    (cond-> (cond
              proposal? {:status :completed :proposal code
                         :answer "I proposed a Clojure expression for review. It has not run."}
              (enrichment/silent-reply? content) {:status :completed :silent? true}
              :else {:status :completed :answer content})
    (not= "rehearsal" (:route turn))
    (assoc :model (or model (:model turn))
           :usage-incomplete? (boolean (or usage-incomplete? (not usage-final?) (empty? usage))))
    (and usage-final? (seq usage) (not usage-incomplete?))
    (assoc :usage (select-keys (spend/of-usage (or model (:model turn)) usage priced)
                               [:tokens :priced? :microdollars :notional-microdollars])))))

(defn- perform! [{:keys [control models notify! state] :as host} {:keys [endpoint] :as turn} stop?]
  (let [id (parse-uuid (:run turn))
        wallet (r/run-wallet-id id)
        owner (dispatch/make-dispatch-owner)
        stopped? #(or @stop? (run/cancel-requested? id))
        last-update (atom 0)
        emit! (fn [chunk]
                (when (and (string? chunk) (not (stopped?)))
                  (swap! (:active models) update :preview
                         #(let [s (str % chunk)] (subs s 0 (min (count s) 16000))))
                  (let [now (System/currentTimeMillis)]
                    (when (>= (- now @last-update) 125)
                      (reset! last-update now) (notify!)))))
        trigger (request! control turn)
        outcome (volatile! {:status :failed :usage-incomplete? true})]
    (run/start! control endpoint trigger nil {:id id})
    (try
      (r/allocate-run! control id nil (:allocation turn) allowance/policy)
      (let [scope (r/model-scope control id)]
        (check scope :denied)
        (let [exchange (fn []
                         (binding [r/*model-scope* (assoc scope :dispatch-owner owner :cancel? stopped?)
                                   r/*spend-wallet* nil]
                           (check (nil? (r/current-payer)) :denied)
                           (when-not (stopped?)
                             (let [payer (r/spend-wallet control id)
                                   call #(let [messages (context/messages host turn)]
                                           (assoc (answer turn (exchange! (assoc turn :messages messages) stopped? emit!))
                                                  :presented (context/presented messages)))]
                               (check payer :denied)
                               (r/call-with-spend-scope (r/spending payer [::exchange id]) call)))))]
          (try
            (when-let [result (participant/dispatch! control state models endpoint stopped? exchange)]
              (vreset! outcome result))
            (finally
              (dispatch/reconcile-dispatch-owner! owner control wallet)
              (vswap! outcome assoc :charged
                      (long (- (get (:allocation turn) r/microdollars 0M)
                               (get (r/run-balance control id) r/microdollars 0M))))))))
      (finally
        ;; Serialize the last possible stop with the native terminal decision.
        (locking state
          (swap! (:active models) assoc :finishing? true)
          (when (stopped?) (vswap! outcome #(assoc (dissoc % :answer :proposal) :status :cancelled))))
        (try (check (run/finish-durably! id (:status @outcome)) :pending)
             (finally (lifecycle/close-wallet! control wallet)))))
    (check (= :sealed (:state (lifecycle/await-closed! control wallet 30000))) :unavailable)
    (assoc @outcome :settled? true)))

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

(defn- cancel! [{:keys [stop? run task]}]
  (reset! stop? true)
  (try (run/cancel-run! (parse-uuid run))
       (finally (when task (sp/cancel-task! task)))))

(defn retire! [{:keys [models control state]} agent]
  (when models
    (when-let [a (get-in @state [:roster agent])]
      (when-not (:active a)
        (participant/retire! control (:listeners models) (:actor a))))))

(defn close! [{:keys [models state control]}]
  (when models
    (when-let [worker (locking state
                        (when-let [active @(:active models)]
                          (when-not (:finishing? active) (cancel! active))
                          (:worker active)))]
      @worker)
    (participant/close! control (:listeners models))))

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
