(ns is.simm.desktop.sync.reader
  "One authorized desktop observation. The adapter supplies the live session,
   encoding and handoff. No command can be submitted by retrying a capture."
  (:require [is.simm.desktop.calendar-delivery :as calendar-delivery]
            [is.simm.desktop.controlled-mail :as controlled-mail]
            [is.simm.desktop.mail :as mail]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.room-calendar :as room-calendar]
            [is.simm.desktop.room-connections :as connections]
            [is.simm.desktop.sync.channel :as channel])
  (:import [java.lang.ref WeakReference]
           [java.util.concurrent Semaphore TimeUnit]))

(defn pool []
  (let [workers 8 capacity 128
        readers (Semaphore. workers true)
        observers (Semaphore. capacity)
        refused (atom 0)]
    {:readers readers :observers observers :refused refused
     :stats (fn [] {:active (- workers (.availablePermits readers))
                    :queued (.getQueueLength readers)
                    :occupied (- capacity (.availablePermits observers))
                    :refused @refused})}))

(defn- requested-rooms [data]
  (when (vector? (:rooms data)) (:rooms data)))

(defn- timeline-rooms [data]
  (let [{:keys [op rooms room]} (:activity data)
        activity (case op :calendar [room] :calendar-overview (when (vector? rooms) rooms) nil)
        windows (when (map? (:windows data)) (take 3 (vals (:windows data))))]
    (set (concat (requested-rooms data) (map :room windows) activity))))

(defn- post-interest [data]
  ;; Only narrow demand we understand. Search, briefing, other histories
  ;; and new perspectives may depend on posts from any room.
  ;; A shared wait represents other tabs with unknown interests.
  (if (and (true? (:independent-wait? data))
           (every? #{:rooms :windows :rail :browsers :documents :activity
                     :cursor :after :heads :view-heads :independent-wait?} (keys data))
           (or (nil? (:activity data)) (#{:calendar :calendar-overview} (get-in data [:activity :op]))))
    (timeline-rooms data)
    (constantly true)))

(defn- render-snapshot [host actor snapshot room-pages]
  ;; Discussion roots and receipt lookup need rendered windows, before compaction.
  (let [{:keys [loaded pages] :as view}
        (-> snapshot
            (update :loaded update-vals ops/render-view)
            (update :pages update-vals #(update % :data ops/render-view)))
        shared (controlled-mail/visible-pages
                (:controlled-mail host)
                (select-keys room-pages
                             (for [[pane {:keys [request data]}] pages
                                   :when (or (nil? (:thread request))
                                             (and (get-in data [:root :source-discussion?])
                                                  (= (:thread request) (get-in data [:root :id]))))]
                               pane)))
        copies (calendar-delivery/copies host actor
                 (concat loaded (for [[_ {:keys [request data]}] pages] [(:room request) data])))]
    (cond-> view
      shared (assoc :room-mail shared)
      (= :calendar-overview (get-in view [:activity :request :op]))
      (update-in [:activity :data] #(% ops/render-view))
      (= :calendar (get-in view [:activity :request :op]))
      (update-in [:activity :data] ops/render-view)
      copies (assoc-in [:settings :personal :calendar-copies] copies))))

(defn- snapshot [host actor data cursor {:keys [controlled external access]}]
  (let [{:keys [rooms] :as roster} (ops/invoke! host actor :rooms {})
        roster (update roster :directory
                       #(mapv (fn [entry] (cond-> entry
                                            (:meeting host) (assoc :meeting? true)
                                            (:captions? host) (assoc :captions? true)
                                            (:records-calls? host) (assoc :records-calls? true)
                                            (:hear! host) (assoc :live-speech? true)
                                            (:narrate host) (assoc :narration? true))) %))
        mailbox (mail/settings host actor)
        calendars (when-let [settings (get-in host [:calendars :settings])] (settings actor))
        ;; Only authenticated desktop observations add the owner's private schedule.
        calendar-host (if-let [events (get-in host [:calendars :desktop-events])]
                        (assoc host :room-events (partial events actor)) host)
        accounts (when-let [settings (get-in host [:external-accounts :settings])] (settings actor))
        room-mirrors (when-let [rooms (get-in host [:mirrors :rooms])] (rooms actor))
        mirrors (when-let [settings (get-in host [:mirrors :settings])] (settings actor))
        imports (when-let [settings (get-in host [:imports :settings])] (settings actor))
        connection (connections/settings host actor (:directory roster))
        requested-docs (set (take 32 (when (vector? (:documents data)) (:documents data))))
        documents (into {} (for [{room :id :keys [memories]} (:directory roster)
                                 {:keys [id generation native?]} memories
                                 :let [key [room id generation]]
                                 :when (and (not native?) (requested-docs key))]
                             [key (ops/invoke! host actor :document
                                               {:room room :memory id :generation generation})]))
        browsers (into {} (for [[pane request] (concat (take 3 (when (map? (:browsers data)) (:browsers data)))
                                                     (take 16 (when (map? (:rail data)) (:rail data))))
                                 :when (and (string? pane) (map? request)
                                            (or (not (contains? (:rail data) pane))
                                                (and (or (:folder request) (:search request))
                                                     (not (:path request)))))]
                             (let [cmd (cond-> request
                                         (:path request) (assoc :focused true)
                                         (get (:heads data) pane) (assoc :if-head (get (:heads data) pane)))]
                               [pane {:request request
                                      :data (cond
                                              (and (:conversations? request) (contains? request :room))
                                              (if (contains? (:rail data) pane) {:error :denied}
                                                  (get controlled pane {:error :denied}))
                                              (:conversations? request)
                                              (mail/observe host actor request (get (:heads data) pane))
                                              (:git? request) (ops/invoke! host actor :git-status (dissoc request :git?))
                                              :else (ops/invoke! host actor :files cmd))}])))
        pages (into {} (for [[pane request] (take 3 (when (map? (:windows data)) (:windows data)))
                             :when (and (string? pane) (map? request) (some #{(:room request)} rooms))]
                         [pane {:request request :data (ops/invoke! host actor :workspace (dissoc request :selection))}]))
        requested (set (requested-rooms data))
        loaded (into {} (for [room rooms :when (contains? requested room)]
                          [room (ops/invoke! host actor :workspace {:room room})]))]
    (cond-> (merge roster
                   (hash-map :documents documents :browsers browsers :pages pages
                   :cursor cursor :loaded loaded :membership-revision access)
                   (ops/actions host actor))
      external (assoc :external (connections/response host external))
      connection (assoc-in [:settings :connections] connection)
      (:build host) (assoc :build (:build host))
      calendars (assoc-in [:settings :calendars] calendars)
      accounts (assoc-in [:settings :personal :external-accounts] accounts)
      room-mirrors (assoc-in [:settings :room-mirrors] room-mirrors)
      mirrors (assoc-in [:settings :personal :file-mirrors] mirrors)
      mirrors (assoc-in [:settings :personal :mirror-memories]
                        (into [] (keep (fn [{:keys [id title]}]
                                        (when (organization/private-file-destination @(:organization host)
                                                (parse-uuid actor) (parse-uuid id))
                                          {:id id :title title}))) (:owned roster)))
      imports (assoc-in [:settings :personal :file-imports] imports)
      mailbox (assoc-in [:settings :personal :mail] mailbox)
      mailbox (update :owned into (mail/memories mailbox))
      (map? (:accounting data))
      (assoc :accounting {:request (:accounting data) :data (ops/invoke! host actor :book-report (:accounting data))})
      (map? (:briefing data))
      (assoc :briefing {:request (:briefing data) :data (ops/invoke! host actor :briefing (:briefing data))})
      (map? (:issues data)) (assoc :issues (ops/invoke! host actor :issues {}))
      (map? (:search data))
      (assoc :search {:request (:search data) :data (ops/invoke! host actor :search (:search data))})
      (= :calendar-overview (get-in data [:activity :op]))
      (assoc :activity {:request (:activity data)
                        :data (room-calendar/capture-overview #(ops/invoke! calendar-host actor :calendar %) rooms (:activity data))})
      (and (map? (:activity data))
           (#{:calendar :wiki-history :message-history :run-history :file-history} (get-in data [:activity :op])))
      (assoc :activity (let [{:keys [op] :as request} (:activity data)]
                         {:request request :data (ops/invoke! (if (= op :calendar) calendar-host host) actor op (dissoc request :op))})))))

(defn- current-version [{:keys [organization calendars] :as host} actor request known-access]
  (cond-> {:directory (ops/directory-version host)
           :access (or known-access (some->> actor parse-uuid (organization/access-revision @organization)))}
    (and calendars (#{:calendar :calendar-overview} (:op request)))
    (assoc :schedule (let [version! (:version calendars)]
                       (if (= :calendar-overview (:op request))
                         (mapv version! (when (vector? (:rooms request)) (:rooms request)))
                         (version! (:room request)))))))

(defn version [host actor request]
  (current-version host actor request nil))

(defn- basis [host actor data known-access]
  (assoc (current-version host actor (:activity data) known-access)
         :chats (ops/room-versions host actor (timeline-rooms data))
         :mirror-grants (when-let [items (get-in host [:external-accounts :selections])]
                          (mapv (juxt :id :revision) (items actor)))
         :controlled (controlled-mail/observations host actor data)
         :room-pages (controlled-mail/room-pages host actor data)
         :external (connections/projections host actor data)
         :private (when (:mail host) (mail/snapshot-revisions host actor (:browsers data)))))

(defn- at-organization
  "One read-only organization value for this stage, including desks looked
   up through the host. Keep desk lookup live to see closure and replacement.
   Never use this host for a command or carry it to the next stage."
  [{:keys [organization lookup] :as host}]
  (let [db @organization
        value (delay db)]
    (assoc host :organization value
           :lookup (fn [id]
                     (when-let [desk (lookup id)]
                       (assoc desk :organization value))))))

(defn- capture [host actor data cursor session]
  (let [initial (at-organization host)]
    (if-let [live (session initial)]
      (let [directory (ops/prepare-directory (assoc initial ::ops/roster (:roster live)) actor)]
        (locking (:fence host)
          (let [current (at-organization host)]
            (cond
              (not= actor (:actor (session current))) {:error :expired}
              (not (identical? (:db directory) @(:organization current))) {:retry true}
              :else
              (let [cut (basis current actor data (:access directory))
                    {:keys [pending bases]} (ops/capture-bases current (:chats cut))]
                (if pending
                  {:pending pending}
                  {:cut cut
                   :organization (WeakReference. (:db directory))
                   :contacts (select-keys directory [:people :members])
                   :view (snapshot (assoc current ::ops/prepared directory ::ops/bases bases)
                                   actor data cursor cut)}))))))
      {:error :expired})))

(def ^:private schedule-path [:activity :data :schedule])

(defn- prepare [host actor data cursor session encode]
  (let [{:keys [cut view contacts organization] :as attempt} (capture host actor data cursor session)]
    (if-not view
      attempt
      (let [reply (-> (channel/compact actor (:view-heads data) (render-snapshot host actor view (:room-pages cut)) contacts)
                      (room-calendar/at-delivery schedule-path (System/currentTimeMillis)))
            observed (get-in reply (conj schedule-path :observed))]
        {:packet (encode reply)
         :check! (fn []
                   (locking (:fence host)
                     (let [current (at-organization host)]
                       (cond
                         (not= actor (:actor (session current))) :expired
                         ;; Only an identical value permits reuse of the access revision.
                         (not= cut (basis current actor data
                                          (when (identical? @(:organization current)
                                                            (.get ^WeakReference organization))
                                            (:access cut)))) :changed
                         (room-calendar/expired? {:observed observed} (System/currentTimeMillis)) :changed
                         :else :ok))))}))))

(defn- remaining [deadline]
  (max 0 (quot (- deadline (System/nanoTime)) 1000000)))

(defn- refresh [^Semaphore readers deadline attempt]
  ;; A retry retains just the publication wake. No DB, provisional reply,
  ;; admission monitor or reader permit survives the wait.
  (loop []
    (if-not (and (pos? (remaining deadline)) (.tryAcquire readers (remaining deadline) TimeUnit/MILLISECONDS))
      {:error :busy}
      (let [{:keys [pending retry] :as result} (try (attempt) (finally (.release readers)))]
        (cond
          retry (recur)
          (nil? pending) result
          :else (let [ms (remaining deadline)]
                  (if (and (pos? ms) (deref pending ms false))
                    (recur)
                    {:error :busy})))))))

(defn observe!
  "One bounded request. Call check! at the last controlled handoff, including
   after any queueing. Only :ok releases the encoded packet to this viewer."
  [{:keys [observation-pool] :as host} actor data stream session encode deliver!]
  (if (> (count (requested-rooms data)) 3)
    (deliver! (constantly :invalid) nil)
    (let [;; The desktop aborts at 30s. Leave time to send a busy reply.
          deadline (+ (System/nanoTime) 28000000000)
          cursor (channel/cursor! stream (:cursor data) 20000 (post-interest data))
          {:keys [^Semaphore observers readers refused]} observation-pool]
      (if-not (.tryAcquire observers)
        (do (swap! refused inc) (deliver! (constantly :busy) nil))
        (try
          (ops/prepare-views! host actor (concat (take 3 (when (map? (:browsers data)) (vals (:browsers data))))
                                                 (take 16 (when (map? (:rail data)) (vals (:rail data))))))
          (connections/prepare! host actor data)
          (when-let [prepare! (get-in host [:mirrors :prepare!])] (prepare! actor))
          (let [{:keys [error check! packet]} (refresh readers deadline #(prepare host actor data cursor session encode))]
            (deliver! (or check! (constantly error)) packet))
          (finally (.release observers)))))))
