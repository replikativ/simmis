(ns is.simm.desktop.operations
  "Every command of the desktop and MCP. The host holds the organization and
   the open rooms. Clients cannot select a tenant, wallet, interpreter, source
   or writer."
  (:require [is.simm.desktop.git-sync :as git-sync]
            [is.simm.desktop.git-server :as git-server]
            [is.simm.desktop.office :as office]
            [clojure.set :as set]
            [clojure.string :as str]
            [replikativ.logging :as log]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.credit :as credit]
            [is.simm.desktop.books :as books]
            [is.simm.desktop.automation :as automation]
            [is.simm.desktop.maintenance :as maintenance]
            [is.simm.desktop.period :as period]
            [is.simm.desktop.coverage :as coverage]
            [is.simm.desktop.rollup :as rollup]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.participant :as participant]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.models :as models]
            [is.simm.desktop.conversation :as conversation]
            [is.simm.desktop.collections :as collections]
            [is.simm.desktop.wiki :as wiki]
            [is.simm.desktop.comparison :as comparison]
            [is.simm.desktop.arrange :as arrange]
            [is.simm.desktop.block-editor :as block-editor]
            [is.simm.desktop.draft :as draft]
            [is.simm.desktop.notebook :as notebook]
            [dvergr.agent.run :as run]
            [dvergr.room.delivery :as delivery]
            [dvergr.scheduler.core :as scheduler]
            [dvergr.room.ownership :as own]
            [hasch.core :as hasch]
            [is.simm.desktop.directory :as directory]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.discovery :as discovery]
            [is.simm.desktop.memory-fs :as memory-fs]
            [is.simm.desktop.memory-tools :as memory-tools]
            [is.simm.desktop.memory-query :as memory-query]
            [dvergr.sandbox :as sandbox]
            [dvergr.agent.workspace :as ws]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.bootstrap :as bootstrap]
            [is.simm.desktop.search :as search]
            [is.simm.desktop.speaker :as speaker]
            [is.simm.desktop.steps :as steps]
            [is.simm.desktop.proposal :as proposal]
            [is.simm.memory :as memory]
            [is.simm.rooms.journal :as journal]))

(defn catalog [] contract/catalog)

(defn- room-model [s {:keys [route command]}]
  (assoc s :model-session command :room-route (when-not (= "off" route) route)))

(defn- fold [state {:keys [op command enabled text position] :as row}]
  (let [s (cond-> (assoc state :position position) command (assoc-in [:receipts command] row))]
    (case op
      (:ask-model :steer-model :guidance-taken :stop-model :model-result :model-published) (turn/fold state row)
      :refresh-workspace (assoc-in s [:roster (:agent row) :session] command)
      :set-room-model (cond-> (assoc (room-model s row) :model-version position)
                        (:program row) (automation/project (assoc row :action "wiki")))
      (:add-agent :set-agent) (if (:after-run row)
                                 (assoc s :pending-route row)
                                 (agents/change s row))
      :install-checklist (assoc s :guide-version position
                                :checklist {:command command :fields (str/split text #" ")})
      :wiki-skip (assoc-in s [:activities (:activation row) :plan :cursor] (:cursor row))
      (:set-monitor :monitor-tick :observation-result) (automation/project s row)
      :call-event (let [{:keys [call event at participant transcript]} row]
                    (case event
                      :joined (-> s (assoc :live-call call)
                                  (update-in [:calls call :start] #(or % at))
                                  (update-in [:calls call :participants] (fnil conj #{}) participant))
                      :captions (assoc-in s [:calls call :captioned?] true)
                      :finished (-> s (dissoc :live-call) (assoc-in [:calls call :end] at))
                      :transcript (assoc-in s [:calls call :transcript] transcript)))
      :set-call-default (assoc s :offer-captions? enabled :call-version position)
      :set-guide (assoc s :guide-enabled enabled :guide-version position)
      :wiki-note (-> s (draft/index-submission (:submission row))
                     (assoc-in [:wiki-notes (:message row)] (get-in row [:submission :id])))
      :propose-file (draft/index-submission s (:submission row))
      s)))

(def initial {:agent-version 0 :roster {} :guide-enabled true :guide-version 0 :position 0})

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- record! [{:keys [state notify!] :as host} actor {:keys [op command basis] :as cmd}]
  (let [s @state
        request (assoc cmd :actor actor)
        ;; Recheck the current attachment even on replay. Only a new
        ;; command needs to fork the file store and prepare a review.
        suggestion (when (= op :propose-file) ((:prepare-suggestion host) request))
        prior (get-in s [:receipts command])]
    (if prior
      (do (require! (= request (dissoc prior :position :evidence :program :identity :submission :after-run)) :conflict)
          (own/transact! (:conn host) (:ticket host) [])
          {:receipt prior})
      (do
        (case op
          :set-monitor nil
          :add-agent (require! (not (organization/handle? @(:organization host) (str/lower-case (:handle cmd)))) :conflict)
          :refresh-workspace
          (let [a (get-in s [:roster (:agent cmd)])
                w (some #(when (and (:workspace/default? %) (= (:workspace cmd) (str (:workspace/id %)))) %)
                        (ws/workspaces (:control host) (:actor a)))]
            (require! (and (:active a) (:models host)) :denied)
            (require! (and w (= basis (:position s))) :stale)
            (require! (not (or @(get-in host [:models :active]) (:endpoint @(:notebook host)))) :busy)
            (journal/acknowledge-duplicate! host)
            (ws/discard! w))
          :set-room-model
          (let [models (:models host)]
            (require! (and models (or (= "off" (:route cmd)) (some #{(:route cmd)} (:routes models)))) :denied)
            (require! (= basis (:model-version s 0)) :stale)
            (when-not (= "off" (:route cmd))
              (require! (turn/route-spec models (:route cmd)) :unavailable))
            (when (:agent cmd) (require! (nil? @(:active models)) :busy)))
          :set-agent (when-let [route (:route cmd)]
                       (require! (and (= "contextual" (:policy cmd))
                                      (or (#{"off" "inherit"} route)
                                          (some #{route} (get-in host [:models :routes])))) :denied)
                       (when-not (#{"off" "inherit"} route)
                         (require! (turn/route-spec (:models host) route) :unavailable)))
          (:wiki-note :propose-file) nil ; the caller rechecks the path before preparing a fork
          :install-checklist
          (let [fields (str/split (:text cmd) #" " -1)]
            (require! (= basis (:guide-version s)) :stale)
            (require! (and (<= 1 (count fields) 12) (apply distinct? fields)
                           (every? #(re-matches #"[a-z][a-z0-9-]{0,31}" %) fields)) :invalid))
          :set-call-default (require! (= basis (:call-version s 0)) :stale)
          :set-guide (require! (= basis (:guide-version s)) :stale))
        (let [row (case op
                    :set-room-model
                    (if (some request [:agent :coverage :monitor-basis])
                      (do
                        (require! (and (:agent request) (:coverage request) (:monitor-basis request)
                                       (not= "off" (:route request))) :invalid)
                        ;; Resolve inheritance against the new session before the
                        ;; single durable command publishes both authorizations.
                        (assoc request :program
                               (automation/configure (assoc host :state (atom (room-model s request)))
                                                     (assoc request :basis (:monitor-basis request) :action "wiki"))))
                      request)
                    :set-monitor (assoc request :program (automation/configure host request))
                    (:add-agent :set-agent)
                    (let [prepared (agents/prepare s request)
                          run (some-> host :models :active deref :run)]
                      (if (and run (= op :set-agent) (= (:agent cmd) (get-in s [:turns run :agent])))
                        (do (require! (and (:route cmd) (= "contextual" (:policy cmd))
                                           (= "contextual" (get-in s [:roster (:agent cmd) :policy]))
                                           (not-any? #(contains? cmd %) [:listen :compact :instructions :ask :answers :proposals])
                                           (nil? (:pending-route s))) :busy)
                            (assoc prepared :after-run run))
                        prepared))
                    :wiki-note (assoc request :submission ((:submit-note host) request (automation/wiki-note host (assoc request :room (:wiki-room host)))))
                    :propose-file (assoc request :submission (suggestion))
                    request)]
          (try {:receipt (journal/record! host fold row)}
               (finally (notify!))))))))

(defn- automations [{:keys [guide control] :as host}]
  (let [{:keys [plans outstanding]} (scheduler/activity control)]
    {:monitor (automation/view host) :guide (speaker/snapshot guide)
     :plans (mapv #(-> % (update :id str) (update :agent-id str)
                       (update :next-fire inst-ms) (update :last-run (fn [t] (some-> t inst-ms)))) plans)
     :outstanding (mapv #(-> % (update :id str) (update :schedule str) (update :agent-id str)
                             (update :definition str) (update :intended inst-ms)) outstanding)}))

(defn- assignment-view
  "One agent as a person of the room sees it. Its instructions are the owner's."
  [host s admin? {:keys [id persona] :as a}]
  (let [a (assoc (dissoc (agents/effective s a) :ask-by)
                 :ask (if (access/shared? host id) "room" "owner"))]
    (if admin?
      (assoc a :template (agents/template-prompts persona)
               :preferred (get-in host [:models :preferences persona]))
      (dissoc a :instructions))))

(defn- observe [{:keys [state people members source] :as host} args]
  (let [s @state]
    (cond-> (assoc (merge (conversation/window host args) (select-keys s [:checklist]))
                   :sharing (agents/sharing s) :guide-version (:guide-version s) :guide-enabled (:guide-enabled s)
                   :journal-position (:position s) :speaker speaker/label
                   :people people
                   :members members
                   :agent-version (:agent-version s) :manage-agents? (:admin? args)
                   :agents (into [{:name speaker/label :handle "@guide" :policy :addressed
                             :active (:guide-enabled s) :operations []}] (map (partial assignment-view host s (:admin? args)) (agents/visible s)))
                   :recent (->> (vals (:receipts s)) (remove #(#{:monitor-tick :observation-result} (:op %))) (sort-by :position)
                                (take-last 12) (mapv #(select-keys % [:op :position :actor :enabled :decision]))))
      (:admin? args) (assoc :automations (automations host))
      true (merge (when-let [view (turn/view host (:actor args))] {:models view}))
      (and (:admin? args) (:review args))
      (assoc :selected-review ((:workspace-review host) {:review (:review args)}))
      (and (:admin? args) (:execution args))
      (assoc :selected-execution (draft/projection (:file-conn host) (:actor args)
                                                   (:execution (notebook/lookup host (:actor args) (:execution args)))))
      (:admin? args) (assoc :executions (mapv (partial draft/projection (:file-conn host) (:actor args))
                                                (notebook/history host (:actor args))))
      (and source (:admin? args)) (assoc :source source))))

(def can? access/can?)

(defn- directory-view
  "What this person may reach. A room whose installation was interrupted is
   left out until it is recovered, so it cannot break a listing of the others."
  [{:keys [lookup] :as host} actor]
  (update (directory/view host actor) :visible #(filterv lookup %)))

(defn available-tools [host actor]
  ;; Everyone owns at least their private room, so every room command is of use
  ;; somewhere. Where exactly is decided on each call.
  (for [[op [description action props required]] (catalog)
        :when (and (can? host actor :signed-in)
                   (or (contract/room-ops op) (can? host actor action)))]
    {:name (str "simmis_" (name op)) :description description
     :inputSchema (contract/object props required)}))

(def ^:private managing
  "What only the owner of a room does there."
  #{:admin :decide :assess :manage-agents :manage-policy})

(defn actions
  "Command names a desktop may offer this person: everywhere, and additionally
   in rooms they own. A hint for the display. Every call is checked again."
  [host actor]
  (let [names (fn [wanted?] (into [] (for [[op [_ action]] (catalog) :when (wanted? action)] (str "simmis_" (name op)))))]
    {:actions (names #(and (not (managing %)) (or (not= :manage-people %) (can? host actor %))))
     :manage-actions (names managing)}))

(defn- room-host
  "The open room with its current people, or nil."
  [host id]
  (when-let [desk (and (string? id) ((:lookup host) id))]
    (access/describe desk)))

(defn directory-version [{:keys [organization]}] (organization/version @organization))

(defn- native [catalog room] (get-in catalog [:rooms room :native]))

(defn- call-event! [desk call event data]
  (journal/record! desk fold (merge {:op :call-event :call call :event event
                                     :at (System/currentTimeMillis)} data))
  ((:notify! desk)))

(defn call-presence!
  "The desktop owns expiring device leases. Only transitions enter the room journal."
  [host room actor event]
  (locking (:fence host)
    (when-let [desk (room-host host room)]
      (locking (:state desk)
        (let [s @(:state desk)
              live (:live-call s)]
          (case event
            :joined
            (when (can? desk actor :read)
              (let [id (or live (str (random-uuid)))
                    name (get (:people desk) actor)]
                (when-not live (conversation/start-call! desk id))
                (when-not (contains? (get-in s [:calls id :participants]) name)
                  (call-event! desk id :joined {:participant name}))
                id))
            :captions (when (and live (not (get-in s [:calls live :captioned?])))
                        (call-event! desk live :captions {}))
            :finished (when live (call-event! desk live :finished {}))))))))

(defn receive-meeting!
  "Trusted completed-conference delivery only. No desktop command can
   select the meeting author, destination, or provider event identity."
  [host conference-id {:keys [conference start parts]}]
  (locking (:fence host)
    (let [matches (for [[room _] ((:desks host))
                        :when (= conference (conference-id room))
                        :let [desk (room-host host room)]
                        :when (can? desk (:owner desk) :contribute)]
                    desk)]
      (require! (= 1 (count matches)) :denied)
      (let [desk (first matches)
            id (hasch/uuid [::meeting conference start])]
        (locking (:state desk)
          (require! (seq parts) :invalid)
          (let [at (.toEpochMilli (java.time.Instant/parse start))
                ;; Jigasi starts when captions are requested, often well after join.
                call (some (fn [[k {:keys [start end]}]]
                             (when (<= start at (or end Long/MAX_VALUE)) k))
                           (:calls @(:state desk)))
                posts (conversation/meeting! desk id parts call)
                first-id (get-in posts [0 :receipt :message])]
            (when (and call (not= first-id (get-in @(:state desk) [:calls call :transcript])))
              (call-event! desk call :transcript {:transcript first-id}))
            posts))))))

(declare review-index)

(defn- spent-in
  "One line of a person's bill. A room they left keeps its line, not its name."
  [db person {:keys [room] :as row}]
  (cond-> (update row :room str)
    (organization/can? db person :read [:room room]) (assoc :title (organization/title db room))))

(defn- settings [{:keys [organization template routes]} actor]
  ;; Never expose provider credentials, filesystem paths or, to people who are
  ;; not admins, anyone's address or status.
  (let [db @organization id (access/id actor)
        people (mapv #(update % :id str) (organization/people db id))]
    (cond-> {:personal (assoc (select-keys (some #(when (= actor (:id %)) %) people) [:id :name :handle])
                              :tokens (mapv #(update % :id str) (organization/tokens db id))
                              :credit (update (credit/statement db id) :rooms (partial mapv (partial spent-in db id))))
             :people (into [] (comp (filter #(let [id (access/id (:id %))] (and (organization/active? db id) (organization/joined? db id))))
                                    (map #(select-keys % [:id :name :handle]))) people)}
      (organization/room-model db) (assoc :room-model (organization/room-model db))
      true (assoc :catalog (models/catalog turn/routes (cond->> routes
                                                         (not (organization/can? db id :manage-people :organization))
                                                         (filter #{(organization/room-model db)}))))
      (organization/can? db id :manage-people :organization)
      (assoc :organization {:people people :credit (credit/overview db) :routes routes} :system {:template template}))))

(defn- describe [host actor]
  (let [view (directory-view host actor)
        reviews (review-index host actor (:visible view))
        pushed (git-server/listing host actor)
        addressed (partial mapv #(assoc % :git (git-server/address %)))
        with-books (fn [memories]
                     (mapv (fn [{:keys [id] :as memory}]
                             (let [title (some-> (:file-conn host) (apply [id]) books/title)]
                               (cond-> memory title (assoc :book title))))
                           memories))
        permissions (fn [{:keys [id] :as room}]
                      (let [desk (room-host host id) s @(:state desk) owner? (can? desk actor :admin)]
                        (assoc room
                               :offer-captions? (:offer-captions? s) :call-version (:call-version s 0)
                                               :members (mapv #(select-keys % [:actor :name :handle :role]) (:members desk))
                               :run-history? owner? :manage-room? owner?)))]
    (cond-> (-> (directory/describe view)
                (update :directory #(mapv (fn [room] (update (permissions room) :memories (comp addressed with-books))) %))
                (update :owned (comp addressed with-books))
                (assoc :settings (settings host actor)))
      (seq reviews) (assoc :workspace-reviews reviews)
      (seq pushed) (assoc :pushed-proposals pushed))))

(defn- briefing [host actor {:keys [offset] :or {offset 0}}]
  (let [rooms (->> (:visible (directory-view host actor)) sort (drop offset) (take 13))]
    (cond-> {:rows (->> (take 12 rooms)
                        (mapcat (fn [room]
                                  (let [desk (room-host host room)]
                                    (locking (:state desk)
                                      (require! (can? desk actor :read) :denied)
                                      (mapv #(assoc % :room room) (conversation/highlights desk actor))))))
                        (sort-by :time >) vec)}
      (> (count rooms) 12) (assoc :next (+ offset 12)))))

(defn- calendar-journal [host actor room {:keys [memory generation]} interval]
  (let [{:keys [catalog scope]} (directory-view host actor)]
    (require! (= memory (native catalog room)) :denied)
    (require! (= generation (:generation (memory/admit catalog scope room [memory :main] :read))) :stale)
    (period/journal-view ((:file-conn host) memory) room interval)))

(defn- find-visible [host actor cmd]
  (let [{:keys [catalog scope]} (directory-view host actor)]
    (search/page
     (describe host actor) cmd
     (fn [id messages? runs? terms by]
       (let [desk (room-host host id)]
         (locking (:state desk)
           (require! (can? desk actor :read) :denied)
           (cond-> (if messages? (conversation/search desk terms by) {})
             (and runs? (can? desk actor :admin)) (assoc :runs (:rows (turn/history desk {})))))))
     (fn [{:keys [room id generation]} terms]
       (let [basis (if room (memory/admit catalog scope room [id :main] :read)
                       {:generation directory/owned-generation})]
         (require! (and (= generation (:generation basis))
                        (or room (access/memory-can? host actor :manage id))) :denied)
         (files/search ((:file-conn host) id) terms nil))))))

(defn- document [host actor {:keys [room memory generation]}]
  (let [{:keys [catalog scope]} (directory-view host actor)
        basis (memory/admit catalog scope room [memory :main] :read)]
    (require! (= generation (:generation basis)) :stale)
    {:room room :memory memory :generation generation}))

(declare review-summary)

(defn- history-page
  "Room-scoped continuations are disposable navigation state. The caller
   rechecks the mount first. Resolve every review against current rights."
  [{:keys [history-pages] :as host} actor {:keys [room memory generation page]} conn]
  (let [desk (when room (room-host host room))
        scope [actor room memory generation]
        snapshot (atom @conn)
        latest (files/head snapshot)
        admin? (and desk (can? desk actor :admin))
        initial (fn []
                  {:scope scope :revision latest
                   :walk {:frontier (if (= latest "empty") [] [(parse-uuid latest)])}
                   :reviews (when admin? (get-in @(:state desk) [:memory-reviews memory]))})
        position (if page (some #(when (= page (first %)) (second %)) @history-pages) (initial))
        _ (require! (= scope (:scope position)) :stale)
        {:keys [revision walk reviews]} position
        remember! (fn [pos]
                    ;; Repeated desktop refreshes reuse the same slot. The
                    ;; original head fixes the order, even as main advances.
                    (let [id (str (hasch/uuid [::page scope revision (get-in pos [:walk :frontier])
                                               (first (:reviews pos))]))]
                      (swap! history-pages #(vec (take 64 (cons [id pos] (remove (comp #{id} first) %)))))
                      id))
        {:keys [history next]} (if (= revision "empty") {:history []} (files/history-window snapshot walk))
        forks (when admin?
                (locking (:state desk)
                  (into [] (comp (keep #(review-summary host desk actor room %)) (take 101)) reviews)))]
    (cond-> {:revision revision :latest latest :history history}
      (or page next (> (count forks) 100)) (assoc :page (remember! position))
      next (assoc :older-commits (remember! (assoc position :walk next)))
      (seq forks) (assoc :forks (vec (take 100 forks)))
      (> (count forks) 100)
      (assoc :more-forks? true
             :older-proposals (remember! (assoc position :reviews
                                               (drop-while #(not= % (:review (nth forks 100))) reviews)))))))

(defn- git-operation! [host actor {:keys [room memory generation path] :as cmd}]
  ;; Only the owner of a Memory exchanges it with a remote. A writable
  ;; attachment does not confer that, and private notes never leave.
  (let [authorize! (fn []
                     (let [{:keys [catalog scope]} (directory-view host actor)
                           private? (fn [[id {:keys [personal?]}]] (and personal? (= memory (native catalog id))))]
                       (require! (and (access/memory-can? host actor :manage memory)
                                      (not-any? private? (:rooms catalog))) :denied)
                       (if room
                         (let [_ (require! (= memory (native catalog room)) :denied)
                               grant (memory/admit catalog scope room [memory :main] :decide)]
                           (require! (= generation (:generation grant)) :stale)
                           (assoc grant :actor actor))
                         (do (require! (= generation directory/owned-generation) :stale)
                             {:actor actor :memory memory :generation generation}))))
        service (:git-sync host)]
    ;; Whether a remote is configured is nobody else's business.
    (authorize!)
    (if (= :git-status (:op cmd))
      {:git (git-sync/view service memory (authorize!) path)}
      (do (require! service :unavailable)
          (git-sync/submit! service (assoc cmd :actor actor)
                            {:lock (:fence host) :authorize! authorize!
                             :lookup (:file-conn host) :notify! (:notify! host)})))))

(defn- file-operation! [host actor {:keys [op room memory generation revision path command] :as cmd}]
  (let [{:keys [catalog scope]} (directory-view host actor)
        action (if (#{:file-history :files :wiki :knowledge :book-report :create-book} op) :read :decide)
        basis (if room
                (memory/admit catalog scope room [memory :main] action)
                (do (require! (access/memory-can? host actor :manage memory) :denied)
                    {:generation directory/owned-generation}))]
    (require! (= generation (:generation basis)) :stale)
    ;; It cannot be undone, so only the owner starts a book.
    (when (= op :create-book) (require! (access/memory-can? host actor :manage memory) :denied))
    (let [conn ((:file-conn host) memory)]
      (case op
        :evaluate
        (let [target (room-host host room)
              authorize! (fn []
                           (locking (:fence host)
                             (require! (and target (= memory (native catalog room))
                                            (can? target actor :admin)) :denied)))]
          (authorize!)
          (notebook/submit!
           (assoc target :wiki-query
                  (fn [query]
                    (locking (:fence host)
                      (authorize!)
                      (file-operation! host actor
                                       (merge query {:op :wiki :room room :memory memory
                                                     :generation generation :revision (:basis cmd)})))))
           actor cmd
           (fn []
             (require! (not (collections/managed? path)) :invalid)
             (require! (= (:basis cmd) (files/head conn)) :stale)
             (let [doc (files/document conn {:path path :revision (:basis cmd)})
                   unit (some #(when (= (:unit cmd) (:id %)) %) (:units doc))]
               (require! unit :invalid)
               (merge (select-keys cmd [:path :basis :memory :generation :unit])
                      (select-keys unit [:code :offset]))))
           authorize!))
        :file-history (history-page host actor cmd conn)
        :wiki (wiki/query conn cmd)
        :knowledge (files/knowledge conn cmd)
        :files (let [snapshot (atom @conn)
                     revision (if (or (:db-commit cmd) (:as-of cmd))
                                (:revision (files/publication snapshot cmd)) revision)
                     path (if-let [id (:locate cmd)]
                            (files/location snapshot revision id) path)
                     request (assoc cmd :path path :revision revision)]
                 (cond
                   (:download cmd) {:document (files/download snapshot request)}
                   (collections/managed? path) (collections/browse snapshot request)
                   (:compact cmd) {:document (files/compact-document snapshot request)}
                   :else (block-editor/browse snapshot request)))
        :file-receipt {:recorded (or (files/receipt conn actor command) (books/recorded? conn actor command))}
        :book-report (books/read-report conn (access/people host) cmd)
        (:create-book :post-entry :reverse-entry)
        (let [reply (books/command! conn actor cmd)]
          ((:notify! host))
          reply)
        (:edit-block :arrange-files :save-file :save-entity :install-crm :install-evidence :extend-crm :save-collection)
        (let [result (case op
                       :edit-block (block-editor/write! conn actor cmd)
                       :arrange-files (arrange/write! conn actor cmd)
                       :save-file (files/save! conn actor (dissoc cmd :op))
                       (collections/write! conn actor cmd))]
          ((:notify! host))
          result)))))

(defn- repl-source [{:keys [state models control read-source draft-config]} actor
                    {:keys [agent text command citation decision draft room]}]
  (when draft (require! (and agent citation (nil? decision)) :invalid))
  (when citation (require! (and agent (nil? decision)) :invalid))
  (when decision
    (let [turn (get-in @state [:turns command])]
      (require! (and (:published? turn) (= actor (:actor turn))
                     (= agent (:agent turn)) (= (:proposal turn) text)) :denied)
      (when (= :approved decision)
        (require! (= (:assignment-version turn) (:agent-version @state)) :stale))))
  (if agent
    (let [a (get-in @state [:roster agent])]
      (require! (and models (:active a)) :denied)
      (require! (nil? @(:active models)) :busy)
      (let [proof (when citation (:proof (read-source citation)))]
        (when-not (= :rejected decision)
          (participant/join! control (:listeners models) (:actor a)))
        (cond-> {:code text :agent agent :handle (:handle a)
                 :decision decision :endpoint (:actor a)}
          proof (assoc :input proof :citation citation)
          draft (assoc :room room :grants (draft/grants (draft-config {:agent agent :input proof}) agent)))))
    {:code text}))

(defn- run-family [control id]
  ;; A control room can also see evidence belonging to forks. Descend
  ;; only through same-room structural edges, never through causal links.
  (let [root (parse-uuid id)
        rows (run/runs control {:root-run-id root :limit 32})
        visible (filter #(= (:id control) (:run/room %)) rows)
        children (group-by :run/parent visible)]
    (letfn [(branch [parent seen]
              (into []
                    (keep (fn [{:run/keys [id actor status settlement-status]}]
                            (when-not (seen id)
                              {:run (str id) :actor (str actor) :status status
                               :settlement settlement-status :children (branch id (conj seen id))})))
                    (get children parent)))]
      {:root id :limited? (= 32 (count visible))
       :children (if (some #(= root (:run/id %)) visible) (branch root #{root}) [])})))

(def ^:private host-ops
  "Commands about no single room. Files and documents are authorized by the
   exact Memory path they name."
  (into contract/file-ops #{:document :rooms :briefing :search :preview-markdown}))

(defn- execute! [{:keys [state fence] :as host} actor op args]
  (locking (or state fence)
    (try
      (let [[_ action props required] (get (catalog) op)]
        (require! (and action (can? host actor (if (host-ops op) :signed-in
                                                   (if (= :signed-in action) :read action)))) :denied)
        (let [args (cond-> args
                     (#{:approved :rejected} (:decision args)) (update :decision name))]
          (require! (contract/valid? (contract/object props required) args) :invalid)
          (let [cmd (cond-> (assoc args :op op)
                      ;; The room is the context, not part of what it records.
                      (not (or (host-ops op) (#{:repl :adopt-draft :propose-file :import-transcript} op))) (dissoc :room)
                      (:decision args) (update :decision keyword))]
            (case op
              :rooms (describe host actor)
              :briefing (briefing host actor cmd)
              :calendar (let [interval (period/coordinates cmd)]
                          (require! (= (some? (:memory cmd)) (some? (:generation cmd))) :invalid)
                          (cond-> (conversation/calendar host interval (:after cmd))
                            (can? host actor :admin)
                            (assoc :planned (period/planned interval (:activities (automation/view host))))
                            (:memory cmd) (assoc :journal ((:calendar-journal host) cmd interval))))
              :search (find-visible host actor cmd)
              :preview-markdown (files/preview (:path cmd) (:text cmd))
              (:git-status :git-sync) (git-operation! host actor cmd)
              (:file-history :evaluate :files :wiki :knowledge :edit-block :arrange-files :save-file :file-receipt :install-crm :install-evidence :extend-crm :save-entity :save-collection
                             :book-report :create-book :post-entry :reverse-entry) (file-operation! host actor cmd)
              :execution (let [result (notebook/lookup host actor (:command cmd))
                               row (draft/projection (:file-conn host) actor (:execution result))]
                           (if (:adoption cmd)
                             {:recorded (boolean (:adopted row))}
                             (cond-> result row (assoc :execution row))))
              :adopt-draft
              (let [{:keys [agent input grants draft] :as execution}
                    (:execution (notebook/lookup host actor (:command cmd)))
                    _ (require! (and (= :complete (:status execution)) draft grants
                                     (= (:room cmd) (:room execution))) :denied)
                    config ((:draft-config host) execution)]
                (require! (= grants (draft/grants config agent)) :stale)
                (let [ack (draft/adopt! ((:lookup config) (:memory input)) actor execution)]
                  ((:notify! host))
                  ack))
              :repl (notebook/submit! host actor cmd #(repl-source host actor cmd)
                                      #(require! (can? host actor :admin) :denied))
              :program (merge (select-keys @state [:guide-enabled :guide-version :checklist])
                              {:name speaker/label :source speaker/source :operations []})
              :source (let [{:keys [source native-id file-conn]} host]
                        (require! (and source native-id file-conn) :denied)
                        (if (:path cmd)
                          (do (require! (:revision cmd) :invalid)
                              (bootstrap/source (file-conn native-id) source (:revision cmd) (:path cmd)))
                          (:source host)))
              :document (document host actor cmd)
              :agent-memories ((:discover host) (:agent cmd))
              :model-context (turn/preview host actor cmd)
              (:workspace-review :decide-workspace) ((:workspace-review host) cmd)
              :model-run (if-let [entry (turn/receipt host (:run cmd))]
                           (cond-> {:run entry}
                             (:family cmd) (assoc :family (run-family (:control host) (:run cmd))))
                           {:error :missing})
              :run-step (if-let [step (steps/detail host actor cmd)] {:step step} {:error :missing})
              (:ask-model :steer-model :stop-model)
              (do (require! (nil? (conversation/message (:control host) (:command cmd))) :conflict)
                  (turn/command! host actor cmd))
              :message-history (conversation/history host cmd)
              :wiki-history (coverage/page @(:state host) (:node cmd))
              :run-history (turn/history host cmd)
              :workspace (if (:compact cmd)
                           (do (require! (and (:anchor cmd) (not (:thread cmd))) :invalid)
                               (select-keys (conversation/window host (assoc cmd :actor actor :limit 1)) [:chat]))
                           (observe host (assoc cmd :actor actor :admin? (can? host actor :admin))))
              (:receipt :recover)
              (let [prior (get-in @state [:receipts (:command cmd)])
                    post (when-not prior (conversation/message (:control host) (:command cmd)))
                    mine? (cond prior (= actor (:actor prior))
                                post (= (keyword actor) (:from post)))]
                (when (and mine? post (= op :recover))
                  (conversation/post! host actor
                                      (cond-> {:command (:command cmd) :text (:content post)}
                                        (:in-reply-to post) (assoc :reply (str (:in-reply-to post))))))
                {:recorded (boolean mine?)})
              :import-transcript
              (do (require! (not (contains? (:receipts @state) (:command cmd))) :conflict)
                  (conversation/import-transcript! host actor cmd))
              :post (do (require! (not (contains? (:receipts @state) (:command cmd))) :conflict)
                        (if-let [review (:review cmd)]
                          (do
                            (require! (and (can? host actor :admin) (not (:reply cmd)) (not (:share cmd))) :denied)
                            (let [row ((:workspace-review host) {:review review :op ::summary})]
                              (conversation/comment! host actor (:command cmd) row (:text cmd))))
                          (conversation/post! host actor cmd)))
              (:refresh-workspace :set-room-model :add-agent :set-agent :set-monitor :set-call-default :set-guide :install-checklist :wiki-note :propose-file)
              (do (when (and (= op :set-agent) (:models host) (not (get-in @state [:receipts (:command cmd)])))
                    (require! (nil? (:endpoint @(:notebook host))) :busy))
                  (require! (nil? (conversation/message (:control host) (:command cmd))) :conflict)
                  (let [result (record! host actor cmd)]
                    (when (or (= op :set-monitor) (and (= op :set-room-model) (:agent cmd)))
                      (automation/supervise! host fold))
                    (when (= op :set-agent) (turn/retire! host (:agent cmd)))
                    (if (#{:wiki-note :propose-file} op)
                      {:receipt {:command (:command cmd) :review (get-in result [:receipt :submission :id])}}
                      result)))))))
      (catch Exception e {:error (or (:reason (ex-data e)) :unavailable)}))))

(defn- cited-file [host actor room destination uri]
  ;; Local operator delegation may select an attached file. Provider
  ;; disclosure still requires the room's own native Memory.
  (locking (:fence host)
    (let [[_ memory gen revision encoded]
          (re-matches #"simmis:memory/([a-z0-9-]{1,64})/([0-9]+)/([0-9a-f-]{36})/([^\s]+)" uri)
          {:keys [catalog scope]} (directory-view host actor)]
      (require! (and memory
                     (or (= :repl destination) (= memory (native catalog room)))
                     (can? (room-host host room) actor :admin)) :denied)
      (let [basis (memory/admit catalog scope room [memory :main] :read)
            path (java.net.URLDecoder/decode encoded "UTF-8")]
        (require! (= gen (str (:generation basis))) :stale)
        (let [text (:text (files/document ((:file-conn host) memory) {:path path :revision revision}))]
          (require! (and (string? text) (<= (count text) 12000)) :limit)
          {:text text :proof {:path path :revision revision :generation (:generation basis)
                              :memory memory :digest (str (hasch/uuid text))}})))))

(defn- delegation
  "The directory and scope of agent in room for a Run that actor started: the
   rights the room's owner and the actor both hold, limited to read and
   propose. An agent works for whoever owns the room now, so handing over a
   room hands over its agents. Call under the host lock."
  [host actor room agent]
  (let [desk (room-host host room)
        {:keys [roster agent-version]} (some-> desk :state deref)
        owner (:owner desk)
        assignment (some-> (get roster agent) (assoc :owner owner))
        views (into {} (map (fn [a] [a (directory-view host a)])) (distinct [owner actor]))]
    (require! assignment :denied)
    {:catalog (:catalog (views owner))
     :scope (discovery/scope room assignment agent-version (update-vals views :scope))}))

(defn- agent-scope
  "The `delegation` of a Run that actor may start now."
  [host actor room agent]
  (require! (access/asks? (room-host host room) actor agent) :denied)
  (delegation host actor room agent))

(defn- agent-catalog
  "The attached Memories agent can find in room when actor starts its Run."
  [host actor room agent]
  (locking (:fence host)
    (let [{:keys [catalog scope]} (agent-scope host actor room agent)]
      (discovery/catalog catalog scope room
                         (fn [memory] (some-> (:file-conn host) (apply [memory]) discovery/summary))))))

(defn- room-of [host control-id]
  ;; The room whose Dvergr control room this is, among those the host serves.
  (some (fn [[id desk]] (when (= control-id (:id (:control desk))) id)) ((:desks host))))

(defn- memory-read [conn op {:keys [path folder search revision after_path identity] :as input}]
  (case op
    (:query-description :query-view) (memory-query/published conn op input)
    :wiki (if (:kind input)
            (wiki/preview conn input)
            (wiki/query conn (assoc input :as-type (:as_type input) :after-path after_path)))
    :files (if path
             (do (require! (nil? (or folder search after_path)) :invalid)
                 (select-keys (files/document conn {:path path :revision revision}) [:path :revision :text :links]))
             (files/listing (files/tree conn revision) {:folder folder :search search :after-path after_path}))
    :knowledge (do (require! (nil? (or folder search after_path)) :invalid)
                   (files/knowledge conn (select-keys input [:path :identity :alias :revision :query])))))

(defn- run-principals
  "Who a live Run of host's rooms acts for: the room, the `:run` of the assignment, the
   assignment (its actor is that Run's actor) and the initiator (its trigger's sender).
   For a Run that another one hired, these are the assignment's at the top of the chain,
   and `:access` is what was handed down to it (`dvergr.agent.run/on-behalf-of`), else
   `:all`. Nil when a Run of the chain is not live or none is an assignment's. Call under
   the host lock."
  [host control-id run-id]
  (when-let [room (room-of host control-id)]
    (let [desk (room-host host room)
          control (:control desk)
          {row :run access :access} (run/on-behalf-of control run-id)
          trigger (some->> (:run/trigger row) (speaker/lookup-message control))
          initiator (some-> (:from trigger) name)
          actor (:run/actor row)
          agent (some (fn [[id a]] (when (= actor (:actor a)) id)) (:roster @(:state desk)))]
      (when (and agent initiator)
        {:room room :run (:run/id row) :access access :agent agent :initiator initiator :actor actor}))))

(defn- handed-over
  "`grants` of a Run that was handed `access`: only the Memories named there, to read, and
   to propose changes to where it has a fork of its own."
  [grants room access]
  (into {} (for [[path mode] access
                 :let [[_ id] (re-matches #"/memories/([^/]+)" path)
                       target [room [id :main]]
                       grant (get grants target)]
                 :when grant]
             [target (update grant :rights set/intersection (if (= :fork mode) #{:read :propose} #{:read}))])))

(defn- run-scope
  "The catalog and scope a live Run reads Memories under, or :denied."
  [host control-id run-id]
  (let [{:keys [room agent initiator] :as p} (run-principals host control-id run-id)]
    (require! p :denied)
    (let [desk (room-host host room)
          state @(:state desk)
          turn (get-in state [:turns (str (:run p))])
          hired? (not= :all (:access p))
          scope (cond-> (assoc (agent-scope host initiator room agent) :room room :actor (:actor p) :turn turn :hired? hired?)
                  hired? (update-in [:scope :grants] handed-over room (:access p)))]
      (if-let [id (get-in turn [:maintenance :memory])]
        (do
          (require! (and (= :enabled (get-in state [:activities (:activation turn) :plan :state]))
                         (= id (native (:catalog scope) room))) :denied)
          (let [target [id :main]
                admission (memory/admit (:catalog scope) (:scope scope) room target :propose)
                pinned (first (get-in turn [:memory-authority :memories]))]
            (require! (and (= (:generation pinned) (:generation admission))
                           (= (:grant pinned) (select-keys admission [:epoch :revision]))) :stale)
            (update-in scope [:scope :grants] select-keys [[room target]])))
        scope))))

(defn- memory-reader
  "Authorize one Memory tool call from its Dvergr tool context: the live Run
   must belong to an active assignment's actor in one of this host's rooms.
   Its trigger's sender is the initiator. The assignment reads only what its
   owner and the initiator both may, under the room's attachments."
  [host]
  (fn [{:keys [control-room actor run-id] run ::memory-tools/run}]
    (let [control-id (or (:room-id run) (:id control-room))
          run-id (or (:run-id run) run-id)]
      (when-let [room (room-of host control-id)]
        (locking (:fence host)
          (let [{owner :actor turn :turn hired? :hired?} (run-scope host control-id run-id)]
            (if run
              ;; SCI has no tool-call actor. Bind it to the active desktop
              ;; assignment. Maintenance has its own narrower tool policy.
              (require! (and (= :running (:status turn)) (= owner (:endpoint turn))
                             (not (:maintenance turn))) :denied)
              ;; a hired Run was let in by its hirer, under a name of its own
              (require! (or hired? (= owner actor)) :denied)))
          (fn [op {:keys [memory] :as input}]
            (if (= :room-db op)
              ;; Only the SCI path above supplies a Run. It has already
              ;; checked the live assignment, initiator and execution policy.
              (let [desk (room-host host room)]
                (require! run :denied)
                (locking (:fence host)
                  (let [{:keys [initiator access]} (run-principals host control-id run-id)]
                    (require! (and initiator (= :all access) (or (can? desk initiator :admin) (steps/open-to? desk initiator))) :denied)))
                @(:conn desk))
              (let [[grant basis]
                    (locking (:fence host)
                      (let [{:keys [catalog scope room turn]} (run-scope host control-id run-id)
                            basis (get-in turn [:maintenance :basis])]
                        (require! (or (nil? basis) (nil? (:revision input)) (= basis (:revision input))) :stale)
                        [(if (= op :query-view)
                           (memory/recheck! catalog scope (:grant input))
                           (memory/admit catalog scope room [memory :main] :read))
                         basis]))]
                (if (= op :book-report)
                  (do (require! (contract/valid? (contract/object (assoc contract/book-fields :memory contract/text-field) [:memory]) input) :invalid)
                      (books/read-report ((:file-conn host) memory) (access/people host) input))
                  (memory-read ((:file-conn host) memory) op
                               (cond-> (assoc input :generation (:generation grant))
                                 (= op :query-description) (assoc :grant grant)
                                 basis (assoc :revision basis))))))))))))

(defn- memory-access
  "What a Run of host's rooms mounts at /memories (`memory-fs/provider`):
   the Memories its assignment may read for its initiator, and the check
   each operation makes against the live Run (`memory-fs/admit`)."
  [host]
  {:memories
   (fn [{:keys [run-id room-id]}]
     (when (room-of host room-id)
       (locking (:fence host)
         (when (run-principals host room-id run-id)
           (let [{:keys [catalog scope room]} (run-scope host room-id run-id)]
             (mapv (fn [{[id] :target}]
                     {:id id :native? (= id (native catalog room))})
                   (memory/paths catalog scope {:room room})))))))
   :allowed?
   (fn [{:keys [run-id room-id]} id action]
     (boolean
      (when (room-of host room-id)
        (locking (:fence host)
          (try
            (let [{:keys [catalog scope room]} (run-scope host room-id run-id)]
              (memory/admit catalog scope room [id :main] action)
              true)
            (catch clojure.lang.ExceptionInfo _ false))))))})

(defn with-memory-tools
  "Serve f while the agents of host's rooms can read Memories: through the
   Memory read tools, and as files under /memories in their Runs."
  [host f]
  (memory-tools/register!)
  (sandbox/register-ns-injector! memory-query/inject!)
  (let [token (memory-tools/bind! (memory-reader host))]
    (try (memory-fs/serve (memory-access host) f)
         (finally (memory-tools/unbind! token)))))

(defn- agent-workspace
  "The assignment’s default workspace or a fresh one for maintenance, with the
   room's Memories registered first so that it can mount them. Adoption from
   it is refused until proposals are reviewed."
  [host room endpoint fresh?]
  (let [desk (room-host host room)
        control (:control desk)
        memories (locking (:fence host)
                   (let [{:keys [catalog scope]} (directory-view host (:owner desk))]
                     (mapv (comp first :target) (memory/paths catalog scope {:room room}))))]
    (memory-fs/attach! control (:file-conn host) memories
                       (fn [id]
                         {:room room :target [id :main] :fence (:fence host)
                          :current (fn [_] (throw (ex-info "Adoption from a workspace is not open" {:reason :denied})))
                          :decision (constantly nil)}))
    ((if fresh? ws/open! ws/default!) control endpoint)))

(defn- draft-config [host desk actor room {:keys [agent input]}]
  ;; One execution delegates only the selected note. Bind both admission
  ;; and later use to the same assignment version and attachment.
  (let [target [(:memory input) :main]
        current (fn [principal]
                  (locking (:fence host)
                    (let [{:keys [catalog scope]} (directory-view host actor)
                          {:keys [roster agent-version]} @(:state desk)
                          assignment (roster agent)]
                      (require! (and (= agent principal) (:active assignment)
                                     (can? desk actor :admin)) :denied)
                      (let [basis (memory/admit catalog scope room target :decide)]
                        (require! (= (:generation input) (:generation basis)) :stale)
                        {:catalog catalog
                         :scope {:organization (:organization basis) :actor principal
                                 :grants {[room target] {:rights #{:read :propose}
                                                        :epoch (:epoch basis)
                                                        :revision [actor (:revision basis) agent-version]}}}}))))]
    {:lookup (:file-conn host) :fence (:fence host) :room room :target target :current current}))

(defn- workspace-review
  "Read and decide under the same directory and desk locks as admission.
   The client can name a cut, never supply its bytes, payer or reviewer."
  [host desk actor room {:keys [op run command decision review onto document]}]
  (let [state @(:state desk)
        key (or review run)
        _ (require! key :invalid)
        proposal-id (if (get-in state [:review-cuts key]) key
                       (or (get-in state [:receipts key :submission :id])
                           (first (get-in state [:turns key :reviews]))))
        {:keys [access id cut notes author] :as workspace-proposal} (get-in state [:review-cuts proposal-id])
        _ (require! (or (nil? run) (= run (:run cut))) :conflict)
        run (:run cut)
        {:keys [agent] :as turn} (get-in state [:turns run])
        memory (:id access)
        target [memory :main]
        _ (require! (and id (can? desk actor :admin) (or author (= :completed (:status turn)))) :denied)
        {:keys [scope catalog]} (if author (directory-view host author)
                                    ;; Admitted under the rights of whoever asked for it.
                                    (delegation host (:actor turn) room agent))
        grant (memory/admit catalog scope room target :propose)
        _ (require! (and (= (:generation access) (:generation grant))
                         (= (:grant access) (select-keys grant [:epoch :revision]))) :stale)
        human (directory-view host actor)
        ;; A proposal-only mount cannot publish. The reviewer needs their own
        ;; authority to decide about this Memory.
        _ (require! (access/memory-can? host actor :decide memory) :denied)
        conn ((:file-conn host) memory)
        prior (files/review-decision conn actor id cut)
        lineage (proposal/lineage state workspace-proposal)
        parent (:parent-review lineage)
        parent-state (when parent
                       (cond
                         (get-in state [:successor parent]) :superseded
                         :else (or (files/review-decision conn actor parent (get-in state [:review-cuts parent :cut])) :pending)))]
    (when (or command decision) (require! (and decision (= id command)) :conflict))
    (cond
      document
      (let [{:keys [path side]} document
            note (some #(when (= path (:path %)) %) notes)
            source (get note (case side "before" :before "after" :after nil))]
        (require! (and (= op :workspace-review) (not command) source (office/office? path)) :invalid)
        (memory/admit (:catalog human) (:scope human) room target :read)
        (memory/admit catalog scope room target :read)
        (let [raw (office/load! (files/archive-store (:file-conn host)) source)]
          {:document {:path path :revision id :side side
                      :base64 (.encodeToString (java.util.Base64/getEncoder) ^bytes raw)}}))

      (= op :decide-workspace)
      (do
        (if prior
          (require! (= prior decision) :conflict)
          (do
            (require! (not (:superseded? lineage)) :stale)
            (require! (not= id (some-> desk :models :active deref :run
                                       (#(get-in state [:turns % :review])))) :busy)
            (when (and parent (= decision :approved))
              (require! (= :approved parent-state) :stale))
            (journal/acknowledge-duplicate! desk)
            (case decision
              :approved (draft/publish-workspace! conn actor (assoc workspace-proposal :lookup (:file-conn host)) onto)
              :rejected (files/reject-adoption! conn actor id cut))))
        ((:notify! desk))
        {:receipt {:command id :run run :decision decision}})
      command {:recorded (= prior decision)}
      :else
      (let [review (cond-> (merge lineage {:id id :run run :memory memory :basis (:basis cut) :revision (:revision cut)
                            :adopted-revision (when (= prior :approved) (files/adoption-revision conn actor id cut))
                            :generation (:generation access)
                            :notes notes :decision prior :parent-state parent-state
                             :stale? (and (nil? prior) (not= (:basis cut) (files/head conn)))})
                     (and (not= op ::summary) (speaker/lookup-message (:control desk) (proposal/thread-id workspace-proposal)))
                     (assoc :thread (str (proposal/thread-id workspace-proposal)))
                     (and turn (not author)) (assoc :agent (:agent turn) :trigger (:trigger turn) :workspace (:workspace turn))
                     (and (:published? turn) (not author)) (assoc :response (:response turn)))]
        (if (= op ::summary)
          review
          (let [_ (memory/admit (:catalog human) (:scope human) room target :read)
                _ (memory/admit catalog scope room target :read)
                busy? (or (some-> desk :models :active deref) (:endpoint @(:notebook desk)))
                live (when-not (or author busy?)
                       (memory-fs/review-snapshot (:control desk) (:endpoint turn) (:workspace cut) memory))]
            (let [snapshot (atom @conn)
                  main (draft/comparison snapshot notes)
                  source (memoize (partial files/source snapshot))]
              (assoc review
                     :evaluations
                     (into [] (keep (fn [{:keys [data] report-id :id}]
                                      (when (= id (:review data))
                                        {:report report-id :total (:total data)
                                         :passed (get-in data [:right :passed])})))
                           (:comparisons desk))
                     :discussion
                     (when-let [thread (:thread review)]
                       (mapv #(select-keys % [:id :author :text :time])
                             (:chat (conversation/window desk {:thread thread :actor actor :limit 6}))))
                     :wiki-impact (:wiki-impact workspace-proposal)
                     :comparisons (mapv (fn [note]
                                          (if (office/office? (:path note))
                                            (office/review (files/archive-store (:file-conn host)) note)
                                            (comparison/review-file source (assoc main :basis (:basis cut)) note)))
                                        notes)
                     :main main
                     :live (cond busy? {:status :busy}
                                 live (assoc (draft/comparison live notes) :status :open)
                                 :else {:status :closed})))))))))

(defn- review-summary [host desk actor room key]
  ;; The caller holds the room lock and has checked admin access. Revocation
  ;; hides a link without suppressing unrelated history or the commit itself.
  (when-let [submission (get-in @(:state desk) [:review-cuts key])]
    (try
      (let [review (workspace-review host desk actor room {:op ::summary :review key})
            turn (if-let [author (:author submission)]
                   {:handle (get (:people desk) author "Contributor") :started (:started submission)}
                   (get-in @(:state desk) [:turns (:run review)]))]
        (merge (select-keys review [:run :workspace :memory :generation :decision :stale? :revision :basis :adopted-revision
                                    :trigger :response :previous :proposal :parent-review :parent-state :latest :superseded?])
               (select-keys turn [:handle :started])
               (when (:discussion-root submission)
                 (let [s @(:state desk)
                       original (get-in s [:review-cuts (proposal/root submission) :cut :run])]
                   {:introduced-by (get-in s [:turns original :response])}))
               {:room room :review key :discussion-id (str (proposal/thread-id review)) :paths (mapv :path (:notes review))}))
      (catch clojure.lang.ExceptionInfo e
        (when-not (:reason (ex-data e)) (throw e))))))

(defn- review-index
  "Journal replay indexes only proposal Runs. Reuse the detail authorization
   and durable decision, keeping file contents out of directory snapshots."
  [host actor rooms]
  (let [rows (for [room rooms
                   :let [desk (room-host host room)]
                   :when (can? desk actor :admin)
                   key (vals (:review-head @(:state desk)))
                   :let [summary (locking (:state desk) (review-summary host desk actor room key))]
                   :when summary]
               summary)
        ordered (sort-by (juxt (comp - :started) :run) rows)]
    (into (filterv (complement :decision) ordered)
          (take 24 (filter :decision ordered)))))

(defn- approved-summary [host desk actor room item]
  (let [s @(:state desk)
        turn (get-in s [:turns (:last-run item)])
        key (first (:reviews turn))
        review (when key (review-summary host desk actor room key))]
    (when (and (= :approved (:decision review))
               (= (:memory review) (get-in turn [:maintenance :memory])))
      (rollup/excerpt item (get-in s [:review-cuts key :notes])
                      (first (get-in turn [:maintenance :journal]))))))

(defn- link-history
  "Follow just this page's durable keys, independently of the directory's
   recent decisions. A Memory reader need not be a reviewer of the room."
  [host actor op args result]
  (let [room (:room args)
        desk (room-host host room)]
    (if (or (:error result) (nil? desk) (not (can? desk actor :admin))
            (and (= op :file-history) (nil? (:room args))))
      result
      (locking (:state desk)
        (let [summary (memoize #(review-summary host desk actor room %))
              changes (fn [row]
                        (if (= op :file-history)
                          (let [conn ((:file-conn host) (:memory args))
                                link (some-> (files/publishing-review conn (:revision row)) summary)]
                            (when (and (= (:memory args) (:memory link))
                                       (= (:revision row) (:adopted-revision link)))
                              [link]))
                          (let [run (or (:run row) (get-in row [:model-run :run]))]
                            (keep summary (get-in @(:state desk) [:turns run :reviews])))))
              visible-run (fn [row]
                            ;; Receipt IDs must obey the same current access as the
                            ;; change links, including after an attachment is revoked.
                            (if (:reviews row)
                              (let [refs (into [] (keep summary) (:reviews row))]
                                (cond-> (dissoc row :reviews :workspace-review?)
                                  (seq refs) (assoc :reviews (mapv :review refs) :workspace-review? true)))
                              row))
              enrich (fn [row]
                       (let [refs (seq (changes row))
                             author (when (= op :file-history) (get (:people desk) (:author row)))]
                         (cond-> row
                           (and (= op :wiki-history) (:node row))
                           (assoc :summary (approved-summary host desk actor room row))
                           author (assoc :author-name author)
                           refs (assoc :changes (vec refs)))))]
          (case op
            :workspace (let [s @(:state desk)
                             root (get-in s [:review-thread (:thread result)])
                             head (when root (summary (get-in s [:review-head root])))]
                         (cond-> result
                           (:models result) (update-in [:models :runs] #(mapv visible-run %))
                           head (assoc :thread-review head)))
            :model-run (update result :run (comp enrich visible-run))
            :file-history (update result :history #(mapv enrich %))
            (update result :rows #(mapv enrich %))))))))

(defn- wiki-destination [host actor room]
  (let [{:keys [catalog scope]} (directory-view host actor)
        id (native catalog room)]
    (require! (and id (not (get-in catalog [:rooms room :personal?]))) :denied)
    (assoc (select-keys (memory/admit catalog scope room [id :main] :propose)
                        [:generation :epoch :revision]) :memory id)))

(defn- busy? [desk]
  (boolean (or (some-> desk :models :active deref) (:endpoint @(:notebook desk))
               (seq (ws/workspaces (:control desk))))))

(def ^:private invitation-days 7)

(defn invitation
  "What the organization keeps of a one-time token."
  [token]
  {:secret-hash (organization/digest token)
   :until (java.util.Date. (+ (System/currentTimeMillis) (* invitation-days 86400000)))})

(defn- access-token [token days]
  {:secret-hash (organization/digest token)
   :until (java.util.Date. (+ (System/currentTimeMillis) (* (or days 90) 86400000)))})

(defn open-room! [{:keys [organization open!]} id]
  (when-let [room (some #(when (= id (:id %)) %) (organization/rooms @organization))]
    (open! (-> room (update :id str) (update :memory str) (update :owner str)))))

(defn- narrows?
  "Whether a change to an attachment only takes rights away. That never waits
   for an agent: each of its operations checks the attachment again."
  [{:keys [organization]} {:keys [mode destination memory permission]}]
  (or (= "detach" mode)
      (let [order {:read 0 :propose 1 :write 2}
            now (organization/attached-level @organization (access/id destination) (access/id memory))]
        (boolean (and now (<= (order (directory/levels (or permission "read"))) (order now)))))))

(defn- organize!
  "Change people, rooms or Memories. The organization authorizes and records
   the command. Opening a room takes a while, so do that after leaving the
   fence. Nobody sees the room before it is open."
  [{:keys [organization fence notify!] :as host} actor op args]
  (try
    (let [[_ action props required] (get (catalog) op)
          {:keys [id token]}
          (locking fence
            (require! (can? host actor action) :denied)
            (require! (contract/valid? (contract/object props required) args) :invalid)
            (require! (or (not= op :set-default-model) (some #{(:route args)} (cons "off" (:routes host)))) :invalid)
            (require! (or (not= op :transfer) (not= (some? (:room args)) (some? (:memory args)))) :invalid)
            (let [cmd (assoc args :op op)
                  known? (organization/receipt? @organization (access/id (:command args)))
                  token (when (and (#{:add-person :invite :create-token} op) (not known?)) (organization/secret))]
              ;; A fork keeps its interpreter and mounts. Finish or refresh it
              ;; before giving the room more to reach.
              (when (and (= op :link-memory) (not= "default" (:mode args)) (not known?) (not (narrows? host args)))
                (when-let [desk ((:lookup host) (:destination args))]
                  (require! (not (and (can? desk actor :read) (busy? desk))) :busy)))
              (let [id (organization/change! organization (access/id actor)
                         (cond-> (directory/request cmd)
                           (and token (= :create-token op)) (merge (access-token token (:days args)))
                           (and token (not= :create-token op)) (assoc :invite (invitation token))))]
                (when (#{:set-status :remove-member :transfer} op)
                  (run! turn/stop-unentitled! (vals ((:desks host)))))
                {:id id :token token})))]
      (try
        (case op
          :create-room (open-room! host id)
          :add-person (open-room! host (organization/home @organization id))
          nil)
        (finally (notify!)))
      (cond-> {:receipt (assoc args :op op :actor actor :id (str id))}
        token (assoc (if (= :create-token op) :token :invitation) token)))
    (catch Exception e {:error (or (organization/reason e) :unavailable)})))

(defn- recover!
  "Whether this person's organization command took effect. Recovery also opens
   the room it created if that was interrupted."
  [{:keys [organization fence notify!] :as host} actor op {:keys [command]}]
  (try
    (let [{:keys [op-name result mine?]}
          (locking fence
            (let [{:keys [by] :as row} (organization/receipt? @organization (access/id command))]
              (assoc row :mine? (and (some? by) (= actor (str by))))))]
      (when (and mine? (= op :recover) (= op-name :create-room) (not ((:lookup host) (str result))))
        (open-room! host result)
        (notify!))
      {:recorded mine?})
    (catch Exception _ {:error :unavailable})))

(defn- invoke-room! [host actor op args]
  ;; The fence orders every admission with changes to the organization. The
  ;; selected room owns its journal, receipts, policy and Dvergr message log.
  (locking (:fence host)
    (let [path-op? (or (contract/file-ops op) (= :document op))
          target (if (host-ops op) host (room-host host (:room args)))]
      (cond
        (or (nil? target) (and (contains? args :room) (not (contract/room-ops op)))) {:error :denied}
        :else
        (let [room (:room args)
              wiki-grant (partial wiki-destination host actor room)
              context (cond-> target
                        (= op :calendar) (assoc :calendar-journal (partial calendar-journal host actor room))
                        (#{:set-room-model :set-monitor :wiki-note :ask-model :model-context} op) (assoc :wiki-grant wiki-grant :wiki-room room)
                        (= :wiki-note op)
                        (assoc :submit-note
                               (fn [{:keys [command message]} text]
                                 (let [{:keys [memory] :as grant} (wiki-grant)]
                                   (draft/propose-note! ((:file-conn host) memory) actor grant
                                                        command memory message text))))
                        (= op :propose-file)
                        (assoc :prepare-suggestion (fn [{:keys [room memory generation] :as cmd}]
                                           (let [{:keys [catalog scope]} (directory-view host actor)
                                                 grant (memory/admit catalog scope room [memory :main] :propose)]
                                             (require! (= generation (:generation grant)) :stale)
                                             (require! (not (get-in catalog [:rooms room :personal?])) :denied)
                                             #(draft/suggest! ((:file-conn host) memory) actor grant cmd))))
                        (#{:workspace :execution :model-context :ask-model :source} op) (assoc :file-conn (:file-conn host))
                        (#{:model-context :ask-model :repl} op)
                        (assoc :read-source #(cited-file host actor room op %))
                        (#{:agent-memories :model-context :ask-model} op)
                        (assoc :discover #(agent-catalog host actor room %))
                        (= :ask-model op)
                        (assoc :wiki-cursor (::cursor host)
                               :approved-summary (fn [memory item]
                                                   (when (= memory (get-in @(:state target) [:turns (:last-run item) :maintenance :memory]))
                                                     (approved-summary host target actor room item)))
                               :workspace! (partial agent-workspace host room))
                        (#{:post :workspace :workspace-review :decide-workspace :ask-model :model-context} op)
                        (assoc :workspace-review #(workspace-review host target actor room %))
                        (#{:repl :adopt-draft} op)
                        (assoc :draft-config #(draft-config host target actor room %))
                        (and (= :repl op) (:draft args))
                        (assoc :evaluate-draft!
                               (fn [source opts]
                                 (draft/evaluate! (:control target)
                                                  (draft-config host target actor room source)
                                                  source opts))))
              reply (execute! context actor op args)]
          (if (#{:workspace :wiki-history :message-history :run-history :file-history :model-run} op)
            (link-history host actor op args reply)
            reply))))))

(defn slow?
  "Whether a command reads or merges whole trees. Call it outside the fence, which
   it enters by itself to check what the person may do and to publish."
  [op]
  (contains? contract/proposal-ops op))

(defn- proposal-operation! [host actor op args]
  (try
    (let [[_ _ props required] (get (catalog) op)]
      (require! (contract/valid? (contract/object props required) args) :invalid)
      (case op
        :read-proposal (git-server/read! host actor args)
        :decide-proposal (git-server/decide! host actor args)))
    (catch Exception e
      (or (some->> (:reason (ex-data e)) (hash-map :error))
          (do (log/error ::proposal-failed "A proposal command failed" {:op op :error (ex-message e)})
              {:error :unavailable})))))

(defn invoke! [host actor op args]
  (cond
    (not (and (map? args) (get (catalog) op) (can? host actor :signed-in))) {:error :denied}
    (contract/organization-ops op) (organize! host actor op args)
    (slow? op) (proposal-operation! host actor op args)
    (and (#{:receipt :recover} op) (nil? (:room args)))
    (if (contract/valid? (contract/object {:command contract/id-field} [:command]) args)
      (recover! host actor op args)
      {:error :invalid})
    :else (invoke-room! host actor op args)))

(defn drive-wiki!
  "Drive one bounded batch from the room clock. No model IO inside either
   fence. Admission journals the cursor and Run together before launch."
  [root {:keys [state delivery monitor-service] :as desk} id clock]
  (locking (:fence root)
    (locking state
      (let [s @state
            {:keys [principal desktop-room follow cursor destination] :as plan}
            (get-in s [:activities id :plan])
            {:keys [agent route]} follow]
        (when (and follow (= plan (:expected-wiki desk plan)) (= :enabled (:state plan)) (not @(:closed? delivery))
                   (identical? clock (:clock @monitor-service))
                   (identical? (:state desk) (:state (room-host root desktop-room))))
          (if-not (and (can? root principal :signed-in) (can? desk principal :admin)
                       (= destination (wiki-destination root principal desktop-room)))
            :denied
            (or (maintenance/waiting s (:models desk) ((:file-conn root) (:memory destination)) plan)
                (let [rows (conversation/room-batch desk cursor)
                      {next-cursor :cursor :keys [ids blocked]} (maintenance/next-batch s rows)]
                  (cond
                    blocked blocked
                    (empty? rows) :waiting
                    (empty? ids)
                    (do (journal/record! desk fold {:op :wiki-skip :actor principal :activation id
                                                    :command (str (random-uuid)) :cursor next-cursor})
                        :caught-up)
                    :else
                    (let [reply (invoke! (assoc root ::cursor next-cursor) principal :ask-model
                                         {:room desktop-room :activation id :agent agent :route route
                                          :messages (str/join " " ids)
                                          :command (str (hasch/uuid [::wiki id cursor ids]))})]
                      (or (:error reply) :running)))))))))))

(defn with-workspace
  "Serve one open room. `room` names it, `organization` decides who may enter,
   and `notify!` wakes the people watching it."
  [control {:keys [organization notify! drive-wiki! books] :as config} serve]
  (let [{room-id :id memory :memory home? :home?} (:room config)
        conn (get-in control [:store :conn])
        workflow (hasch/uuid [::workspace])]
    (journal/install! conn)
    (conversation/install-time-index! conn)
    (agents/install! conn)
    (own/install! conn)
    (let [ticket (own/acquire! conn workflow (hasch/uuid [::workspace 1]) (own/active @conn workflow))
          state (atom initial)
          delivery (delivery/owner state)
          desk (access/describe
                {:fence (:fence config) :drive-wiki! drive-wiki! :monitor-service (atom nil) :organization organization
                 :room-id room-id :native-id memory :history-pages (atom []) :delivery delivery
                 :projection agents/projection :ticket ticket :workflow workflow :conn conn
                 :notebook (atom {}) :evaluation (atom {})})]
      (try
        (reset! state (reduce fold initial (journal/events desk)))
        (let [models (turn/open! control notify! home?)
              guide (speaker/open! control)
              host (assoc desk :guide guide :control control
                          :models models :state state :notify! notify!)]
          (try
            (when-let [live (:live-call @state)]
              (call-event! host live :finished {}))
            (turn/recover! host)
            (automation/recover-posts! host)
            (automation/supervise! host fold)
            (serve host)
            (finally
              (automation/close! host)
              (try
                (when-let [worker (:worker @(:notebook desk))] @worker)
                (finally
                  (try
                    (when-let [worker (:worker @(:evaluation desk))] @worker)
                    (finally (try (turn/close! host) (finally (speaker/close! guide))))))))))
        (finally (delivery/close! delivery #(journal/release! desk)))))))
