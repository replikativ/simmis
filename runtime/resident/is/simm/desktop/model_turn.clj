(ns is.simm.desktop.model-turn
  "Explicit one-post Studio hires. The supervisor owns the routes and grant.
   Journal the intent before egress and the answer before public delivery."
  (:require [clojure.string :as str]
            [dvergr.agent.run :as run]
            [dvergr.agent.spend :as spend]
            [dvergr.discourse :as d]
            [dvergr.model.chat :as model]
            [dvergr.resource :as r]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as sp]
            [hasch.core :as hasch]
            [is.simm.desktop.speaker :as speaker]
            [is.simm.rooms.journal :as journal]))

(def routes {"rehearsal" "local-rehearsal" "luna" "codex-subscription-luna-6"})
(def ^:dynamic *live?* false)
(def ^:private instructions
  {"secretary" "Organize the request into a concise follow-up. Never claim to have scheduled or sent anything."
   "researcher" "Help design a concise research plan. Distinguish assumptions from evidence."
   "reviewer" "Review the request critically. Flag missing evidence and suggest a next step."})

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn open! [control]
  (when (= :desktop-studio (:id control))
    (r/install-unit! control {:symbol r/model-dispatches :precision 0})
    ;; One lifetime grant in this profile. Restarts and provider switches
    ;; replay the same mint receipt.
    (r/mint! control {:id (hasch/uuid [::grant (:id control)]) :resources {r/model-dispatches 10M}})
    {:routes (cond-> ["rehearsal"] *live?* (conj "luna")) :active (atom nil) :blocked? (atom false)}))

(defn- remaining [control] (long (get (r/balance control) r/model-dispatches 0)))

(defn fold [s {:keys [op run command result position] :as row}]
  (let [s (assoc s :position position)]
    (case op
      :ask-model (-> s (assoc-in [:receipts command] row)
                     (assoc-in [:turns run] (assoc row :status :running))
                     (update :run-order conj run))
      :stop-model (-> s (assoc-in [:receipts command] row)
                      (assoc-in [:turns run :status] :stopping))
      :model-result (update-in s [:turns run] merge result)
      :model-published (assoc-in s [:turns run :published?] true))))

(defn receipt [{:keys [state models]} id]
  (when-let [turn (get-in @state [:turns id])]
    (let [{:keys [run preview]} @(:active models)]
      (cond-> (select-keys turn [:run :command :agent :handle :route :model :status :started :ended
                                 :usage :usage-incomplete? :dispatches :settled? :published? :trigger])
        (= run id) (assoc :preview preview)
        (:published? turn) (assoc :message (:response turn))))))

(defn view [{:keys [models state control] :as host}]
  (when models
    {:routes (:routes models) :blocked? @(:blocked? models) :remaining (remaining control)
     :runs (mapv #(receipt host %) (take 12 (:run-order @state)))}))

(defn- ensure-post! [room msg]
  (if-let [prior (speaker/lookup-message room (:id msg))]
    (let [fields (juxt :from :to :content :in-reply-to :thread-root-id)]
      (check (= (fields msg) (fields prior)) :conflict)
      prior)
    (do (d/post! room msg) msg)))

(defn- request! [room {:keys [actor endpoint text trigger run]}]
  (let [id (parse-uuid trigger)]
    (ensure-post! room
      (d/with-recipients
       (assoc (d/message (keyword actor) nil text nil
                         {:role :user :audience #{endpoint} :object {:kind ::request :id (parse-uuid run)}})
              :id id :thread-root-id id)
       #{:team endpoint}))))

(defn- publish! [{:keys [control] :as host} {:keys [run endpoint answer status published? response] :as turn}]
  (when (and (= status :completed) (not published?))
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

(defn exchange! [{:keys [route model persona text run]} stopped? emit!]
  (case route
    "luna"
    (model/chat [{:role "system" :content (instructions persona)}
                 {:role "user" :content text}]
                {:provider :codex-subscription :model model :effort "low"
                 :prompt-cache-key (str "simmis-" run) :cancel? stopped? :on-text emit!})
    "rehearsal"
    (let [chunks ["Local rehearsal. " "One dispatch was admitted. " "No prompt left this machine."]]
      (dispatch/admit-model-dispatch!)
      (doseq [chunk chunks :while (not (stopped?))]
        (emit! chunk)
        (Thread/sleep 500))
      {:content (apply str chunks)})))

(defn- answer [turn {:keys [id stop-reason tool-calls content model usage priced usage-final? usage-incomplete?]}]
  ;; The native Responses adapter sets id only on response.completed.
  ;; Bare EOF can otherwise have text and the default :end-turn reason.
  (when (= "luna" (:route turn))
    (check (and (string? id) (seq id) (= :end-turn stop-reason) (empty? tool-calls)) :incomplete))
  (check (and (string? content) (not (str/blank? content)) (<= (count content) 16000)) :invalid)
  (cond-> {:status :completed :answer content}
    (= "luna" (:route turn))
    (assoc :model (or model (:model turn))
           :usage-incomplete? (boolean (or usage-incomplete? (not usage-final?) (empty? usage))))
    (and usage-final? (seq usage) (not usage-incomplete?))
    (assoc :usage (select-keys (spend/of-usage (or model (:model turn)) usage priced)
                               [:tokens :priced? :microdollars :notional-microdollars]))))

(defn- supervised! [room state active stopped? f]
  ;; A task can fail before a stalled provider actually closes its stream.
  ;; Nothing may settle the dispatch owner's leases before physical join.
  (let [joined (promise)
        result (atom nil)
        task (sp/with-world (:ctx room)
               (sp/task
                 (try (reset! result (host/stall-bounded (f)))
                      (catch Throwable _ nil))))]
    (host/after-join! task #(deliver joined true))
    (locking state
      (swap! active assoc :task task)
      (when (stopped?) (sp/cancel-task! task)))
    @joined
    (swap! active dissoc :task)
    @result))

(defn- perform! [{:keys [control models notify! state]} {:keys [endpoint] :as turn} stop?]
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
      (r/allocate-run! control id nil {r/model-dispatches 1M})
      (let [scope (r/model-scope control id)]
        (check scope :denied)
        (let [exchange (fn []
                         (binding [r/*model-scope* (assoc scope :dispatch-owner owner :cancel? stopped?)
                                   r/*spend-wallet* nil]
                           (check (nil? (r/current-payer)) :denied)
                           (when-not (stopped?)
                             (answer turn (exchange! turn stopped? emit!)))))]
          (try
            (when-let [result (supervised! control state (:active models) stopped? exchange)]
              (vreset! outcome result))
            (finally
              (dispatch/reconcile-dispatch-owner! owner control wallet)
              (vswap! outcome assoc :dispatches (- 1 (long (get (r/run-balance control id) r/model-dispatches 0))))))))
      (finally
        ;; Serialize the last possible stop with the native terminal decision.
        (locking state
          (swap! (:active models) assoc :finishing? true)
          (when (stopped?) (vswap! outcome #(assoc (dissoc % :answer) :status :cancelled))))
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

(defn close! [{:keys [models state]}]
  (when models
    (when-let [worker (locking state
                        (when-let [active @(:active models)]
                          (when-not (:finishing? active) (cancel! active))
                          (:worker active)))]
      @worker)))

(defn command! [{:keys [state models control notify!] :as host} actor
                {:keys [op command agent route run] :as cmd}]
  (check models :denied)
  (let [request (assoc cmd :actor actor)
        active @(:active models)
        prior (get-in @state [:receipts command])]
    (if prior
      (do (check (= request (select-keys prior (keys request))) :conflict)
          (journal/acknowledge-duplicate! host)
          (when (= op :ask-model) (publish! host (get-in @state [:turns (:run prior)]))))
      (case op
        :ask-model
        (let [a (get-in @state [:roster agent])]
          (check (and (:active a) (some #{route} (:routes models))) :denied)
          (check (nil? active) :busy)
          (check (not @(:blocked? models)) :busy)
          (check (pos? (remaining control)) :limit)
          (let [id (random-uuid)
                row (merge request (select-keys a [:persona :handle])
                           {:run (str id) :model (routes route) :endpoint (:actor a)
                            :trigger (str (hasch/uuid [::request id]))
                            :response (str (hasch/uuid [::response id]))
                            :started (System/currentTimeMillis)})]
            (launch! host (journal/record! host fold row))))
        :stop-model
        (do (check (and (= run (:run active)) (not (:finishing? active))) :stale)
            (journal/record! host fold request)
            (cancel! active))))
    (notify!)
    {:receipt {:command command :run (get-in @state [:receipts command :run])}}))
