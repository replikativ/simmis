(ns is.simm.desktop.automation
  "Finite room observations. Journal an external read's slot before IO.
   A lost response leaves an unknown outcome and never replays the slot."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.discourse :as d]
            [hasch.core :as hasch]
            [is.simm.desktop.incident :as incident]
            [is.simm.desktop.speaker :as speaker]
            [is.simm.desktop.maintenance :as maintenance]
            [is.simm.desktop.conversation :as conversation]
            [dvergr.room.continuation :as continuation]
            [dvergr.room.resident :as resident]
            [dvergr.runtime.clock :as clock]
            [dvergr.scheduler.activation :as activation]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.research :as research]
            [is.simm.rooms.journal :as journal]
            [org.replikativ.spindel.core :as sp]))

(def source (slurp (io/resource "is/simm/desktop/monitor.sci") :encoding "UTF-8"))
(def revision (str (continuation/source-id source)))

(defn active? [plan] (#{:enabled :paused :held} (:state plan)))

(defn- authorized? [host {:keys [principal destination grant]}]
  ;; Wiki maintenance already pins this version in its Memory destination.
  (let [expected (or grant (select-keys destination [:epoch :revision]))]
    (= expected (access/management-version host principal))))

(defn configure [{:keys [control state wiki-grant] :as host} {:keys [command action actor basis run activation] :as cmd}]
  (let [{:keys [activities monitor-version suggestions]} @state
        plans (map :plan (vals activities))
        selected (get-in activities [activation :plan])
        spec (get suggestions run)
        now (inst-ms (clock/minute-now))
        start #(assoc (activation/start (:id control) actor command %1 now %2 %3)
                      :grant (access/management-version host actor))]
    (when-not (= basis (or monitor-version 0))
      (throw (ex-info "Activities changed" {:reason :stale})))
    (when-not (clock/wall-clock-room? control)
      (throw (ex-info "Cannot schedule a branch" {:reason :denied})))
    (when (and (#{"approve" "reject"} action) (not spec))
      (throw (ex-info "No pending suggestion" {:reason :stale})))
    (when (and selected (#{"pause" "resume"} action) (not (authorized? host selected)))
      (throw (ex-info "Activity requires fresh approval" {:reason :stale})))
    (case action
      "now" (do
              (maintenance/destination host cmd)
              (when-not (:follow selected)
                (throw (ex-info "No wiki schedule" {:reason :invalid})))
              (assoc selected :next-fire now :nudge command))
      "follow" (maintenance/follow host selected cmd)
      "reject" nil
      "wiki" (do
               (when (some #(and (= :wiki (:kind %)) (active? %)) plans)
                 (throw (ex-info "Wiki already active" {:reason :busy})))
               (let [plan {:id command :kind :wiki :revision maintenance/revision :state :enabled
                           :room (:id control) :principal actor :destination (wiki-grant)}]
                 (if (or (:agent cmd) (:route cmd))
                   (maintenance/enroll host plan cmd)
                   plan)))
      "approve"
      (do
        (when-not (research/current? spec)
          (throw (ex-info "Source changed" {:reason :stale})))
        (assoc (start (:revision spec) (:interval spec) (:limit spec))
               :next-fire now :spec spec :run run))
      "start" (start revision 60000 12)
      (do
        (when-not selected (throw (ex-info "Select an activity" {:reason :stale})))
        (if (and (= :wiki (:kind selected)) (= action "resume"))
          (do (when-not (and (= actor (:principal selected))
                             (= :paused (:state selected))
                             (= maintenance/revision (:revision selected))
                             (= (:destination selected) (wiki-grant)))
                (throw (ex-info "Wiki activation changed" {:reason :stale})))
              (cond-> (dissoc (assoc selected :state :enabled) :paused-at)
                (:follow selected) (-> (assoc :cursor (conversation/room-batch host nil)) (maintenance/schedule now))))
          (activation/control selected (keyword action) now))))))

(defn- result-id [room occurrence]
  (hasch/uuid [::result room occurrence]))

(defn project [s {:keys [op position program action run evidence result occurrence activation]}]
  (if (= op :observation-result)
    (let [id (or activation (some (fn [[k v]] (when (some #(= occurrence (:id %)) (:checks v)) k))
                                  (:activities s)))]
      (cond-> (update-in s [:activities id :checks]
                         (fn [rows] (mapv #(if (= occurrence (:id %)) (merge % result) %) rows)))
        (:post result)
        (assoc-in [:schedule-posts (result-id (get-in s [:activities id :plan :room]) occurrence)] id)))
    (let [path [:activities (:id program)]]
      (cond-> (assoc s :monitor-version position)
        (and program (not= "reject" action)) (assoc-in (conj path :plan) program)
        (#{"approve" "start" "wiki"} action) (assoc-in (conj path :started) position)
        (:run program) (assoc-in [:turns (:run program) :schedule-state] (:state program))
        (= "reject" action) (assoc-in [:turns run :schedule-state] :dismissed)
        (#{"approve" "reject"} action) (update :suggestions dissoc run)
        evidence (update-in (conj path :checks) #(vec (take 12 (cons evidence %))))))))

;; An empty scan needs no durable event. A changed plan or explicit
;; nudge invalidates the in-memory wake time. Admission persists its own.
(defn- wake [service plan]
  (let [[basis ts] (get-in service [:wake (:id plan)])]
    (if (= basis plan) ts (:next-fire plan 0))))

(defn- wiki-progress [s {:keys [models file-conn monitor-service]} plan]
  (when (and (:follow plan) (= :enabled (:state plan)))
    (let [last-status (get-in @monitor-service [:wiki (:id plan)])]
      (or (try (maintenance/waiting s models (when (and file-conn (:last-run plan))
                                               (file-conn (get-in plan [:destination :memory]))) plan)
               (catch Exception _ :unavailable))
          (when-not (#{:running :review :configuration} last-status) last-status)
          :waiting))))

(defn view [{:keys [state monitor-service] :as host}]
  (let [{:keys [activities monitor-version suggestions turns] :as s} @state
        entries (sort-by :started > (vals activities))
        visible (concat (filter (comp active? :plan) entries)
                        (take 4 (remove (comp active? :plan) entries)))
        rows (mapv (fn [{:keys [plan] :as row}]
                     (let [last-turn (get turns (:last-run plan))
                           plan (if (and (#{:enabled :paused} (:state plan)) (not (authorized? host plan)))
                                  (assoc plan :state :held) plan)]
                       (cond-> (assoc row :plan plan :progress (wiki-progress s host plan)
                                          :fault? (contains? (:faults @monitor-service) (:id plan)))
                         (:follow plan) (assoc-in [:plan :next-fire] (wake @monitor-service plan))
                         (:maintenance last-turn)
                         (assoc :last-batch {:posts (count (get-in last-turn [:maintenance :posts]))
                                             :hints (count (get-in last-turn [:maintenance :hints]))
                                             :status (:status last-turn) :reviews (count (:reviews last-turn))}))))
                   visible)]
    {:basis (or monitor-version 0) :activities rows
     :suggestions (mapv (fn [[id spec]]
                          (assoc spec :run id :handle (:handle (turns id))
                                 :available? (research/current? spec)))
                        (sort-by #(get-in turns [(key %) :position]) suggestions))
     :revision revision}))

(defn- sample [{:keys [control] :as host} plan]
  (let [reader (resident/open! {:source source :timeout-ms 5000
                                :grant {:room (:id control) :actor :monitor :operations {}}})]
    (try
      (resident/step! reader {:id [(:id plan) (:next-fire plan)]
                              :runs (mapv #(select-keys % [:status :settled?])
                                          (:rows (turn/history host {})))})
      (finally (resident/close! reader)))))

(defn- allowed? [{:keys [control] :as host} {:keys [spec room] :as plan}]
  (and (if spec
         (and (research/current? spec) (= (:revision spec) (:revision plan)))
         (= revision (:revision plan)))
       (= (:id control) room) (clock/wall-clock-room? control)
       (authorized? host plan)))

(defn- publish! [{:keys [control state] :as host} plan {:keys [post id]}]
  ;; Publication is independent of fetching. The durable channel message
  ;; is the receipt. Only new results carry post text, frozen before append.
  (when (and post (allowed? host plan))
    (let [parent-id (get-in @state [:turns (:run plan) :response])
          parent (speaker/lookup-message control (parse-uuid parent-id))]
      (when-not (and parent (= :team (:to parent)))
        (throw (ex-info "Missing public schedule parent" {:reason :stale})))
      (speaker/ensure-post! control
        (assoc (d/reply :automation :team post parent {:role :assistant})
               :id (result-id (:id control) id))))))

(defn- advance! [{:keys [state notify! delivery] :as host} fold now id]
  (let [{:keys [spec] :as monitor} (get-in @state [:activities id :plan])]
    (when-not @(:closed? delivery)
      (when-let [{:keys [plan occurrence]}
                 (activation/step monitor now #(allowed? host %) #(when-not spec (sample host monitor)))]
        (let [read? (and spec (= :completed (:status occurrence)))]
          (journal/record! host fold {:op :monitor-tick :actor (:principal plan)
                                      :command (:id occurrence) :program plan
                                      :evidence (cond-> occurrence read? (assoc :status :claimed))})
          (notify!)
          (when read? [plan (:id occurrence)]))))))

(defn- tick-one! [{:keys [state control notify! delivery monitor-service] :as host} fold c date id]
  (let [current? #(and (identical? c (:clock @monitor-service)) (not @(:closed? delivery)))]
    (try
      (when-let [[plan occurrence] (locking state
                                     (when (current?) (advance! host fold (inst-ms date) id)))]
        ;; The room clock owns this blocking callback. Never hold the
        ;; workspace lock over transport or publish into a replacement plan.
        (let [mark! (fn [at]
                      (swap! monitor-service #(if (identical? c (:clock %)) (assoc % :reading-since at) %)))
              _ (mark! (System/currentTimeMillis))
              result (try {:status :completed :output (research/observe! (:ctx control) (:spec plan))}
                          (catch Exception e
                            (incident/report! :request (:run plan) e)
                            {:status :failed})
                          (finally (mark! nil)))]
          ;; Order result publication with changes to the organization.
          (locking (or (:fence host) state)
            (locking state
              (when (and (current?) (= plan (get-in @state [:activities id :plan])) (allowed? host plan))
                (let [{:keys [title provider limit]} (:spec plan)
                      result (assoc result :post
                                    (str title " · " provider " · "
                                         (- limit (:remaining plan)) " of " limit "\n"
                                         (or (get-in result [:output :summary]) "Could not read this source.")))]
                  (journal/record! host fold {:op :observation-result :activation id :actor (:principal plan)
                                              :command (str (random-uuid)) :occurrence occurrence :result result})
                  (publish! host plan (assoc result :id occurrence)))
                (notify!))))))
      (locking state
        (when (current?)
          (swap! monitor-service update :faults disj id)))
      (catch Exception e
        (locking state
          (when (current?)
            (when-not (contains? (:faults @monitor-service) id)
              (incident/report! :schedule nil e))
            (swap! monitor-service update :faults (fnil conj #{}) id)
            (notify!)))))))

(defn- timed [s]
  (for [[id {:keys [plan]}] (:activities s)
        :when (and (or (:interval plan) (:follow plan)) (= :enabled (:state plan)))] id))

(defn outstanding
  "Pairs of wait kind and start time for open desks. Never reopen a Memory
   or interpret a lost observation from a previous clock as live IO."
  [s service now]
  (cond-> (for [id (timed s)
                :let [plan (get-in s [:activities id :plan])
                      due (wake service plan)
                      status (when (:follow plan) (get-in service [:wiki id]))
                      running? (and (:follow plan)
                                    (#{:running :stopping} (get-in s [:turns (:last-run plan) :status])))]
                :when (and due (pos? due) (<= due now) (not running?))]
            [(case status
               :review :review
               (:busy :limit :no-credit :room-spent) :capacity
               (:configuration :denied :deferred) :held
               :due) due])
    (:reading-since service) (conj [:source (:reading-since service)])))

(defn- tick! [{:keys [state monitor-service] :as host} fold c date]
  (doseq [id (timed @state)]
    (if (get-in @state [:activities id :plan :follow])
      (let [plan (get-in @state [:activities id :plan])
            now (inst-ms date)]
        (when (and (:drive-wiki! host) (>= now (wake @monitor-service plan)))
          ;; Recheck the selected plan under the directory and room locks.
          (let [status (try ((:drive-wiki! host) (assoc host :expected-wiki plan) id c)
                            (catch Exception e
                              (when-not (= :fault (get-in @monitor-service [:wiki id]))
                                (incident/report! :schedule nil e))
                              :fault))]
            (locking state
              (when (and status (identical? c (:clock @monitor-service)))
                (let [idle? (#{:waiting :caught-up} status)
                      current (get-in @state [:activities id :plan])]
                  (when (and idle? (= (:nudge current) (:nudge plan)))
                    (swap! monitor-service assoc-in [:wake id] [current (+ now maintenance/hour-ms)]))
                  (when (or idle? (not= status (get-in @monitor-service [:wiki id])))
                    (swap! monitor-service assoc-in [:wiki id] status)
                    ((:notify! host)))))))))
      (tick-one! host fold c date id)))
  (locking state
    (when (and c (identical? c (:clock @monitor-service)) (empty? (timed @state)))
      (sp/cancel-task! (:ticker c))
      (swap! monitor-service assoc :finished? true))))

(defn close! [{:keys [state monitor-service]}]
  ;; Detach under the same monitor as the handler. In-flight tasks join
  ;; with the control room and cannot reenter after the journal is released.
  (let [{:keys [clock reader]} (locking state (first (reset-vals! monitor-service nil)))]
    (doseq [task (keep identity [reader (:ticker clock)])] (sp/cancel-task! task))))

(defn recover-posts! [{:keys [state] :as host}]
  ;; Reconcile once on journal open. Changing a different activity should
  ;; never have to look up all historical posts in the room.
  (doseq [{:keys [plan checks]} (vals (:activities @state))
          row (reverse checks) :when (:post row)]
    (publish! host plan row)))

(defn supervise! [{:keys [state control monitor-service] :as host} fold]
  (locking state
    (if (and (seq (timed @state)) (clock/wall-clock-room? control))
      (do
        (when (:finished? @monitor-service) (close! host))
        (when-not (:clock @monitor-service)
          (let [spawn #(d/spawn-in! control %)
                c (clock/start! (:ctx control) spawn)]
            (try
              (reset! monitor-service {:clock c :reader (clock/consume! c spawn #(tick! host fold c %))})
              (catch Throwable e (sp/cancel-task! (:ticker c)) (throw e)))))
        (clock/tick! (:clock @monitor-service)))
      (close! host))))

(defn wiki-note [host {:keys [command actor message room] :as request}]
  (maintenance/destination host request)
  (let [{:keys [text]} (maintenance/post host actor message)
        reader (resident/open! {:source maintenance/source :timeout-ms 5000
                                :grant {:room (:id (:control host)) :actor :wiki :operations {}}})]
    (try
      ;; Preserve wiki links but prevent fences and HTML block markers.
      (resident/step! reader {:id command :message message :room room
                              :quotation (str "> " (str/replace
                                                    (str/escape text
                                                      {\< "&lt;" \> "&gt;" \u0060 "&#96;"})
                                                    #"\r\n?|\n" "\n> "))})
      (finally (resident/close! reader)))))
