(ns is.simm.desktop.participant
  "Live Dvergr inboxes. Only a single, pre-authorized envelope can claim
   the current host continuation. Replay never recreates that authority."
  (:require [sci.core :as sci]
            [dvergr.discourse :as d]
            [dvergr.agent.room-context :as rc]
            [dvergr.chat.context :as context]
            [dvergr.runtime.preparation :as prep]
            [dvergr.sandbox :as sandbox]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as sp]))

(defn- receive [pending envelope]
  (let [{:keys [id invoke! started result] :as ticket} @pending]
    (when (and ticket (= id (:id envelope)) (compare-and-set! pending ticket nil))
      (try
        (let [task (sp/task
                     (try (reset! result (host/stall-bounded (invoke!)))
                          (catch Throwable _ nil))
                     nil)]
          (deliver started task)
          task)
        (catch Throwable t
          (deliver started nil)
          (throw t))))))

(defn- listener [endpoint pending]
  (d/participant {:id endpoint
                  :on-message (fn [_ msg] (receive pending msg))
                  ;; Children inherit no ticket or authority to dispatch.
                  :factory (fn [_] (listener endpoint (atom nil)))}))

(defn join! [room listeners endpoint]
  (or (get @listeners endpoint)
      (let [pending (atom nil)]
        (d/join room (listener endpoint pending))
        (swap! listeners assoc endpoint pending)
        pending)))

(defn retire! [room listeners endpoint]
  (when (get @listeners endpoint)
    (d/leave room endpoint)
    (rc/drop-ctx! room endpoint)
    (swap! listeners dissoc endpoint)))

(defn close! [room listeners]
  (doseq [endpoint (keys @listeners)] (retire! room listeners endpoint)))

(defn dispatch!
  "The public trigger may already exist (approving an invitation). Deliver
   a private, payload-free wakeup for both kinds of trigger. The room's
   cursor is not proof of completion. Join even if posting lost its ack."
  [room state {:keys [active listeners]} endpoint stopped? invoke!]
  (let [pending (join! room listeners endpoint)
        wake (d/message :supervisor endpoint "Run" nil {:role :user})
        started (promise)
        result (atom nil)
        ticket {:id (:id wake) :invoke! invoke! :started started :result result}]
    (when-not (compare-and-set! pending nil ticket)
      (throw (ex-info "Occupied inbox" {:reason :busy})))
    (try
      (d/post! room wake)
      (deref started 5000 nil)
      (catch Exception _ nil))
    ;; If the listener won the race we must join its task before returning.
    (when-not (compare-and-set! pending ticket nil)
      (when-let [task @started]
        (let [joined (promise)]
          (host/after-join! task #(deliver joined true))
          (locking state
            (swap! active assoc :task task)
            (when (stopped?) (sp/cancel-task! task)))
          @joined
          (swap! active dissoc :task)
          @result)))))

;; Like notebook reports, only the current inline evaluation can access
;; its input. A retained function or a child task holds no host reader.
(defonce ^:private ^ThreadLocal current-input (ThreadLocal.))

(defn- input [] (:input (.get current-input)))

(defn- read-note []
  (when-let [{:keys [draft input]} (.get current-input)]
    (when draft (assoc input :text @draft))))

(defn- save-note! [text]
  (let [draft (:draft (.get current-input))]
    (when-not (and draft (string? text) (<= (count text) 12000))
      (throw (ex-info "No active note draft or text exceeds limit" {})))
    (reset! draft text)
    :staged))

(defn evaluate!
  "Explicit operator entry into this participant's live working context."
  [room endpoint code {:keys [authorize! input! draft timeout-ms output-limit realize?]}]
  (prep/with-host-operation!
    room {:exclusive-key [::evaluation endpoint]}
    (fn [lease]
      (authorize!)
      (let [ctx (rc/ensure-ctx! room endpoint {:budget-dollars 0.0 :limit 1})
            interpreter (context/sci-context-in ctx (:ctx room))
            cancelled? #(= :cancelled @(:state lease))
            ok? (volatile! false)]
        (try
          (prep/with-host-current! lease (constantly nil))
          (sci/merge-opts interpreter {:namespaces {'simmis.memory {'input input 'read read-note 'save! save-note!}}})
          (when input! (.set current-input {:input (input!) :draft draft}))
          (let [result (sandbox/eval-code interpreter code
                                          :execution-context (:ctx room)
                                          :timeout-ms timeout-ms :output-limit output-limit
                                          :realize? realize? :cancel? cancelled?
                                          :caller-cancelled? cancelled?)]
            (prep/with-host-current! lease (constantly nil))
            (vreset! ok? (:success result))
            (cond-> result (not @ok?) (assoc :session-quarantined? true)))
          (finally
            (.remove current-input)
            (when-not @ok? (rc/drop-ctx! room endpoint))))))))
