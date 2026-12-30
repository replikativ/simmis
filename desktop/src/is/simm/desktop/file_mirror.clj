(ns is.simm.desktop.file-mirror
  "Personally selected file mirrors. Only the connected person can
   approve a refresh or schedule. Room readers have a separate checked path."
  (:require [clojure.string :as str]
            [is.simm.desktop.file-sources :as sources]
            [is.simm.desktop.connector-activity :as activity]
            [is.simm.desktop.incident :as incident]
            [is.simm.desktop.mirror-draft :as draft]
            [is.simm.desktop.mirror-store :as store]
            [is.simm.desktop.mirror-proposal :as proposal]
            [is.simm.desktop.mirror-sync :as sync]
            [is.simm.desktop.room-mirrors :as rooms]
            [is.simm.desktop.trusted-review :as review]))

(defn- check [ok]
  (when-not ok (throw (ex-info "File mirror unavailable" {}))))

(defn- change! [{:keys [fence external-accounts] :as host} actor live? scheduled?
                {:keys [target selection label]} {:keys [id revision head file confirm] :as data}]
  (let [data (if head data (dissoc data :confirm))
        current #((:current external-accounts) target)
        grant (current)
        _ (check (some #(and (= id (:id %)) (= revision (:revision %)))
                       ((:selections external-accounts) actor)))
        until (+ (System/currentTimeMillis) 300000)
        allowed? #(locking fence (and (< (System/currentTimeMillis) until)
                                     (live?) (= grant (current))))
        live! #(check (allowed?))
        binding [id grant]
        prepare #(do (live!)
                     {:display (merge (select-keys target [:provider :address])
                                      {:action "file-mirror-v1" :label label :selection selection})})]
    (check (and revision (= revision (:revision grant))
                (if (contains? data :head)
                  (and (string? head) (string? file) (= #{:id :revision :head :file} (set (keys data))))
                  (= #{:id :revision} (set (keys data))))))
    (live!)
    (let [decision (when-not (or head scheduled?) (review/personal! host actor confirm prepare identity))]
      (if (:error decision)
        decision
        (let [source ((:transport external-accounts) (assoc target :subject (:subject grant)) revision allowed?)
              scan (partial (:mirror! source) selection)]
          (if head
            (store/preview host binding scan live! head file)
            (store/refresh! host binding scan live!)))))))

(defn- navigate [{:keys [path choices more]} step]
  (cond
    (= step :back) (do (check (seq path)) [(pop path) nil])
    (= step :more) (do (check more) [path more])
    :else (let [choice (when (nat-int? step) (get choices step))]
            (check (and choice (< (count path) 100)))
            [(conj path choice) nil])))

(defn- choose! [{:keys [external-accounts fence]} pages actor live?
                {:keys [id revision action page step label] :as data}]
  (let [now #(System/currentTimeMillis)
        account #((:picker external-accounts) actor id revision)
        target (account)
        grant (when target ((:current external-accounts) target))
        until (+ (now) 60000)
        allowed? #(and (< (now) until) (live?) (= target (account)))
        view (when page (some #(when (= page (:page %)) %) @pages))
        owner [actor id revision]
        fields #{:action :id :revision}]
    (check (and target grant (= revision (:revision grant)) (allowed?)
                (or (= fields (set (keys data)))
                    (and view (= owner (:owner view)) (< (now) (:until view))))))
    (case action
      :browse
      (let [_ (check (= (set (keys data)) (if page (conj fields :page :step) fields)))
            [path token] (if page (navigate view step) [[] nil])
            source ((:transport external-accounts) (assoc target :subject (:subject grant)) revision allowed?)
            {:keys [choices more]} ((:browse! source) (:selection (peek path)) token)
            handle (str (random-uuid))]
        (locking fence
          (check (allowed?))
          ;; Browser navigation names a short-lived page and a row. No
          ;; caller-supplied provider query, path or continuation token.
          (swap! pages #(vec (take 16 (cons {:page handle :owner owner :until (+ (now) 300000)
                                       :path path :choices choices :more more}
                                      (filter (fn [v] (< (now) (:until v))) %)))))
          {:page handle :path (mapv :name path) :folders (mapv :name choices) :more? (boolean more)}))
      :save
      (let [selection (:selection (peek (:path view)))]
        (check (and (= (conj fields :page :label) (set (keys data))) selection
                    (string? label) (not (str/blank? label)) (<= (count label) 80)))
        (locking fence
          (check (allowed?))
          ((:edit-selections! external-accounts) actor id revision
           (fn [items]
             (check (and (< (count items) 64) (not-any? #(= selection (:selection %)) items)))
             (conj items {:id (str (random-uuid)) :label (str/trim label) :selection selection}))))))))

(defn- forget! [{:keys [fence external-accounts]} actor live? item {:keys [id revision] :as data}]
  (locking fence
    (check (and (live?) (= revision (:revision item))
                (= #{:action :id :revision} (set (keys data)))))
    ((:edit-selections! external-accounts) actor (:account item) revision
     (fn [items] (filterv #(not= id (:id %)) items)))))

(defn- summaries
  "A disposable index of counts per owner and continuous grant. Install
   the read under the fence, then do the disk I/O outside it. An invalidated
   read can finish, but has no way to put itself back in the index."
  [{:keys [external-accounts fence wake!] :as host}]
  (let [index (atom {})
        key-of (juxt :id :revision)
        load-counts (fn [binding]
                      (delay
                        (try {:counts (store/attention host binding)}
                             (catch Exception e
                               (incident/report! :mirror-status nil e)
                               {:counts :unavailable :retry-after (+ (System/currentTimeMillis) 30000)}))))
        expired? (fn [entry]
                   (when (realized? entry)
                     (when-let [deadline (:retry-after @entry)]
                       (<= deadline (System/currentTimeMillis)))))]
    {:prepare!
     (fn [actor]
       (let [reads
             (locking fence
               (let [old (get @index actor)
                     next (into {}
                                (for [{:keys [id revision target] :as item} ((:selections external-accounts) actor)
                                      :let [grant ((:current external-accounts) target)
                                            k (key-of item)
                                            prior (get old k)]
                                      :when (and (= actor (:person target)) revision (= revision (:revision grant)))]
                                  [k (if (or (nil? prior) (expired? prior))
                                       (load-counts [id grant])
                                       prior)]))]
                 (swap! index assoc actor next)
                 (vals next)))]
         (run! deref reads)))
     :lookup (fn [actor item]
               (when-let [entry (get-in @index [actor (key-of item)])]
                 (when (realized? entry) (:counts @entry))))
     :invalidate! (fn [actor item]
                    (locking fence
                      (swap! index update actor dissoc (key-of item)))
                    (when wake! (wake! actor)))}))

(defn- stage [{:keys [action head stop]}]
  (case action
    nil (if head :mirror-preview :mirror-refresh)
    :browse :mirror-browse
    :save :mirror-select
    :schedule (if stop :mirror-schedule-stop :mirror-schedule-start)
    :merge-proposal :mirror-publish
    :merge-manual :mirror-manual
    :keep-provider :mirror-resolve
    :download :mirror-download
    :propose :mirror-propose
    :forget :mirror-remove
    :export-proposal :mirror-export
    :copy-draft :mirror-copy
    nil))

(defn service [{:keys [external-accounts] :as host}]
  (when (:picker external-accounts)
    (let [{:keys [prepare! lookup invalidate!]} (summaries host)
          heads (atom {})
          pages (atom [])
          shared (rooms/service host heads)
          use! (fn [actor live? item data scheduled?]
                 ;; Invalidate replies while replacing the observed head.
                 (let [id (:id item)]
                   (locking (:fence host)
                     ((:invalidate! shared) id)
                     (swap! heads dissoc id))
                   (let [reply (if (= :forget (:action data))
                                 (forget! host actor live? item data)
                                 (change! host actor live? scheduled? item data))]
                     (locking (:fence host)
                       (when-let [head (:head reply)] (swap! heads assoc id head))
                       (when (or (:changed reply) (:head reply))
                         ((:changed! shared) item (:head reply))))
                     reply)))
          checked-preview! (fn [actor live? item data]
                        (try
                          (change! host actor live? false item data)
                          (catch Exception e
                            (locking (:fence host)
                              ((:invalidate! shared) (:id item))
                              (swap! heads dissoc (:id item)))
                            (throw e))))
          proposals (proposal/service host heads checked-preview!
                      (fn [item]
                        ((:invalidate! shared) (:id item))
                        (swap! heads dissoc (:id item))
                        ((:changed! shared) item nil))
                      (fn [actor live? item data] (use! actor live? item data true)))
          action (fn [_ actor live? item data]
                   (case (:action data)
                     :copy-draft
                     (let [{:keys [head file]} data
                           request (select-keys data [:id :revision :head :file])]
                       (check (and (string? head) (string? file)
                                   (= #{:action :id :revision :head :file :memory :path} (set (keys (dissoc data :confirm))))))
                       (draft/copy! host actor item
                         #(and (live?) (= head (get @heads (:id item)))
                               (some #{item} ((:selections external-accounts) actor)))
                         #(checked-preview! actor live? item request) data))
                     (:download :keep-provider)
                     (let [{:keys [action head file attempt side]} data
                           request (select-keys data [:id :revision :head :file])
                           _ (check (and (string? head) (string? file)))
                           result (checked-preview! actor live? item request)
                           current? #(check (and (live?) (= head (get @heads (:id item)))
                                                 (some #{item} ((:selections external-accounts) actor))))]
                       (current?)
                       (check (and (:original result) (= attempt (:attempt result))))
                       (if (= :keep-provider action)
                         (store/keep-provider! host [(:id item) ((:current external-accounts) (:target item))]
                                               head file attempt current?)
                         (let [bytes (when (#{:local :provider} side) (get (meta result) side))]
                           (check bytes)
                           {:head head :download bytes})))
                     :propose ((:propose! proposals) actor live? item data)
                     (:export-proposal :merge-proposal :merge-manual) ((:decide! proposals) actor live? item data)
                     :review-share ((:prepare! shared) actor live? item data)
                     :share ((:approve! shared) actor live? item data)
                     (use! actor live? item data false)))
          tracked (fn [host actor live? item data]
                    (try
                      (action host actor live? item data)
                      (catch Exception e
                        ;; File source admission converts exceptions into safe replies.
                        (when-let [operation (stage data)] (incident/report! operation nil e))
                        (throw e))
                      (finally
                        ;; Even a lost response can follow a durable local merge.
                        (when (#{:mirror-publish :mirror-manual :mirror-resolve :mirror-remove :mirror-refresh}
                                (stage data))
                          (invalidate! actor item)))))
          describe (fn [_ actor {:keys [target] :as item}]
                     (let [counts (lookup actor item)]
                       (cond-> {}
                         counts (assoc :sync-counts counts)
                         (not (contains? (:reviewers host) actor)) (assoc :password? true)
                         (proposal/writer external-accounts target ((:current external-accounts) target))
                         (assoc :publish? true))))
          service (sources/service host (:selections external-accounts) describe tracked)
          schedule (sync/service host #(System/currentTimeMillis)
                     (fn [item live?]
                       (let [actor (get-in item [:target :person])
                             refresh! (fn []
                                        (try (use! actor live? item (select-keys item [:id :revision]) true)
                                             (catch Exception e
                                               (incident/report! :mirror-scheduled nil e)
                                               (throw e))
                                             (finally (invalidate! actor item))))]
                         (activity/measure! :mirror-scheduled #((:exclusive! service) (:id item) refresh!)))))
          change (fn [actor live? data]
                   (case (:action data)
                     (:browse :save) (choose! host pages actor live? data)
                     :room-read (if-let [id ((:selection-id shared) (:id data))]
                                  ((:exclusive! service) id #((:read! shared) actor live? data))
                                  {:error :unavailable})
                     :schedule ((:change! schedule) actor live? data)
                     :withdraw ((:remove! shared) actor live? data)
                     ((:change! service) actor live? data)))]
      (assoc service
             :prepare! prepare!
             :sync schedule
             :settings (fn [actor]
                         (not-empty (mapv (fn [item]
                                            (if-let [status ((:status schedule) actor item)]
                                              (assoc item :schedule status) item))
                                          ((:settings service) actor))))
             :rooms (:rooms shared)
             :account-changed! (:account-changed! shared)
             :change! (fn [actor live? data]
                        (try
                          (if-let [operation (stage data)]
                            (activity/measure! operation #(change actor live? data))
                            (change actor live? data))
                          (catch Exception _ {:error :unavailable})))
             :current? (fn [actor {:keys [id revision]} {:keys [page head shared-view] :as reply}]
                         (cond
                           shared-view ((:current? shared) actor reply)
                           page ((:picker external-accounts) actor id revision)
                           :else (and (= head (get @heads id))
                                      (some #(and (= id (:id %)) (= revision (:revision %)))
                                            ((:settings service) actor)))))))))
