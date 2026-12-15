(ns is.simm.simulation.network
  "One room-local clock, reactive view and optional Dvergr speakers.
   The host serializes lifecycle changes. Particles use dynamics directly."
  (:require [dvergr.discourse :as d]
            [hasch.core :as hasch]
            [is.simm.simulation.dynamics :as dyn]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.incremental.interval :as iv]))

(defn- check [ok error]
  (when-not ok (throw (ex-info (name error) {:type error}))))

(defn validate! [{:keys [dynamics speakers]}]
  (let [known (dyn/validate! dynamics)]
    (check (and (vector? speakers) (= (count speakers) (count (set (map :address speakers)))))
           ::invalid-speakers)
    (doseq [{:keys [address reads rule subscriptions] :as speaker} speakers]
      (check (and (= #{:address :reads :rule :subscriptions} (set (keys speaker)))
                  (keyword? address) (keyword? rule) (vector? reads) (every? known reads)
                  (vector? subscriptions) (every? keyword? subscriptions)) ::invalid-speaker))))

(defn create [room {:keys [dynamics speakers] :as spec} {:keys [rules permit?]}]
  (doseq [node (concat (:derived dynamics) (:schedules dynamics) speakers)]
    (check (fn? (get rules (:rule node))) ::missing-rule))
  (when (seq speakers) (check (fn? permit?) ::missing-permission-check))
  (let [state (sp/signal (:ctx room) (dyn/initial dynamics))]
    {:room room :spec spec :rules rules :permit? permit? :state state
     :speakers (into {} (map (juxt :address identity)) speakers)
     :view (sp/with-world (:ctx room)
             (sp/spin (dyn/view dynamics rules (iv/get-new (sp/track state)))))
     :pending (atom {}) :heard (atom {}) :active (atom false)}))

(defn snapshot [{:keys [room state pending] :as net}]
  (locking net {:room (:id room) :state @state :pending @pending}))

(defn reply-id [room-id question-id]
  (hasch/uuid [:network/reply room-id question-id]))

(defn- message [room id]
  (some #(when (= id (:id %)) %)
        (if (:store room)
          (d/messages room {:message-ids #{id} :limit 2})
          (d/log room))))

(defn- question [room {:keys [id from to content]}]
  (let [m (message room id)]
    (check (and m (= [id from to content] ((juxt :id :from :to :content) m))) ::missing-question)
    m))

(defn check-snapshot! [{:keys [room spec speakers active]} body recovering?]
  (let [{:keys [state pending]} body]
    (check (and (map? pending) (nat-int? (:tick state)) (map? (:cells state))
                (= (set (keys (:cells state))) (set (keys (get-in spec [:dynamics :initial])))))
           ::invalid-snapshot)
    (if recovering?
      (do
        (check (not @active) ::already-active)
        (check (not-any? #(contains? @(:participants room) %) (keys speakers)) ::address-in-use)
        (check (= (:id room) (:room body)) ::wrong-room)
        (doseq [[id q] pending]
          (check (and (uuid? id) (= id (:id q)) (nat-int? (:due q))
                      (keyword? (:from q)) (contains? speakers (:to q))) ::invalid-question)
          (question room q)))
      (check (empty? pending) ::unresolved))))

(defn resume!
  "Reconcile due checkpointed questions. One host owner per room. Stable
   message IDs let a fresh owner recognize a post whose acknowledgement was lost."
  [{:keys [room rules speakers state view pending permit? active] :as net}]
  (locking net
    (check @active ::inactive)
    (doseq [[id {:keys [from to due] :as q}] @pending
            :when (<= due (:tick @state))]
      (let [rid (reply-id (:id room) id)
            request (question room q)]
        (if-let [existing (message room rid)]
          (do (check (= [to from id] ((juxt :from :to :in-reply-to) existing)) ::reply-conflict)
              (swap! pending dissoc id))
          (when (permit? room q)
            (let [answer (dyn/evaluate rules @view (speakers to))]
              (d/post! room (assoc (d/reply to from (pr-str answer) request)
                                   :id rid :type :agent/reply))
              (swap! pending dissoc id))))))
    (set (keys @pending))))

(defn- receive! [{:keys [heard pending] :as net} address msg]
  (swap! heard assoc address (:id msg))
  (when (and (= address (:to msg)) (contains? @pending (:id msg)))
    (resume! net))
  nil)

(defn install!
  "Rebuild all routes before calling resume! or accepting input."
  [{:keys [room speakers state pending active] :as net} body]
  (check-snapshot! net body true)
  (reset! state (:state body))
  (reset! pending (:pending body))
  (let [joined (atom [])]
    (try
      (doseq [[address {:keys [subscriptions]}] speakers]
        (let [p (d/join room (d/participant
                               {:id address
                                :on-message (fn [_ msg]
                                              (sp/task (sp/offload #(receive! net address msg))))}))]
          (swap! joined conj p)
          (doseq [topic subscriptions] (d/subscribe! room p [:type topic]))))
      (reset! active true)
      (catch Throwable t
        (doseq [p @joined] (d/leave room (:id p) (:participant/incarnation p)))
        (throw t))))
  net)

(defn fork! [room parent host spec]
  ;; Child clocks branch, but the parent alone owns its live obligations.
  (let [child (create room spec host)]
    (install! child {:room (:id room) :state @(:state parent) :pending {}})))

(defn ask! [{:keys [room speakers state pending active] :as net} from to content delay]
  (locking net
    (check (and @active (keyword? from) (contains? speakers to) (string? content)
                (nat-int? delay)) ::invalid-question)
    (let [msg (assoc (d/message from to content) :type :user/message)
          q (assoc (select-keys msg [:id :from :to :content]) :due (+ (:tick @state) delay))]
      (swap! pending assoc (:id msg) q)
      (d/post! room msg)
      (:id msg))))

(defn tick! [{:keys [state spec rules active] :as net} inputs]
  (locking net
    (check @active ::inactive)
    (reset! state (dyn/step (:dynamics spec) rules @state inputs))
    (resume! net)
    @state))

(defn forecast
  "Freeze the clock and only the rules required by the transition.
   Returns a Foerster model, without addresses, grants or an inbox."
  [{:keys [state rules spec] :as net} horizon distributions score]
  (locking net
    (let [dynamics (:dynamics spec)
          needed (map :rule (concat (:schedules dynamics) (:derived dynamics)))]
      (dyn/model dynamics (select-keys rules needed) @state horizon distributions score))))
