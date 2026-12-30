(ns is.simm.desktop.controlled-mail
  "Read an approved, fixed selection through one room. Only a host with an
   independent source authority may install this reader. Personal JSON copies
   cannot supply that authority. Reads run under the desktop fence."
  (:require [clojure.string :as str]
            [hasch.core :as hasch]
            [is.simm.desktop.conversation-selection :as selection]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.conversation :as conversation]
            [is.simm.desktop.mail :as mail]
            [is.simm.desktop.mail-format :as fmt :refer [check]]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.trusted-review :as review])
  (:import [java.util.concurrent Callable Future FutureTask ScheduledExecutorService TimeUnit]))

(defn- gmail-authority
  "One fixed set of candidate messages on a connected Gmail offer. The
   operator's verifier runs outside the desktop fence. A lost verification
   closes this authority permanently, including any refresh in flight."
  [{:keys [organization fence mail]} owner folder ids
   {:keys [now max-age-ms expires-at purge-by permitted? registry selection-id] :as limits}]
  (let [offer (some #(when (= folder (:id %)) %) (get-in mail [:sources (str owner)]))
        {:keys [connected? revision generation] :as connection} (org/mail-connection @organization owner folder)
        ^ScheduledExecutorService deadlines (:deadlines mail)
        _ (check (and (not (.isShutdown deadlines)) connected? (= "gmail" (:provider offer))
                      (vector? ids) (seq ids) (<= (count ids) fmt/max-messages)
                      (= (count ids) (count (set ids)))
                      (pos-int? max-age-ms) (pos-int? expires-at) (pos-int? purge-by)
                      (< (now) expires-at) (<= expires-at purge-by)))
        grant (merge (select-keys limits [:max-age-ms :expires-at :purge-by])
                       {:subject (parse-uuid (:google-account offer)) :authorization (random-uuid)
                        :connection revision :generation generation
                        :scope (if (:account offer) :account :folder)})
        approvals (or registry (atom {}))
        state (atom :pending)
        writer (Object.)]
    (letfn [(cancel-timer! []
              (when-let [timer (:timer @state)] (.cancel ^Future timer false)))
            (close! []
              (cancel-timer!)
              (let [[old _] (reset-vals! state :closed)
                    [before _] (if registry
                                 (swap-vals! approvals dissoc selection-id)
                                 (reset-vals! approvals {}))
                    removed (if registry [(get before selection-id)] (vals before))]
                ;; A blocked reader can observe cancellation immediately.
                (when-let [task (:task old)] (.cancel ^Future task true))
                (swap! (:withdrawals mail) dissoc close!)
                (doseq [reader (set (mapcat #(get-in % [:audience :readers]) removed))
                        :while (not (.isShutdown deadlines))]
                  ((:wake! mail) (str reader)))))
            (valid? [t start]
              (and (not= :closed @state) (not (.isShutdown deadlines)) (<= start t) (< (- t start) max-age-ms)
                   (< t expires-at)))
            (active? [t]
              (if (and (valid? t (:verified-at @state t))
                       (= connection (org/mail-connection @organization owner folder))
                       (permitted?))
                true
                (do (close!) false)))
            (expire! [start]
              ;; A previous timer must never remove a newer verification.
              (locking fence
                (when (= start (:verified-at @state)) (close!))))
            (schedule-expiry! [start]
              (let [t (now)
                    delay (min (- expires-at t) (- max-age-ms (- t start)))]
                (check (pos? delay))
                {:verified-at start
                 :timer (.schedule deadlines ^Runnable #(expire! start) delay TimeUnit/MILLISECONDS)}))
            (tick! [verify]
              ;; Keep checking authority during blocked I/O, including the first
              ;; comparison. Only an attached selection may start another read.
              (locking fence
                (try
                  (let [t (now)]
                    (when (active? t)
                      (.schedule deadlines ^Runnable #(tick! verify) 1 TimeUnit/SECONDS)
                      (when (and (contains? @approvals selection-id)
                                 (not (:task @state)) (not (:queued? @state))
                                 (>= (- t (:verified-at @state)) (quot max-age-ms 2)))
                        (swap! state assoc :queued? true)
                        (Thread/startVirtualThread (fn [] (refresh! verify))))))
                  (catch Exception _ (close!)))))
            (begin! [verify]
              (locking fence
                (let [start (now)]
                  (when (active? start)
                    ;; Bound the first request too. During a refresh the
                    ;; previous snapshot's earlier deadline still applies.
                    (when (= :pending @state)
                      (reset! state (schedule-expiry! start))
                      (swap! (:withdrawals mail) assoc close! [(str owner) (str folder)])
                      (when registry
                        (.schedule deadlines ^Runnable #(tick! verify) 1 TimeUnit/SECONDS)))
                    (let [source (select-keys offer [:provider :address :folder :account :google-account])
                          previous (:cursor @state)
                          allowed? (fn []
                                     (locking fence
                                       (let [t (now)]
                                         (and (active? t) (valid? t start)))))
                          task (FutureTask. ^Callable (bound-fn []
                                                       (check (allowed?))
                                                       (verify allowed? source ids previous)))]
                      (swap! state assoc :task task)
                      [start task])))))
            (publish! [start {:keys [messages cursor]}]
              (check (and (string? cursor) (seq cursor)
                          (vector? messages) (= (count ids) (count messages))))
              (let [rows (mapv #(select-keys % [:id :thread :from :to :date :subject :text :partial]) messages)]
                (locking fence
                  (let [t (now)]
                    (if (and (active? t) (valid? t start)
                             (= ids (mapv :id rows))
                             (or (nil? (:messages @state)) (= rows (:messages @state))))
                      (do
                        (cancel-timer!)
                        (reset! state (merge grant (schedule-expiry! start) {:messages rows :cursor cursor}))
                        true)
                      (do (close!) false))))))
            (refresh! [verify]
              ;; Only interrupt our own task, never a caller or pooled worker.
              ;; A cancellation before start prevents the task from running.
              (check (not (Thread/holdsLock fence)))
              (locking writer
                (try
                  (when-let [[start task] (begin! verify)]
                    (Thread/startVirtualThread task)
                    (publish! start (.get ^Future task)))
                  (catch InterruptedException _
                    (locking fence (close!))
                    (.interrupt (Thread/currentThread))
                    false)
                  (catch Exception _ (locking fence (close!)) false))))]
      {:now now :approvals approvals :selection-id selection-id :refresh! refresh!
       :candidate-ids ids :label (select-keys offer [:provider :address :folder :account])
       :withdraw! (fn [] (locking fence (close!)))
       :current (fn [actor id]
                  (when (and (= owner actor) (= folder id))
                    (locking fence
                      (when (and (active? (now)) (:messages @state))
                        (dissoc @state :cursor :timer :task)))))})))

(defn- connector-plan
  [{:keys [gmail-connector] :as host} owner data]
  (let [{:keys [current now verify!]} gmail-connector
        {:keys [display google-account manifest] :as plan} (mail/review-plan host (str owner) data)]
    (when (and current now verify! (= :fixed (:audience display))
               (= "gmail" (get-in display [:source :provider])))
      (let [folder (parse-uuid (get-in manifest [:source :memory]))
            {:keys [revision permissions max-age-ms expires-at purge-by] :as grant} (current owner folder)]
        (when (and (= #{:revision :google-account :permissions :max-age-ms :expires-at :purge-by}
                      (set (keys grant)))
                   (uuid? revision) (= google-account (:google-account grant))
                   (= #{:gmail-read :mailbox-history} permissions)
                   (pos-int? max-age-ms) (pos-int? expires-at) (pos-int? purge-by)
                   (< (now) expires-at) (<= expires-at purge-by))
          (assoc plan :folder folder :grant grant
                 :display (assoc display :action "gmail-verify-v1"
                                 :reads [:account-identity :selected-raw-messages :mailbox-wide-change-metadata]
                                 :retains [:selected-text :history-cursor] :storage :memory-only
                                 :shares false
                                 :limits (select-keys grant [:max-age-ms :expires-at :purge-by]))))))))

(defn- start-verifier
  [{:keys [organization gmail-connector] :as host} owner {:keys [roster grant folder manifest]} live? & [registration]]
  (let [{:keys [current now verify!]} gmail-connector
        permitted? (fn []
                     (try (and (live?) (= grant (current owner folder))
                               (= roster (org/room-audience @organization owner (:room roster))))
                          (catch Exception _ false)))
        authority (gmail-authority host owner folder (:ids manifest)
                                   (merge grant registration {:now now :permitted? permitted?}))
        verify (fn [allowed? source ids cursor]
                 (let [result (verify! (:revision grant) allowed? source ids cursor)]
                   ;; Verify the private preview itself, including groups and
                   ;; text. A replacement cannot become a new review candidate.
                   (selection/reviewed-messages manifest (:source manifest)
                                                (mapv fmt/text-message (:messages result)))
                   result))]
    (assoc authority :refresh! #((:refresh! authority) verify)
           :candidate-room (:room roster) :candidate-choice (:choice manifest)
           :candidate-thread (get-in manifest [:source :thread]))))

(defn- review-gmail! [host owner data live? once?]
  (review/decide! host (str owner)
                  #(when (live?)
                     (try
                       (when-let [plan (connector-plan host owner data)]
                         (cond-> plan once? (assoc-in [:display :action] "gmail-check-once-v1")))
                       (catch Exception _ nil)))
                  #(start-verifier host owner % live?)))

(defn authorize-gmail!
  "Host-only controlled test. Confirm bounded provider reads independently
   of room disclosure. A successful result stays on the host. The connector
   supplies a nonblocking grant lookup and a verifier bound to its revision."
  [host owner data]
  (review-gmail! host owner data (constantly true) false))

(defn check-once!
  "One private comparison. Never install the resulting authority in a
   room. Release it even if verification fails or the client goes away."
  [host actor live? data]
  (let [result (review-gmail! host (parse-uuid actor) data live? true)]
    (if-let [refresh! (:refresh! result)]
      (try (if (and (live?) (refresh!)) {:verified true} {:error :unverified})
           (finally ((:withdraw! result))))
      result)))

(defn- authorized-copy
  "current is a nonblocking lookup of an immutable, verified snapshot. The
   authority rotates authorization on withdrawal, even if later reversed."
  [db {:keys [current now]} owner folder]
  (let [{:keys [connected? generation revision]} (org/mail-connection db owner folder)]
    (check connected?)
    (let [{:keys [subject authorization scope verified-at max-age-ms expires-at purge-by messages]
           :as copy} (current owner folder)
          t (now)]
      (check (and (uuid? subject) (uuid? authorization) (#{:folder :account} scope)
                  (= generation (:generation copy)) (= revision (:connection copy))
                  (pos-int? verified-at) (pos-int? max-age-ms)
                  (pos-int? expires-at) (pos-int? purge-by)
                  (<= verified-at t) (< (- t verified-at) max-age-ms)
                  (< t expires-at) (<= expires-at purge-by)
                  (vector? messages) (<= (count messages) fmt/max-messages)))
      {:source (assoc (select-keys copy [:subject :authorization :scope :connection :generation
                                        :max-age-ms :expires-at :purge-by])
                      :memory (str folder) :owner owner)
       :valid-until (min expires-at (+ verified-at max-age-ms))
       :messages messages})))

(defn- prepare [{:keys [organization controlled-mail]} owner folder room thread choice]
  (let [db @organization
        audience (org/room-audience db owner room)
        {:keys [source messages valid-until]} (authorized-copy db controlled-mail owner folder)
        rows (if thread (filterv #(= thread (:thread %)) messages) messages)]
    (check (or (nil? thread) (and (fmt/text? thread 160) (seq thread))))
    (let [result (selection/review (assoc source :thread thread) (mapv fmt/text-message rows) choice)]
      ;; Each Gmail verifier follows precisely one selection. Changes to
      ;; unrelated mail cannot affect its validity or visible head.
      (when-let [ids (:candidate-ids controlled-mail)]
        (check (and (= ids (get-in result [:selection :ids]))
                    (= room (:candidate-room controlled-mail))
                    (= thread (:candidate-thread controlled-mail))
                    (= choice (:candidate-choice controlled-mail)))))
      {:audience audience
       :manifest (selection/manifest result)
       :display {:action "mail-share" :valid-until valid-until :source (:label controlled-mail) :room (org/title db room) :room-id (str room)
                 :readers (mapv #(select-keys % [:name :handle :owner?]) (org/room-people db room))
                 :audience :fixed :messages (:messages result)
                 :scope (cond (:message choice) :message (:whole-thread? choice) :thread
                              :else (:scope choice))
                 :limits (select-keys source [:max-age-ms :expires-at :purge-by])}})))

(defn- attach!
  "Called once at the writer. A durable attachment alone cannot recover
   a manifest lost on expiry or restart."
  [{:keys [organization controlled-mail mail fence]} owner {:keys [manifest audience] :as plan}]
  (let [{:keys [room readers]} audience
        {:keys [approvals now]} controlled-mail
        id (or (:selection-id controlled-mail) (random-uuid))
        forget! (fn []
                  (locking fence (swap! approvals dissoc id))
                  (run! #((:wake! mail) (str %)) readers))]
    (org/change! organization owner {:op :attach-conversation :room room :command id})
    (let [basis (org/conversation-path @organization owner id audience)
          t (now)
          remaining (- (get-in manifest [:source :expires-at]) t)]
      (if (>= t (get-in plan [:display :valid-until]))
        {:error :changed}
        (do
          ;; A Gmail authority expires all its approvals with its snapshot.
          (when-not (:candidate-ids controlled-mail)
            (.schedule ^ScheduledExecutorService (:deadlines mail) ^Runnable forget! remaining TimeUnit/MILLISECONDS))
          (swap! approvals assoc id (assoc (select-keys plan [:manifest :audience])
                                           :generation (:generation basis) :current (:current controlled-mail)))
          (run! #((:wake! mail) (str %)) readers)
          {:room (str room) :memory (str id) :generation (:generation basis) :conversations? true})))))

(defn confirm!
  "Host integration seam for simulated consent. A rehearsal cannot answer a share request."
  [host owner folder room thread choice]
  (review/decide! host (str owner)
                  #(when (:controlled-mail host)
                     (try (prepare host owner folder room thread choice)
                          (catch clojure.lang.ExceptionInfo _ nil)))
                  (partial attach! host owner)))

(defn share!
  "Two separate one-use decisions. The browser supplies only a private preview.
   Register one verifier per attachment, never a mailbox-wide room authority."
  [{:keys [controlled-mail mail organization] :as host} actor live? data]
  (let [owner (parse-uuid actor)
        id (random-uuid)
        attached? (atom false)
        plan! (fn []
                (when (and (:registry? controlled-mail) (live?))
                  (try
                    (let [{:keys [folder display] :as plan} (connector-plan host owner data)]
                      (when (and (#{:message :thread} (:scope display))
                                 (some #(and (= folder (:id %)) (:share %)) (get-in mail [:sources actor])))
                        (update plan :display assoc :action "gmail-prepare-v1" :pair (str id))))
                    (catch Exception _ nil))))
        source (review/decide!
                host actor plan!
                (fn [{:keys [folder roster] :as plan}]
                  (let [room (:room roster)
                        valid? #(and (live?) (or (not @attached?) (org/conversation? @organization room id)))]
                    (assoc (start-verifier host owner plan valid?
                                           {:registry (:approvals controlled-mail) :selection-id id})
                           :folder folder))))]
    (if-let [refresh! (:refresh! source)]
      (try
        (if-not (refresh!)
          {:error :unverified}
          (let [writer (assoc host :controlled-mail source)
                result (review/decide!
                        host actor
                        #(when (plan!)
                           (try
                             (let [candidate (prepare writer owner (:folder source) (:candidate-room source)
                                                      (:candidate-thread source) (:candidate-choice source))]
                               (update candidate :display assoc :action "gmail-share-v1" :pair (str id)))
                             (catch Exception _ nil)))
                        (fn [plan]
                          (let [result (attach! writer owner plan)]
                            (when (:memory result) (reset! attached? true))
                            result)))]
            (if (:memory result) {:shared true} result)))
        (finally (when-not @attached? ((:withdraw! source)))))
      source)))

(defn- read-selection
  [db service person {:keys [memory room generation conversations?] :as request} previous]
  (check (and (true? conversations?) (string? memory) (string? room) (pos-int? generation)
              (= #{:memory :room :generation :conversations?} (set (keys request)))))
  (let [id (parse-uuid memory)
        {:keys [manifest audience current]} (get @(:approvals service) id)
        {:keys [owner]} audience]
    (check (and id (= memory (str id)) (= room (str (:room audience))) manifest))
    (let [basis (org/conversation-path db person id audience)]
      (check (= generation (:generation basis)))
      (let [{:keys [source messages valid-until]} (authorized-copy db (assoc service :current current) owner (parse-uuid (get-in manifest [:source :memory])))
            ids (set (:ids manifest))
            rows (into [] (comp (filter #(ids (:id %))) (map fmt/text-message)) messages)
            visible (selection/reviewed-messages manifest (assoc source :thread (get-in manifest [:source :thread])) rows)
            head (str (hasch/uuid [basis (:version manifest)]))]
        ;; Even a cached response depends on current consent and exact content.
        (if (= head previous) {:unchanged? true}
            {:head head :messages visible :valid-until valid-until :expires-at (:expires-at source)})))))

(defn- reply-context
  "Resolve the same fixed path used in Conversations. A message index is
   meaningful only inside this immutable selection. Never accept provider IDs."
  [{:keys [organization controlled-mail]} actor {:keys [room selection basis]}]
  (check (and (map? selection) (= #{:memory :generation} (set (keys selection)))))
  (let [db @organization
        person (parse-uuid actor)
        item (read-selection db controlled-mail person (assoc selection :room room :conversations? true) nil)
        id (parse-uuid (:memory selection))
        {:keys [audience suggestion] :as entry} (get @(:approvals controlled-mail) id)]
    (check (and entry (org/can? db person :contribute [:room (:room audience)])))
    (when-not (= basis (:version suggestion)) (throw (ex-info "Reply changed" {:reason :stale})))
    (assoc entry :id id :messages (:messages item))))

(defn- replace-suggestion! [{:keys [controlled-mail mail]} {:keys [id audience]} suggestion]
  (let [version (str (random-uuid))]
    (swap! (:approvals controlled-mail) assoc-in [id :suggestion] (assoc suggestion :version version))
    (run! #((:wake! mail) (str %)) (:readers audience))
    {:changed true}))

(defn suggest!
  "Under the desktop fence. One temporary wording per selection. A discard
   leaves a version, so an old editor cannot recreate a removed suggestion."
  [{:keys [organization] :as host} actor {:keys [action index text] :as data}]
  (try
    (let [{:keys [messages suggestion] :as ctx} (reply-context host actor data)
          fields #{:room :selection :basis :action}]
      (case action
        :suggest
        (if (and (= (conj fields :index :text) (set (keys data)))
                 (nat-int? index) (< index (count messages))
                 (or (nil? (:index suggestion)) (= index (:index suggestion)))
                 (fmt/text? text 32768) (not (str/blank? text)))
          (replace-suggestion! host ctx {:index index :text text :author (org/person-name organization actor)
                                         :at (System/currentTimeMillis)})
          {:error :invalid})
        :discard-suggestion
        (if (and (= fields (set (keys data))) (:text suggestion))
          (replace-suggestion! host ctx {})
          {:error :invalid})
        {:error :invalid}))
    (catch Exception e {:error (if (= :stale (:reason (ex-data e))) :stale :denied)})))

(defn sender-plan
  "Private input to the existing delivery writer. Resolve the original on
   every check. Only the mailbox owner may supply the one recipient."
  [{:keys [organization] :as host} actor {:keys [basis to] :as data}]
  (try
    (when (= #{:room :selection :basis :action :to} (set (keys data)))
      (let [{:keys [messages manifest audience suggestion]} (reply-context host actor data)
            {:keys [index text author at]} suggestion]
        (when (and (= actor (str (:owner audience))) (mail/reply-fields? to text))
          {:memory (get-in manifest [:source :memory])
           :target (assoc (nth messages index) :id (nth (:ids manifest) index) :thread (nth (:groups manifest) index))
           :reply {:version basis :state :review :text text :to to}
           :origin {:room (org/title @organization (:room audience)) :room-id (:room data)
                    :suggested-by author :suggested-at at}})))
    (catch Exception _ nil)))

(defn discuss!
  "Explicit desktop decision. Re-resolve the full selection, including
   freshness and reviewed audience, inside the room writer on every attempt."
  [{:keys [organization controlled-mail] :as host} actor request]
  (if-not controlled-mail
    {:error :denied}
    (try
      (ops/discuss-conversation! host actor request
        #(try
           (read-selection @organization controlled-mail (parse-uuid actor)
                           (assoc (dissoc request :command) :conversations? true) nil)
           true
           (catch Exception _ false)))
      (catch clojure.lang.ExceptionInfo e
        {:error (case (:reason (ex-data e)) :invalid :invalid :conflict :conflict :denied :denied :unavailable)}))))

(defn observations
  "Only explicit room paths, never the file rail. Recompute the bounded
   response at delivery, including cache hits and expiry without a DB write."
  [{:keys [organization controlled-mail]} actor {:keys [browsers heads]}]
  (when controlled-mail
    (let [db @organization
          person (parse-uuid actor)]
      (into {} (for [[pane request] (take 3 (when (map? browsers) browsers))
                     :when (and (string? pane) (map? request) (:conversations? request) (:room request))]
                 [pane (try (read-selection db controlled-mail person request (get heads pane))
                            (catch Exception _ {:error :denied}))])))))

(defn- room-page
  "Only the latest Conversations window requests a list. Its ordering is
   independent of native post positions. Check each path before projecting
   even a subject. Never expose provider IDs or the original mailbox."
  [db service delivery person {:keys [room selection] :as request}]
  (when (and (true? (:conversations request)) (string? room)
             (= (set (keys request)) (if (contains? request :selection)
                                       #{:room :conversations :selection} #{:room :conversations})))
    (let [approved @(:approvals service)
          read! (fn [path]
                  (try
                    (check (and (map? path) (= #{:memory :generation} (set (keys path)))))
                    (let [item (read-selection db service person (assoc path :room room :conversations? true) nil)]
                      (assoc item :selection path
                             :owner? (= person (get-in approved [(parse-uuid (:memory path)) :audience :owner]))))
                    (catch Exception _ nil)))]
      (if (contains? request :selection)
        (when-let [{:keys [owner?] :as item} (read! selection)]
          (let [{:keys [manifest suggestion]} (get approved (parse-uuid (:memory selection)))
                account (when owner? (get delivery [(str person) (get-in manifest [:source :memory])]))]
            (cond-> (select-keys item [:messages :owner? :valid-until])
              (org/can? db person :contribute [:room (parse-uuid room)]) (assoc :can-suggest? true)
              suggestion (assoc :suggestion suggestion)
              (mail/delivery-ready? account) (assoc :sender {:from (get-in account [:offer :address]) :via (:via account)
                                      :outcome (if (some-> account :busy deref) :sending (:outcome @(:state account)))}))))
        (let [items (->> approved
                         (filter (fn [[_ {:keys [audience]}]] (= room (str (:room audience)))))
                         (sort-by (comp :generation val) >)
                         (keep (fn [[id {:keys [generation]}]]
                                 (when-let [{:keys [messages valid-until selection]}
                                            (read! {:memory (str id) :generation generation})]
                                   (let [latest (apply max-key :date messages)]
                                     (assoc (select-keys latest [:subject :from :date])
                                            :count (count messages) :selection selection :valid-until valid-until)))))
                         (take 31) vec)]
          (when (seq items)
            {:rows (mapv #(dissoc % :valid-until) (take 30 items))
             :more? (> (count items) 30)
             :valid-until (apply min (map :valid-until items))}))))))

(defn- discussion-page
  "Resolve a thread's optional back link only for a current source reader.
   The thread itself carries no mailbox path or provider metadata."
  [db service person {:keys [room thread]}]
  (when (and (string? room) (string? thread))
    (some (fn [[id {:keys [audience generation]}]]
            (when (and (= room (str (:room audience)))
                       (= thread (str (conversation/discussion-root
                                       (conversation/discussion-key room (str id) generation)))))
              (let [path {:memory (str id) :generation generation}]
                (when-let [item (room-page db service nil person {:room room :conversations true :selection path})]
                  {:selection path :valid-until (:valid-until item)}))))
          @(:approvals service))))

(defn room-pages
  "Part of the response version. Recompute under the fence after encoding,
   including changes to an approval that do not write the organization."
  [{:keys [organization controlled-mail delivery]} actor {:keys [windows]}]
  (when (and controlled-mail (map? windows))
    (let [db @organization
          person (parse-uuid actor)]
      (into {} (for [[pane request] (take 3 windows)
                     :when (and (string? pane) (map? request))
                     :let [page (if (:thread request)
                                  (discussion-page db controlled-mail person request)
                                  (room-page db controlled-mail delivery person request))]
                     :when page]
                 [pane page])))))

(defn visible-pages [service pages]
  (when (seq pages)
    (let [remaining (- (apply min (map :valid-until (vals pages))) ((:now service)))]
      (when (pos? remaining)
        {:remaining-ms remaining
         :panes (update-vals pages #(dissoc % :valid-until))}))))
