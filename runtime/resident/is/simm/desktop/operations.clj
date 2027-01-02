(ns is.simm.desktop.operations
  "Every command of the desktop and MCP. The host holds the organization and
   the open rooms. Clients cannot select a tenant, wallet, interpreter, source
   or writer."
  (:require [is.simm.desktop.projection :as projection]
            [is.simm.desktop.git-sync :as git-sync]
            [is.simm.desktop.git-server :as git-server]
            [is.simm.desktop.hidden :as hidden]
            [clojure.set :as set]
            [clojure.string :as str]
            [replikativ.logging :as log]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.batches :as batches]
            [is.simm.desktop.branches :as branches]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.credit :as credit]
            [is.simm.desktop.books :as books]
            [is.simm.desktop.automation :as automation]
            [is.simm.desktop.maintenance :as maintenance]
            [is.simm.desktop.meaning :as meaning]
            [is.simm.desktop.period :as period]
            [is.simm.desktop.programs :as programs]
            [is.simm.desktop.coverage :as coverage]
            [is.simm.desktop.rollup :as rollup]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.actions :as actions]
            [is.simm.desktop.requests :as requests]
            [is.simm.desktop.receipts :as receipts]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.run-family :as family]
            [is.simm.desktop.models :as models]
            [is.simm.desktop.conversation :as conversation]
            [is.simm.desktop.collections :as collections]
            [is.simm.desktop.usage :as usage]
            [is.simm.desktop.wiki :as wiki]
            [is.simm.desktop.arrange :as arrange]
            [is.simm.desktop.block-editor :as block-editor]
            [is.simm.desktop.draft :as draft]
            [is.simm.desktop.draft-evaluation :as assessment]
            [is.simm.desktop.notebook :as notebook]
            [dvergr.room.store :as room-store]
            [dvergr.agent.run :as run]
            [dvergr.room.capacity :as capacity]
            [dvergr.room.delivery :as delivery]
            [dvergr.scheduler.core :as scheduler]
            [dvergr.room.ownership :as own]
            [geschichte.repo :as repo]
            [hasch.core :as hasch]
            [is.simm.desktop.directory :as directory]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.room-evidence :as room-evidence]
            [is.simm.desktop.run-authority :as authority]
            [is.simm.desktop.memory-fs :as memory-fs]
            [is.simm.desktop.memory-tools :as memory-tools]
            [is.simm.desktop.library :as library]
            [is.simm.desktop.world-tools :as world-tools]
            [is.simm.desktop.memory-query :as memory-query]
            [dvergr.sandbox :as sandbox]
            [dvergr.agent.workspace :as ws]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.bootstrap :as bootstrap]
            [is.simm.desktop.search :as search]
            [is.simm.desktop.speaker :as speaker]
            [is.simm.desktop.steps :as steps]
            [is.simm.desktop.transcript :as transcript]
            [is.simm.desktop.issues :as issues]
            [is.simm.desktop.large :as large]
            [is.simm.desktop.office :as office]
            [geschichte.lfs.store :as lfs-store]
            [is.simm.schema.managed :as managed]
            [is.simm.desktop.screens :as screens]
            [is.simm.memory :as memory]
            [is.simm.rooms.journal :as journal]))

(defn catalog [] contract/catalog)

(defn- room-model [s {:keys [route command]}]
  (assoc s :model-session command :room-route (when-not (= "off" route) route)))

(defn- fold-room [state {:keys [op command enabled text position] :as row}]
  (let [s (receipts/record (assoc state :position position) row)]
    (case op
      (:raise-issue :change-issue :settle-issue) (issues/project s row)
      (:answer-request :request-changed :withdraw-permission) (requests/project s row)
      :claim-discussion (assoc-in s [:source-discussions (:binding row)] (:root row))
      :change-message (conversation/change s row)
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
      :call-event (let [{:keys [call event at participant transcript path begun]} row]
                    (case event
                      :joined (-> s (assoc :live-call call)
                                  (update-in [:calls call :start] #(or % at))
                                  (update-in [:calls call :participants] (fnil conj #{}) participant))
                      :captions (assoc-in s [:calls call :captioned?] true)
                      ;; Somebody in the call does not want it written down, or wants it again.
                      :off (update-in s [:calls call] #(-> % (assoc :off participant) (update :wished disj :transcript)))
                      :on (update-in s [:calls call] #(-> % (dissoc :off) (update :wished (fnil conj #{}) :transcript)))
                      ;; The same for its video, of which there can be several when it was stopped in between.
                      ;; Whoever wants it to end is heard at once. It goes on until Jitsi says that it ended.
                      :video (update-in s [:calls call] #(-> % (assoc :video? true :filming? true) (dissoc :video-busy?)))
                      :video-ended (update-in s [:calls call] dissoc :filming?)
                      :video-busy (update-in s [:calls call] #(-> % (assoc :video-busy? true) (dissoc :filming?)))
                      :video-off (update-in s [:calls call] #(-> % (assoc :video-off participant) (update :wished disj :video)))
                      :video-on (update-in s [:calls call] #(-> % (dissoc :video-off :video-busy?) (update :wished (fnil conj #{}) :video)))
                      :recorded (update-in s [:calls call :recordings] #(vec (sort-by :begun (conj % {:path path :begun begun}))))
                      ;; What is said comes in. The words are not in the journal.
                      :heard (update-in s [:calls call] assoc :captioned? true :heard? true)
                      :finished (-> s (dissoc :live-call) (assoc-in [:calls call :end] at))
                      :transcript (update-in s [:calls call] #(-> % (assoc :transcript transcript) (dissoc :heard?)))))
      :share-event (let [{:keys [share event at by who sound pictures video? transcript]} row]
                     (case event
                       :started (assoc-in s [:shares share] {:by by :who who :start at :sound? sound})
                       :finished (update-in s [:shares share] assoc :end at :pictures pictures :video? video?)
                       :transcript (assoc-in s [:shares share :transcript] transcript)
                       :cleared (assoc-in s [:shares share :cleared?] true)))
      :set-call-default (assoc s (if (= "video" (:kind row)) :offer-video? :offer-captions?) enabled :call-version position)
      :set-guide (assoc s :guide-enabled enabled :guide-version position)
      :wiki-note (assoc-in s [:wiki-notes (:message row)] (get-in row [:submission :proposal]))
      s)))

(defn- fold [state {:keys [op] :as row}]
  (case op
    (:ask-model :steer-model :guidance-taken :stop-model :model-result :model-published :model-evaluated) (turn/fold state row)
    (fold-room state row)))

(def initial {:agent-version 0 :roster {} :guide-enabled true :guide-version 0 :position 0})

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- record! [{:keys [state notify!] :as host} actor {:keys [op command basis] :as cmd}]
  (let [s @state
        request (assoc cmd :actor actor)
        ;; Recheck the current attachment even on replay. Only a new
        ;; command needs to read the files and prepare a proposal.
        suggestion (case op
                     :propose-file ((:prepare-suggestion host) request)
                     :wiki-note #((:prepare-note host) request (automation/wiki-note host (assoc request :room (:wiki-room host))))
                     nil)
        prior (get-in s [:receipts command])]
    (cond
      ;; Outside the fence, `suggest!` makes the proposal and then comes back.
      (and suggestion (not prior) (not (::submission host))) {:plan (suggestion)}
      prior
      (do (require! (= request (dissoc prior :position :evidence :program :identity :submission :after-run :outcome)) :conflict)
          (own/transact! (:conn host) (:ticket host) [])
          {:receipt prior})
      :else
      (do
        (case op
          (:set-monitor :raise-issue :change-issue :settle-issue :change-message) nil
          :add-agent (require! (not (organization/handle? @(:organization host) (str/lower-case (:handle cmd)))) :conflict)
          :refresh-workspace
          (let [a (get-in s [:roster (:agent cmd)])
                w (some #(when (and (:workspace/default? %) (= (:workspace cmd) (str (:workspace/id %)))) %)
                        (ws/workspaces (:control host) (:actor a)))]
            (require! (and (:active a) (:models host)) :denied)
            (require! (and w (= basis (:position s))) :stale)
            (require! (nil? @(get-in host [:models :active])) :busy)
            (journal/acknowledge-duplicate! host)
            (ws/discard! w)
            (programs/forget-saved! host (:actor a)))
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
          (:wiki-note :propose-file) nil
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
                    (:raise-issue :change-issue :settle-issue)
                    (do (when-let [m (:message request)] (require! (conversation/root? host m) :invalid)
                          (require! (nil? (get-in s [:issue-posts m])) :conflict))
                        (issues/prepare host request))
                    :change-message
                    (do (conversation/check-change! host actor (access/can? host actor :admin) request)
                        (assoc request :at (System/currentTimeMillis)))
                    :set-monitor (assoc request :program (automation/configure host request))
                    (:add-agent :set-agent)
                    (let [prepared (agents/prepare s request)
                          run (some-> host :models :active deref :run)]
                      (if (and run (= op :set-agent) (= (:agent cmd) (get-in s [:turns run :agent])))
                        (do (require! (and (:route cmd) (= "contextual" (:policy cmd))
                                           (= "contextual" (get-in s [:roster (:agent cmd) :policy]))
                                           (not-any? #(contains? cmd %) [:listen :compact :instructions :ask :answers])
                                           (nil? (:pending-route s))) :busy)
                            (assoc prepared :after-run run))
                        prepared))
                    (:wiki-note :propose-file) (assoc request :submission (::submission host))
                    request)]
          (try {:receipt (journal/record! host fold row)}
               (finally
                 ;; A commit can succeed even if its acknowledgement is lost.
                 (when (= :change-message op) (conversation/invalidate-latest! host))
                 (notify!))))))))

(defn- schedules [db]
  (let [{:keys [plans outstanding]} (scheduler/activity-at db)]
    {:plans (mapv #(-> % (update :id str) (update :agent-id str)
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

(defn- limit-memory!
  "Give the open room of this desk the limits that the organization says."
  [{:keys [organization control room-id] :as host}]
  (let [limit (fn [of] (let [{:keys [each own]} (organization/room-memory @organization (access/id room-id) of)]
                         (some-> (or own each) (* 1048576))))]
    (capacity/set-limits! control (cond-> {:heap (limit :heap)} (programs/runs? host) (assoc :programs (limit :programs))))))

(defn- memory-use
  "What agents keep on this server here, in megabytes, and the limit: their code in `:heap`, and
   where programs keep running, those in `:programs` and what they take on disk in `:program-files`."
  [{:keys [organization control room-id] :as host}]
  (let [status (cond-> (capacity/status control)
                 ;; until a first program runs nothing is counted
                 (programs/runs? host) (update :programs #(or % {:held 0 :limit (programs/default-memory) :level :ok}))
                 (not (programs/runs? host)) (dissoc :programs :program-files))]
    (not-empty
     (into {} (for [[of {:keys [held limit level]}] status]
                [of {:held (quot held 1048576) :limit (quot limit 1048576) :level level
                     ;; the server alone limits what they take on disk
                     :own? (and (not= :program-files of) (some? (:own (organization/room-memory @organization (access/id room-id) of))))}])))))

(defn- observe [{:keys [state people members source] :as host} args]
  (let [s @state
        render (when (and (::defer host) (not (:conversations args)))
                 (conversation/capture-window host args))
        page (cond
               render {::render render}
               (:conversations args)
               (conversation/conversations host
                 (assoc args :access-revision
                        (organization/access-revision @(:organization host) (access/id (:actor args)))))
               :else (conversation/window host args))]
    (cond-> (assoc (merge page (select-keys s [:checklist]))
                   :guide-version (:guide-version s) :guide-enabled (:guide-enabled s)
                   :journal-position (:position s) :speaker speaker/label
                   :people people
                   :members members
                   :agent-version (:agent-version s) :manage-agents? (:admin? args)
                   :agents (into [{:name speaker/label :handle "@guide" :policy :addressed
                             :active (:guide-enabled s) :operations []}] (map (partial assignment-view host s (:admin? args)) (agents/visible s)))
                   :recent (receipts/recent s))
      (:admin? args) (assoc :allowed (requests/permissions host))
      true (merge (when-let [use (memory-use host)] {:memory-use use}))
      (and (:admin? args) (:execution args))
      (assoc :selected-execution (:execution (notebook/lookup host (:actor args) (:execution args))))
      (:admin? args) (assoc :executions (notebook/history host (:actor args)))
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
  #{:admin :manage-agents})

(def ^:private action-lists
  ;; Only the catalog is static. Select the viewer's list at every admission.
  (let [names (fn [wanted?] (into [] (for [[op [_ action]] (catalog) :when (wanted? action)]
                                       (str "simmis_" (name op)))))
        owner (names managing)]
    (into {} (for [admin? [false true]]
               [admin? {:actions (names #(and (not (managing %)) (or admin? (not= :manage-people %))))
                        :manage-actions owner}]))))

(defn actions
  "Display hints only. Every command checks authority again."
  [host actor]
  (action-lists (boolean (can? host actor :manage-people))))

(defn- room-host
  "The open room with its current people, or nil."
  [host id]
  (when-let [desk (and (string? id) ((:lookup host) id))]
    (let [prepared (::prepared host)
          members (when (and prepared (identical? (:db prepared) @(:organization desk)))
                    (get-in prepared [:members id :active]))]
      (if members
        (access/describe desk members (get-in prepared [:people :names]))
        (access/describe desk)))))

(defn run-of
  "For the host: how a Run that this person asked for stands. The same rights as for reading the room."
  [host actor room run]
  (when-let [desk (room-host host room)]
    (let [turn (get-in @(:state desk) [:turns run])]
      (when (and (= actor (:actor turn)) (can? desk actor :read))
        (select-keys turn [:status :published? :silent? :trigger])))))

(defn said
  "For the host, to pass on what this person can read: see `conversation/said`."
  [host actor room after]
  (when-let [desk (room-host host room)]
    (when (can? desk actor :read) (conversation/said desk after))))

(defn words [host actor room ids]
  (when-let [desk (room-host host room)]
    (when (can? desk actor :read) (conversation/words desk ids))))

(defn assistants
  "The assistants of a room. `:ready?` says whether one can answer, with a model of its own or that of the
   room, `:answering?` whether its Answers setting counts, and `:asks?` whether this person may start it."
  [host actor room]
  (when-let [{:keys [state] :as desk} (room-host host room)]
    (when (can? desk actor :read)
      (let [s @state]
        (for [{:keys [id handle name active policy route removed answers]} (sort-by :handle (map #(agents/effective s %) (vals (:roster s))))
              :when (not removed)]
          {:id id :handle handle :name name :ready? (boolean (and active route)) :answering? (and active (= "contextual" policy)) :answers answers :asks? (access/asks? desk actor id)})))))

(defn discuss-conversation!
  "Desktop only. The host supplies the current source check, never a
   capability from the caller. Serialize the claim, Dvergr post and receipt
   with all other room commands. A retry can resume either interrupted gap."
  [{:keys [fence] :as host} actor {:keys [command room memory generation] :as request} permitted?]
  (locking fence
    (require! (and (= #{:command :room :memory :generation} (set (keys request)))
                   (every? #(and (access/id %) (= % (str (access/id %)))) [command room memory])
                   (pos-int? generation)) :invalid)
    (let [{:keys [state control notify!] :as desk} (room-host host room)]
      (require! (and desk (can? desk actor :contribute)) :denied)
      (locking state
        (require! (permitted?) :denied)
        (let [binding (conversation/discussion-key room memory generation)
              root (conversation/discussion-root binding)
              prior (get-in @state [:receipts command])
              claimed (get-in @state [:source-discussions binding])
              claim {:op :claim-discussion :actor actor :command command :binding binding :root root}
              done (assoc claim :op :discuss-conversation)]
          (require! (and (not (conversation/message control command))
                         (or (nil? prior) (#{claim done} (dissoc prior :position)))
                         (or (nil? claimed) (= claimed root))) :conflict)
          (if claimed
            (journal/acknowledge-duplicate! desk)
            (journal/record! desk fold claim))
          (require! (permitted?) :denied)
          (conversation/ensure-discussion! control binding root)
          (when-not (= :discuss-conversation (:op prior))
            (journal/record! desk fold done)
            (notify!))
          {:receipt {:command command :thread (str root)}})))))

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
            :transcript-off (when (and live (not (get-in s [:calls live :off])))
                              (call-event! desk live :off {:participant (get (:people desk) actor)}))
            :transcript-on (when (and live (not (get-in s [:calls live :wished :transcript]))) (call-event! desk live :on {}))
            (:video :video-busy) (when (and live (not (get-in s [:calls live ({:video :filming? :video-busy :video-busy?} event)])))
                                   (call-event! desk live event {}))
            :video-ended (when (get-in s [:calls live :filming?]) (call-event! desk live :video-ended {}))
            :video-off (when (and live (not (get-in s [:calls live :video-off])))
                         (call-event! desk live :video-off {:participant (get (:people desk) actor)}))
            :video-on (when (and live (or (get-in s [:calls live :video-busy?]) (not (get-in s [:calls live :wished :video]))))
                        (call-event! desk live :video-on {}))
            :finished (when live (call-event! desk live :finished {}))))))))

(defn- conference-room
  "The open room that a conference of the transcriber belongs to."
  [host conference-id conference]
  (let [matches (for [[room _] ((:desks host))
                      :when (= conference (conference-id room))
                      :let [desk (room-host host room)]
                      :when (can? desk (:owner desk) :contribute)]
                  desk)]
    (require! (= 1 (count matches)) :denied)
    (first matches)))

(defn hear!
  "One sentence of a call that goes on, from the trusted transcriber. The room's
   people see it at once and its assistants can read it, until the transcript of
   the whole call takes its place."
  [{:keys [screens] :as host} conference-id {:keys [conference at who text]}]
  (locking (:fence host)
    (let [desk (conference-room host conference-id conference)]
      (locking (:state desk)
        (let [{:keys [live-call calls]} @(:state desk)
              {:keys [start heard? off]} (get calls live-call)]
          (require! (and screens live-call (not off)) :denied)
          (require! (screens/hear! screens (:room-id desk) live-call (-> at (min (System/currentTimeMillis)) (max start)) who text) :limit)
          (if heard? ((:notify! desk)) (call-event! desk live-call :heard {})))))))

(defn- call-at
  "The call of a room that went on at a moment."
  [desk at]
  (some (fn [[k {:keys [start end]}]] (when (<= start at (or end Long/MAX_VALUE)) k)) (:calls @(:state desk))))

(defn- call-file!
  "Keep what is left of a call in the room's own Memory, once for each `id`, also if
   somebody moves or deletes it afterwards. Returns the path that it got."
  [{:keys [file-conn]} desk id at {[kind extension] :file :keys [text large]}]
  (let [conn (file-conn (:native-id desk)) command (str id) actor "calls"
        local (.atZone (java.time.Instant/ofEpochMilli at) (java.time.ZoneId/systemDefault))
        written #(.format local (java.time.format.DateTimeFormatter/ofPattern %))
        room (str/trim (str/replace (or (organization/title @(:organization desk) (access/id (:room-id desk))) "Call") #"[^\p{L}\p{N} _-]+" " "))
        base (str "Calls/" (written "yyyy-MM-dd") " " room "/" (written "HH.mm") " " kind)
        taken? (into #{} (map :path) (:files (files/tree conn)))
        path (first (remove taken? (cons (str base extension) (map #(str base " " % extension) (iterate inc 2)))))]
    (if (files/receipt conn actor command)
      (files/saved-path conn command)
      (do
       (files/save! conn actor (with-meta (cond-> {:command command :basis (files/head conn) :path path} text (assoc :text text))
                                (cond-> {::files/author "Calls <calls@agents.simmis.invalid>"} large (assoc ::files/large large))))
       ((:notify! desk))
       path))))

(defn receive-recording!
  "The finished video of a call, from the trusted recorder: `file` was begun `at`. It
   goes beside the history of the room's Memory, however small it is, so that it can be erased."
  [{:keys [fence file-conn] :as host} conference-id {:keys [conference at ^java.io.File file]}]
  (let [id (hasch/uuid [::recording conference at])
        conn (file-conn (:native-id (locking fence (conference-room host conference-id conference))))
        ;; It can be there from a delivery that was interrupted
        large (when-not (files/receipt conn "calls" (str id))
                (with-open [in (java.io.FileInputStream. file)]
                  (large/put! conn in (.length file))))]
    (locking fence
      (let [desk (conference-room host conference-id conference)]
        (locking (:state desk)
          (let [path (call-file! host desk id at {:file ["recording" ".mp4"] :large large})]
            (when-let [call (call-at desk at)]
              (when-not (some #(= at (:begun %)) (get-in @(:state desk) [:calls call :recordings]))
                (call-event! desk call :recorded {:path path :begun at})))))))))

(defn receive-meeting!
  "Trusted completed-conference delivery only. No desktop command can
   select the meeting author, destination, or provider event identity."
  [host conference-id {:keys [conference start parts]}]
  (locking (:fence host)
    (let [desk (conference-room host conference-id conference)
          id (hasch/uuid [::meeting conference start])]
      (locking (:state desk)
        (require! (seq parts) :invalid)
        (let [at (.toEpochMilli (java.time.Instant/parse start))
              ;; Jigasi starts when captions are requested, often well after join.
              call (call-at desk at)
              posts (conversation/meeting! desk id parts call)
              first-id (get-in posts [0 :receipt :message])]
          (when (and call (not= first-id (get-in @(:state desk) [:calls call :transcript])))
            (call-event! desk call :transcript {:transcript first-id})
            (when-let [root (:screens host)] (screens/clear! root (:room-id desk) call)))
          (doseq [[n text] (map-indexed vector (transcript/pages parts))]
            (call-file! host desk (hasch/uuid [::meeting-file conference start n]) at {:file ["transcript" ".md"] :text text}))
          posts)))))

(declare review-index)

(defn- spent-in
  "One line of a person's bill. A room they left keeps its line, not its name."
  [db person {:keys [room] :as row}]
  (cond-> (update row :room str)
    (organization/can? db person :read [:room room]) (assoc :title (organization/title db room))))

(defn- asked-to-erase
  "A request as `person` sees it. Whoever only decides learns what the request says, and
   nothing by which to tell the file or its Memory from others."
  [db person {:keys [memory] :as request}]
  (cond-> (-> request (update :id str) (update :memory str) (dissoc :decided-by))
    (not (organization/can? db person :hide [:memory memory])) (dissoc :memory :oid)))

(defn- people-at [db]
  (let [active (mapv #(update % :id str) (organization/contacts db))]
    {:names (access/names-at db)
     :active (into {} (map (juxt :id identity)) active)
     :joined (filterv #(organization/joined? db (access/id (:id %))) active)}))

(defn- settings [{:keys [template routes git-sync]} db actor {:keys [active joined]}]
  ;; Never expose provider credentials, filesystem paths or, to people who are
  ;; not admins, anyone's address or status.
  (let [id (access/id actor)
        admin? (organization/can? db id :manage-people :organization)
        used (when admin? (usage/totals db))
        people (when admin?
                 (mapv #(cond-> (update % :id str) (get used (:id %)) (assoc :usage (used (:id %))))
                       (organization/people db id)))]
    (cond-> {:personal (assoc (get active actor)
                              :erasures (mapv (partial asked-to-erase db id) (organization/erasures db id))
                              :tokens (mapv #(update % :id str) (organization/tokens db id))
                              :usage (mapv (partial spent-in db id) (usage/statement db id))
                              :credit (update (credit/statement db id) :rooms (partial mapv (partial spent-in db id))))
             :programs {:images (mapv #(select-keys % [:id :title :description :programs]) (programs/images)) :networks (programs/networks db) :allowed? (organization/programs? db) :any-site? (organization/any-site? db)}
             :people joined}
      (:credential-key git-sync) (assoc-in [:personal :github] (organization/github-connections db id))
      (organization/room-model db) (assoc :room-model (organization/room-model db))
      true (assoc :catalog (models/catalog turn/routes (cond->> routes
                                                         (not admin?)
                                                         (filter #{(organization/room-model db)}))))
      admin?
      (assoc :organization {:people people :credit (credit/overview db) :routes routes :room-memory (organization/each-room-memory db :heap)
                            :program-memory (when (programs/default-memory)
                                              (or (organization/each-room-memory db :programs) (quot (programs/default-memory) 1048576)))} :system {:template template}))))

(defn- roster-at [actor db]
  (let [view (directory/view-at db actor)]
    {:managed (into #{} (keep (fn [[id room]] (when (:manage? room) id))) (get-in view [:catalog :rooms]))
     :memories (->> (get-in view [:catalog :memories])
                    (map (fn [[id {:keys [title]}]] {:id (access/id id) :title title}))
                    (sort-by (juxt :title :id)) vec)
     :roster (directory/describe view)}))

(defn- room-members [db id]
  (let [members (access/members-at db id)]
    {:active members
     :directory (mapv #(select-keys % [:actor :name :handle :role]) members)}))

(defn- book-titles [existing-memory {:keys [directory owned]}]
  ;; One read per visible Memory, even if attached to several rooms. This
  ;; request may be superseded. Never create or open a store here.
  (when existing-memory
    (into {} (for [id (distinct (map :id (concat owned (mapcat :memories directory))))
                   :let [conn (existing-memory id)]
                   :when conn]
               [id (books/title conn)]))))

(defn- public-fields [fields ks]
  ;; Fingerprint the immutable public vectors/maps once per projection.
  ;; Account details and live settings never enter this table.
  (binding [*print-length* nil *print-level* nil]
    (assoc fields :digests (update-vals (select-keys fields ks) #(organization/digest (pr-str %))))))

(defn prepare-directory
  "Only the pure roster can be reused in this session. Refresh settings each
   time, including book titles in open Memories. Leave cold opens, live
   desks, repositories and permission checks to admission."
  [{:keys [organization] :as host} actor]
  (let [db @organization
        result (if-let [slot (::roster host)]
                 (projection/at slot db #(assoc (roster-at actor %)
                                                :access (organization/access-revision % (access/id actor))))
                 (roster-at actor db))
        people (if-let [slot (and (::roster host) (::people host))]
                 (projection/at slot db #(public-fields (people-at %) [:names :joined]))
                 (people-at db))
        ;; One copy per open room, never a copy per session per member.
        members (when (::roster host)
                  (into {} (for [id (get-in result [:roster :rooms])
                                 :let [slot (:member-list ((:lookup host) id))]
                                 :when slot]
                             [id (projection/at slot db #(public-fields (room-members % id) [:active :directory]))])))]
    (-> result
        (assoc :actor actor :db db :members members :people people
               :titles (when (::roster host) (book-titles (:existing-memory host) (:roster result))))
        (assoc-in [:roster :settings] (settings host db actor people)))))

(defn- describe [{:keys [lookup organization] :as host} actor]
  (let [prepared (::prepared host)
        {:keys [roster memories members db titles managed]}
        (if (and (= actor (:actor prepared)) (identical? @organization (:db prepared)))
          prepared
          (prepare-directory (dissoc host ::roster) actor))
        rooms (filterv lookup (:rooms roster))
        open? (set rooms)
        proposals (git-server/listing host actor memories)
        addressed (partial mapv #(assoc % :git (git-server/address %)))
        with-books (fn [memories]
                     (mapv (fn [{:keys [id] :as memory}]
                             (let [title (if (contains? titles id)
                                           (get titles id)
                                           (some-> (:file-conn host) (apply [id]) books/title))]
                               (cond-> memory title (assoc :book title))))
                           memories))
        permissions (fn [{:keys [id] :as room}]
                      (let [desk (lookup id) s @(:state desk)
                            ;; The catalog already checked :manage on this
                            ;; organization value. Closure is independent.
                            owner? (and (contains? managed id) (access/open? desk))]
                        (assoc room
                               :offer-captions? (:offer-captions? s true) :call-version (:call-version s 0)
                               :call-off (get-in s [:calls (:live-call s) :off])
                               :offer-video? (:offer-video? s true)
                               :video-off (get-in s [:calls (:live-call s) :video-off])
                               :video-busy? (get-in s [:calls (:live-call s) :video-busy?])
                               ;; For who joins later, whatever the room does by default
                               :call-goes-on (let [{:keys [captioned? off filming?]} (get-in s [:calls (:live-call s)])]
                                               {:transcript (boolean (and captioned? (not off))) :video (boolean filming?)})
                               ;; What somebody in the call asked for, so that a browser that can start it does
                               :call-wished (get-in s [:calls (:live-call s) :wished] #{})
                               :members (:directory (or (get members id) (room-members db id)))
                               :run-history? owner? :manage-room? owner?
                               :programs (when owner? (programs/available desk))
                               :image (when owner? (organization/image @(:organization desk) (access/id id)))
                               :network (when owner? (organization/network @(:organization desk) (access/id id))))))]
    (cond-> (-> roster
                (assoc :rooms rooms)
                (update :directory #(mapv (fn [room] (update (permissions room) :memories (comp addressed with-books)))
                                          (filter (comp open? :id) %)))
                (update :owned (comp addressed with-books)))
      (seq proposals) (assoc :proposals proposals))))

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

(defn- all-issues
  "The issues of every room this person can read."
  [host actor]
  {:rooms (vec (for [room (sort (:visible (directory-view host actor)))]
                 (let [desk (room-host host room)]
                   (locking (:state desk)
                     (require! (can? desk actor :read) :denied)
                     (assoc (issues/listing desk actor) :room room)))))})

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
         (let [snapshot (atom @((:file-conn host) id))]
           (collections/name-records snapshot (files/search snapshot terms nil))))))))

(defn- document [host actor {:keys [room memory generation]}]
  (let [{:keys [catalog scope]} (directory-view host actor)
        basis (memory/admit catalog scope room [memory :main] :read)]
    (require! (= generation (:generation basis)) :stale)
    {:room room :memory memory :generation generation}))

(defn- history-page
  "Room-scoped continuations are disposable navigation state. The caller
   rechecks the mount first."
  [{:keys [history-pages] :as host} actor {:keys [room memory generation page]} conn]
  (let [scope [actor room memory generation]
        snapshot (atom @conn)
        latest (files/head snapshot)
        initial (fn []
                  {:scope scope :revision latest
                   :walk {:frontier (if (= latest "empty") [] [(parse-uuid latest)])}})
        position (if page (some #(when (= page (first %)) (second %)) @history-pages) (initial))
        _ (require! (= scope (:scope position)) :stale)
        {:keys [revision walk]} position
        remember! (fn [pos]
                    ;; Repeated desktop refreshes reuse the same slot. The
                    ;; original head fixes the order, even as main advances.
                    (let [id (str (hasch/uuid [::page scope revision (get-in pos [:walk :frontier])]))]
                      (swap! history-pages #(vec (take 64 (cons [id pos] (remove (comp #{id} first) %)))))
                      id))
        {:keys [history next]} (if (= revision "empty") {:history []} (files/history-window snapshot walk))
        ;; What it could still get, or did not.
        forks (filterv #(and (= memory (:memory %)) (not= :accepted (:status %))) (git-server/listing host actor))]
    (cond-> {:revision revision :latest latest :history history}
      (or page next) (assoc :page (remember! position))
      next (assoc :older-commits (remember! (assoc position :walk next)))
      (seq forks) (assoc :forks forks))))

(defn- git-operation! [host actor {:keys [room memory generation path] :as cmd}]
  ;; Only the owner of a Memory exchanges it with a remote. A writable
  ;; attachment does not confer that, and private notes never leave.
  (let [authorize! (fn []
                     (let [{:keys [catalog scope]} (directory-view host actor)
                           db @(:organization host)
                           owner {:actor actor :epoch (organization/epoch db (access/id actor))
                                  :ownership (organization/ownership db (access/id memory))}
                           private? (fn [[id {:keys [personal?]}]] (and personal? (= memory (native catalog id))))]
                       (require! (and (access/memory-can? host actor :manage memory)
                                      (not-any? private? (:rooms catalog))) :denied)
                       (if room
                         (let [_ (require! (= memory (native catalog room)) :denied)
                               grant (memory/admit catalog scope room [memory :main] :decide)]
                           (require! (= generation (:generation grant)) :stale)
                           (merge grant owner))
                         (do (require! (= generation directory/owned-generation) :stale)
                             (assoc owner :memory memory :generation generation)))))
        ;; Whether a remote is configured is nobody else's business.
        authority (authorize!)
        service (some-> (:git-sync host) (assoc :organization (:organization host)))]
    (if (= :git-status (:op cmd))
      (let [live ((:file-conn host) memory)
            git (or (git-sync/view service memory authority path live)
                    (when (and service (= "empty" (files/head live)))
                      {:github? true :status :idle}))]
        {:git (cond-> git
                (and (:github? git) (:credential-key service))
                (assoc :credentials (organization/github-connections @(:organization host) (access/id actor))))})
      (do (require! service :unavailable)
          (require! (not (hidden/some? ((:file-conn host) memory))) :hidden)
          (git-sync/submit! service (assoc cmd :actor actor)
                            {:lock (:fence host) :authorize! authorize!
                             :lookup (:file-conn host) :notify! (:notify! host)})))))

(defn- write-file!
  "Change files of a Memory at `conn`, or of a private fork of it."
  [conn actor {:keys [op] :as cmd}]
  (case op
    :edit-block (block-editor/write! conn actor cmd)
    :arrange-files (arrange/write! conn actor cmd)
    :run-action (actions/run! conn actor cmd)
    :save-file (files/save! conn actor (dissoc cmd :op))
    (collections/write! conn actor cmd)))

(defn- file-operation! [host actor {:keys [op room memory generation revision path command proposal] :as cmd}]
  (let [{:keys [catalog scope]} (directory-view host actor)
        action (if (#{:file-history :files :file-receipt :wiki :knowledge :code :book-report :create-book} op) :read :decide)
        basis (if room
                (memory/admit catalog scope room [memory :main] action)
                (do (require! (access/memory-can? host actor :manage memory) :denied)
                    {:generation directory/owned-generation}))]
    (require! (= generation (:generation basis)) :stale)
    ;; It cannot be undone, so only the owner starts a book.
    (when (= op :create-book) (require! (access/memory-can? host actor :manage memory) :denied))
    (when (and (= op :arrange-files) (#{"hide" "show"} (:kind cmd)))
      (require! (access/memory-can? host actor :hide memory) :denied))
    ;; Everything else that says so goes through `draft-operation!`.
    (require! (or (nil? proposal) (= :files op)) :invalid)
    (let [{:keys [conn paths steps]} (if (and proposal (= :files op) (not= "new" proposal))
                                 (git-server/viewed host actor memory proposal)
                                 {:conn ((:file-conn host) memory)})]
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
        :code (meaning/answer conn cmd)
        :files (let [snapshot (atom @conn)
                     revision (if (or (:db-commit cmd) (:as-of cmd))
                                (:revision (files/publication snapshot cmd)) revision)
                     path (if-let [id (:locate cmd)]
                            (files/location snapshot revision id) path)
                     request (assoc cmd :path path :revision revision)]
                 (cond
                   (:download cmd) {:document (files/download snapshot request)}
                   (:grid cmd) {:document (files/grid snapshot request)}
                   (:compact cmd) (if (collections/managed? path)
                                    (collections/browse snapshot request)
                                    {:document (files/compact-document snapshot request)})
                   :else
                   (let [managed? (collections/managed? path)
                         found (if managed? (collections/browse snapshot request)
                                   (collections/name-records snapshot (block-editor/browse snapshot request)))
                         people (access/people host)]
                     (cond->> (cond-> found
                                (seq paths) (assoc :conflicts paths)
                                (seq steps) (assoc :steps steps)
                                (and (not managed?) (nil? proposal) (not (:unchanged? found)) (access/memory-can? host actor :hide memory))
                                (assoc :hidden (mapv #(update % :by people) (hidden/listing conn))))
                       (nil? revision) (actions/offer snapshot)))))
        :file-receipt {:recorded (boolean (or (files/receipt conn actor command) (books/recorded? conn actor command)
                                               (branches/made? (:branches host) memory actor command)))}
        :book-report (books/read-report conn (access/people host) cmd)
        (:create-book :post-entry :reverse-entry)
        (let [reply (books/command! conn actor cmd)]
          ((:notify! host))
          reply)
        (:edit-block :arrange-files :save-file :save-entity :run-action :install-crm :install-evidence :extend-crm :save-collection)
        (let [result (write-file! conn actor cmd)]
          ((:notify! host))
          result)))))

(defn- share-event! [desk share event data]
  (journal/record! desk fold (merge {:op :share-event :share share :event event :at (System/currentTimeMillis)} data))
  ((:notify! desk)))

(defn- finish-share!
  "`end` is when it ended, if that is not now."
  [desk root share end]
  (let [room (:room-id desk) {:keys [start who] :as found} (get-in @(:state desk) [:shares share])
        taken (when start (screens/pictures root room share))
        video? (when start (boolean (seq (screens/videos root room share))))
        end (or end (System/currentTimeMillis))]
    (when (and start (not (:end found)))
      (share-event! desk share :finished {:pictures (count taken) :video? video? :at end})
      (when-let [parts (seq (transcript/spoken start end who
                                               (screens/speech root room share)))]
        (let [posts (conversation/meeting! desk (hasch/uuid [::spoken share]) (vec parts) share)]
          (share-event! desk share :transcript {:transcript (get-in posts [0 :receipt :message])}))))))

(defn share-screen!
  "The desktop owns the lease of a running share, as for calls. The room records
   that somebody shared, not the pictures. Returns the id of a started share."
  [{:keys [screens] :as host} room actor event {:keys [share sound]}]
  (locking (:fence host)
    (when-let [desk (room-host host room)]
      (locking (:state desk)
        (case event
          :started (when (can? desk actor :contribute)
                     (let [id (str (random-uuid))]
                       (conversation/start-share! desk id)
                       (share-event! desk id :started {:by actor :who (get (:people desk) actor "Someone") :sound (boolean sound)})
                       id))
          ;; also when the person has just lost the room
          :finished (when (= actor (get-in @(:state desk) [:shares share :by]))
                      (finish-share! desk screens share nil)))))))

(defn- own-share [{:keys [state] :as host} actor share]
  (let [found (get-in @state [:shares share])]
    (require! (and (= actor (:by found)) (can? host actor :read)) :denied)
    found))

(defn screen-video
  "The file of one part of a screen that this person shared, or nil."
  [{:keys [screens] :as host} actor {:keys [room share start]}]
  (when-let [desk (and (access/id room) (access/id share) (nat-int? start) (room-host host room))]
    (locking (:state desk)
      (when (and (= actor (get-in @(:state desk) [:shares share :by])) (can? desk actor :read))
        (screens/video screens room share start)))))

(def ^:private host-ops
  "Commands about no single room. Files and documents are authorized by the
   exact Memory path they name."
  (into contract/file-ops #{:document :rooms :briefing :issues :search :preview-markdown}))

(defn- operation-error [e]
  (let [{:keys [reason problem]} (ex-data e)]
    (cond-> {:error (or reason :unavailable)} problem (assoc :problem problem))))

(defn- execute! [host actor op args]
  (let [state (:state host)]
    (try
      (let [[_ action props required] (get (catalog) op)]
        (require! (and action (can? host actor (if (host-ops op) :signed-in
                                                   (if (= :signed-in action) :read action)))) :denied)
        (let [args (cond-> args
                     (#{:approved :rejected} (:decision args)) (update :decision name))]
          (require! (contract/valid? (contract/object props required) args) :invalid)
          (let [cmd (cond-> (assoc args :op op)
                      ;; The room is the context, not part of what it records.
                      (not (or (host-ops op) (#{:propose-file :import-transcript} op))) (dissoc :room)
                      (:decision args) (update :decision keyword))]
            (case op
              :rooms (describe host actor)
              :briefing (briefing host actor cmd)
              :issues (all-issues host actor)
              :screen-pictures (let [{:keys [share at]} cmd root (:screens host) room (:room-id host)]
                                 (own-share host actor share)
                                 (if at
                                   {:base64 (some->> (screens/picture root room share at) (.encodeToString (java.util.Base64/getEncoder)))}
                                   (let [videos (screens/videos root room share) said (screens/said root room share)]
                                     (cond-> {:times (screens/pictures root room share)}
                                       (seq videos) (assoc :videos videos :kept? (screens/keep? root room share))
                                       (seq said) (assoc :said said)))))
              :keep-screen (let [{:keys [share keep]} cmd]
                             (require! (not (:cleared? (own-share host actor share))) :missing)
                             (screens/keep! (:screens host) (:room-id host) share keep)
                             {:ok true})
              :clear-screen (let [{:keys [share]} cmd {:keys [end cleared?]} (own-share host actor share)]
                              (require! end :busy)
                              (when-not cleared?
                                (screens/clear! (:screens host) (:room-id host) share)
                                (share-event! host share :cleared {}))
                              {:ok true})
              :calendar (let [interval (period/coordinates cmd)
                              external (when-let [read (:room-events host)] (read (:room-id host) interval))
                              events (period/room-schedule (:appointments @(:state host)) interval external)]
                          (require! (= (some? (:memory cmd)) (some? (:generation cmd))) :invalid)
                          (cond-> (if (::defer host)
                                    (let [input (assoc (select-keys host [:state :conn :people])
                                                       :control (select-keys (:control host) [:id]))]
                                      {::render #(conversation/calendar input interval (:after cmd))})
                                    (conversation/calendar host interval (:after cmd)))
                            events (assoc :schedule events)
                            (can? host actor :admin)
                            (assoc :planned (period/planned interval (:activities (automation/view host))))
                            (:memory cmd) (assoc :journal ((:calendar-journal host) cmd interval))))
              :search (find-visible host actor cmd)
              :preview-markdown (files/preview (:path cmd) (:text cmd))
              (:git-status :git-sync) (git-operation! host actor cmd)
              (:file-history :evaluate :files :wiki :knowledge :code :edit-block :arrange-files :save-file :file-receipt :install-crm :install-evidence :extend-crm :save-entity :run-action :save-collection
                             :book-report :create-book :post-entry :reverse-entry) (file-operation! host actor cmd)
              :execution (notebook/lookup host actor (:command cmd))
              :repl (notebook/submit! host actor cmd (constantly {:code (:text cmd)})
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
              :agent-memories (dissoc ((:discover host) (:agent cmd)) :bounds)
              :model-context (turn/preview host actor cmd)
              :model-run (if-let [entry (turn/receipt host (:run cmd))]
                           (cond-> {:run entry}
                             (:family cmd) (assoc :family (family/inspect @(:conn host) (:id (:control host)) (:run cmd))))
                           {:error :missing})
              :run-step (if-let [step (steps/detail host actor cmd)] {:step step} {:error :missing})
              (:ask-model :steer-model :stop-model)
              (do (require! (nil? (conversation/message (:control host) (:command cmd))) :conflict)
                  (turn/command! host actor cmd))
              :answer-request (requests/answer! host fold actor cmd)
              :withdraw-permission (requests/withdraw! host fold actor cmd)
              :message-history (conversation/history host cmd)
              :wiki-history (coverage/page @(:state host) (:node cmd))
              :run-history (turn/history host cmd)
              :workspace ((:workspace-view host) host cmd)
              (:receipt :recover)
              (let [prior (get-in @state [:receipts (:command cmd)])
                    post (when-not prior (conversation/message (:control host) (:command cmd)))
                    mine? (cond prior (= actor (:actor prior))
                                post (= (keyword actor) (:from post)))]
                (when (and mine? post (= op :recover))
                  (conversation/post! host actor
                                      (cond-> {:command (:command cmd) :text (:content post)}
                                        (:in-reply-to post) (assoc :reply (str (:in-reply-to post))))))
                (cond-> {:recorded (boolean (and mine? (not= :claim-discussion (:op prior))))}
                  (and mine? (= op :receipt) (= :ask-model (:op prior))) (assoc :run (:run prior))))
              :import-transcript
              (do (require! (not (contains? (:receipts @state) (:command cmd))) :conflict)
                  (conversation/import-transcript! host actor cmd))
              :post (do (require! (not (contains? (:receipts @state) (:command cmd))) :conflict)
                        (if-let [review (:review cmd)]
                          (do
                            (require! (not (:reply cmd)) :invalid)
                            (conversation/comment! host actor (:command cmd) ((:proposal host) review) (:text cmd)))
                          (conversation/post! host actor cmd)))
              (:refresh-workspace :set-room-model :add-agent :set-agent :set-monitor :set-call-default :set-guide :install-checklist :wiki-note :propose-file
                                  :raise-issue :change-issue :settle-issue :change-message)
              (do (require! (nil? (conversation/message (:control host) (:command cmd))) :conflict)
                  (let [result (record! host actor cmd)]
                    (when (or (= op :set-monitor) (and (= op :set-room-model) (:agent cmd)))
                      (automation/supervise! host fold))
                    (when (= op :set-agent) (turn/retire! host (:agent cmd)))
                    (when (= op :raise-issue) (conversation/issue! host (get-in @state [:issues (:command cmd)])))
                    (if (and (#{:wiki-note :propose-file} op) (:receipt result))
                      {:receipt (merge {:command (:command cmd)} (select-keys (get-in result [:receipt :submission]) [:proposal :memory]))}
                      result)))))))
      (catch Exception e (operation-error e)))))

(defn- cited-file [host actor room uri]
  ;; What goes to a provider comes from the room's own native Memory.
  (locking (:fence host)
    (let [[_ memory gen revision encoded]
          (re-matches #"simmis:memory/([a-z0-9-]{1,64})/([0-9]+)/([0-9a-f-]{36})/([^\s]+)" uri)
          {:keys [catalog scope]} (directory-view host actor)]
      (require! (and memory
                     (= memory (native catalog room))
                     (can? (room-host host room) actor :admin)) :denied)
      (let [basis (memory/admit catalog scope room [memory :main] :read)
            path (java.net.URLDecoder/decode encoded "UTF-8")]
        (require! (= gen (str (:generation basis))) :stale)
        (let [text (:text (files/document ((:file-conn host) memory) {:path path :revision revision}))]
          (require! (and (string? text) (<= (count text) 12000)) :limit)
          {:text text :proof {:path path :revision revision :generation (:generation basis)
                              :memory memory :digest (str (hasch/uuid text))}})))))

(defn- memory-read [conn op {:keys [path folder search revision after_path identity] :as input}]
  (case op
    (:query-description :query-view) (memory-query/published conn op input)
    :code (meaning/answer conn input)
    :action (if (:text input) (actions/prepare conn input) (actions/catalog conn (:action input)))
    :wiki (if (:kind input)
            (wiki/preview conn input)
            (wiki/query conn (assoc input :as-type (:as_type input) :after-path after_path)))
    :files (if path
             (do (require! (nil? (or folder search after_path)) :invalid)
                 (select-keys (files/document conn {:path path :revision revision}) [:path :revision :text :links]))
             (files/listing conn (files/tree conn revision) {:folder folder :search search :after-path after_path}))
    :knowledge (do (require! (nil? (or folder search after_path)) :invalid)
                   (files/knowledge conn (select-keys input [:path :identity :alias :revision :query])))))

(defn- memory-reader
  "Authorize one Memory tool call from its Dvergr tool context: the live Run
   must belong to an active assignment's actor in one of this host's rooms.
   Its trigger's sender is the initiator. The assignment reads only what its
   owner and the initiator both may, under the room's attachments."
  [host]
  (fn [{:keys [control-room actor run-id] run ::memory-tools/run}]
    (let [control-id (or (:room-id run) (:id control-room))
          run-id (or (:run-id run) run-id)]
      (when-let [room (authority/room-of host control-id)]
        (locking (:fence host)
          (let [{owner :actor turn :turn hired? :hired?} (authority/run-scope host control-id run-id)]
            (if run
              ;; SCI has no tool-call actor. Bind it to the active desktop
              ;; assignment. Maintenance has its own narrower tool policy.
              (require! (and (= :running (:status turn)) (= owner (:endpoint turn))
                             (not (:maintenance turn))) :denied)
              ;; a hired Run was let in by its hirer, under a name of its own
              (require! (or hired? (= owner actor)) :denied)))
          (fn [op {:keys [memory] :as input}]
            (case op
              ;; What everybody in the room can read. The live Run was checked above.
              :chat (let [desk (room-host host room)]
                      (require! (contract/valid? (contract/object contract/chat-fields []) input) :invalid)
                      (conversation/look (access/describe desk) input))
              :suggest-event
              (locking (:fence host)
                (let [{:keys [initiator hired? turn]} (authority/run-scope host control-id run-id)]
                  (require! (and (not run) (not hired?) (= initiator (:actor turn))
                                 (not (some turn [:maintenance :activation :repair-parent :workflow]))
                                 (can? (room-host host room) initiator :contribute)) :denied)
                  (require! (contract/valid? contract/calendar-entry input) :invalid)
                  (period/appointment input)))
              :calendar-gaps
              (do
                (require! (contract/valid? memory-tools/gap-request input) :invalid)
                (locking (:fence host)
                  (let [{:keys [initiator hired? turn]} (authority/run-scope host control-id run-id)
                        desk (room-host host room)
                        personal? (= "personal" (:scope input))
                        group? (= "group" (:scope input))]
                    (require! (= group? (contains? input :with)) :invalid)
                    (require! (and (not run) (not hired?) (not (:maintenance turn))
                                   (can? desk initiator :read)) :denied)
                    (when (or personal? group?)
                      (require! (and (not (some turn [:activation :repair-parent :workflow]))
                                     (= initiator (:actor turn))) :denied))
                    (when personal?
                      (require! (and (= initiator (:owner desk))
                                     (= room (str (organization/home @(:organization host) (access/id initiator)))))
                                :denied))
                    (if-let [gaps (some-> host :calendar-gaps deref)]
                      (gaps room (when (or personal? group?) initiator) (dissoc input :scope))
                      (if (or personal? group? (empty? (:appointments @(:state desk))))
                        {:status :unknown}
                        (period/calendar-gaps input
                          #(period/room-schedule (:appointments @(:state desk)) % {:observed (System/currentTimeMillis)})
                          (constantly true)))))))
              :room-db
              ;; Only the SCI path above supplies a Run. It has already
              ;; checked the live assignment, initiator and execution policy.
              (let [desk (room-host host room)]
                (require! run :denied)
                (locking (:fence host)
                  (let [{:keys [initiator access]} (authority/run-principals host control-id run-id)]
                    (require! (and initiator (= :all access) (steps/open-to? desk initiator)) :denied)))
                @(:conn desk))
              ;; else
              (let [[grant basis]
                    (locking (:fence host)
                      (let [{:keys [catalog scope room turn]} (authority/run-scope host control-id run-id)
                            basis (get-in turn [:maintenance :basis])]
                        (require! (or (nil? basis) (nil? (:revision input)) (= basis (:revision input))) :stale)
                        [(if (= op :query-view)
                           (memory/recheck! catalog scope (:grant input))
                           (memory/admit catalog scope room [memory :main] (if (and (= op :action) (:text input)) :propose :read)))
                         basis]))]
                (case op
                  :large-bytes
                  (let [_ (require! run :denied)
                        conn ((:file-conn host) memory)
                        visibility (hidden/version conn)
                        raw (files/large-bytes conn input)]
                    ;; Read outside the fence. Rights or hidden files may have changed meanwhile.
                    (locking (:fence host)
                      (let [{:keys [catalog scope]} (authority/run-scope host control-id run-id)]
                        (memory/recheck! catalog scope grant)
                        (require! (= visibility (hidden/version conn)) :stale)))
                    raw)
                  :action
                  (let [found (memory-read ((:file-conn host) memory) op input)]
                    (cond-> found
                      (:text input) (assoc :generation (:generation grant)
                                           :allowed? (requests/allowed? (room-host host room) (merge input found)))))
                  :book-report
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
     (when (authority/room-of host room-id)
       (locking (:fence host)
         (if (authority/run-principals host room-id run-id)
           (let [{:keys [catalog scope room]} (authority/run-scope host room-id run-id)]
             (mapv (fn [{[id] :target}]
                     ;; Git would show hidden files.
                     {:id id :native? (= id (native catalog room)) :git? (not (hidden/some? ((:file-conn host) id)))})
                   (memory/file-paths catalog scope room)))
           []))))
   :allowed?
   (fn [{:keys [run-id room-id]} id action]
     (boolean
      (when (authority/room-of host room-id)
        (locking (:fence host)
          (try
            (let [{:keys [catalog scope room]} (authority/run-scope host room-id run-id)]
              (memory/admit catalog scope room [id :main] action)
              true)
            (catch clojure.lang.ExceptionInfo _ false))))))})

(defn- proposed-world [host room memory generation path pin principals!]
  (let [{:keys [proposal version tip]} pin
        read-pair (git-server/playtest-source host memory path pin principals!)]
    (fn [] (assoc (read-pair) :key [room memory generation path :playtest proposal version tip]))))

(defn playtest-source
  "The room's live connection follows the version a reviewer opened."
  [host actor {:keys [room memory generation path playtest]}]
  (require! (and (string? room) (string? memory) (nat-int? generation) (map? playtest)) :invalid)
  (proposed-world host room memory generation path playtest
                  (fn []
                    (let [{:keys [catalog scope]} (directory-view host actor)
                          basis (memory/admit catalog scope room [memory :main] :read)]
                      (require! (= generation (:generation basis)) :stale)
                      [actor]))))

(defn- batch-authority [host actor room memory]
  (locking (:fence host)
    (let [desk (room-host host room)
          version (when desk (access/management-version desk actor))]
      (require! (and version (= actor (:owner desk))) :denied)
      (let [{:keys [catalog scope]} (directory-view host actor)]
        [version (memory/admit catalog scope room [memory :main] :read)]))))

(defn- batch-basis [authority]
  (str (hasch/uuid [authority batches/engine])))

(defn- simulation-job!
  "The owner may commission a finite computation, directly or through their
   active assignment. It has no workspace or agent rights once admitted."
  [host actor {:keys [room memory generation path batch seconds repetitions seed] :as args}]
  (let [[_ _ props required] (get (catalog) :simulation-job)
        _ (require! (contract/valid? (contract/object props required) args) :invalid)
        pin (select-keys args [:proposal :version :tip])
        authority #(batch-authority host actor room memory)
        basis (authority)
        _ (require! (= generation (:generation (second basis))) :stale)
        _ (when-let [expected (::batch-basis host)]
            (require! (= expected (batch-basis basis)) :stale))
        source (proposed-world host room memory generation path pin
                               (fn [] (require! (= basis (authority)) :stale) [actor]))
        {:keys [key text]} (source)
        start? (= "start" batch)
        inputs (when start?
                 (require! (and seconds repetitions seed) :invalid)
                 (try (or (world-tools/inputs-of args) [])
                      (catch clojure.lang.ExceptionInfo _ (require! false :invalid))))
        _ (require! (every? #(< (:at %) seconds) inputs) :invalid)
        request (cond-> (assoc (select-keys args [:batch_id :attempt :workers :seed :seconds :repetitions :verify]) :action batch)
                  start? (assoc :inputs inputs))]
    (require! (or start? (not (contains? args :inputs))) :invalid)
    (require! (:batches host) :unavailable)
    {:job (batches/execute! (:batches host)
                            {:scope {:key key :playtest pin :actor actor :basis basis}
                             :control (:control (room-host host room)) :actor actor :text text
                             :authorize! source}
                            request)}))

(defn- simulations
  "Finds the simulation of a room for a tool call. Check the Run's grant even
   when the rules come from a proposal instead of the published Memory."
  [host]
  (fn [{:keys [control-room run-id playtest]} memory path]
    (let [control-id (:id control-room)]
      (when (authority/room-of host control-id)
        (let [admit (fn []
                      (let [{:keys [catalog scope room turn actor initiator]} (authority/run-scope host control-id run-id)
                            {:keys [state owner]} (room-host host room)]
                        {:room room :generation (:generation (memory/admit catalog scope room [memory :main] :read))
                         :name (get-in @state [:roster (:agent turn) :name] "Agent") :actor (str actor)
                         :run (parse-uuid (:run turn)) :owner owner
                         :initiator initiator}))
              {:keys [room generation] :as access} (locking (:fence host) (admit))]
          (merge {:service (:worlds host)} (select-keys access [:name :actor :run])
                 (if playtest
                   (let [source (proposed-world host room memory generation path playtest
                                                (fn []
                                                  (require! (= access (admit)) :stale)
                                                  [(:owner access) (:initiator access)]))]
                     (assoc (source) :batch!
                            (fn [request]
                              (locking (:fence host)
                                (let [{:keys [hired? turn]} (authority/run-scope host control-id run-id)]
                                  (require! (and (= access (admit)) (not hired?) (not (:maintenance turn))
                                                 (= (:owner access) (:initiator access))) :denied)))
                              (:job (simulation-job! host (:initiator access)
                                                     (assoc request :room room :memory memory
                                                            :path path :generation generation))))))
                   (let [snapshot (atom @((:file-conn host) memory))
                         revision (files/head snapshot)
                         db (delay (files/revision-db snapshot revision))]
                     {:key [room memory generation path] :revision revision
                      :present? #(some? (files/revision-entry @db %))
                      :text (files/source snapshot path revision)}))))))))

(defn- programs-of
  "What a live Run of host's rooms may start, and the assignment's Run that it belongs
   to (`programs/serve`)."
  [host]
  (fn [{:keys [run-id room-id]}]
    (when-let [room (authority/room-of host room-id)]
      (locking (:fence host)
        (if-let [{:keys [run]} (authority/run-principals host room-id run-id)]
          (let [desk (room-host host room)] {:run run :names (programs/available desk) :image (programs/image desk) :network #(programs/network desk)})
          {:names []})))))

(defn- visible-screens
  "What a Run sees under /screens: its room's, when it works for a person of the
   room with all of the assignment's rights."
  [host]
  (fn [{:keys [run-id room-id]}]
    (locking (:fence host)
      (when-let [{:keys [room initiator access run]} (authority/run-principals host room-id run-id)]
        (let [desk (room-host host room)]
          (when (and (= :all access) (can? desk initiator :read)
                     (not (get-in @(:state desk) [:turns (str run) :maintenance])))
            (concat (screens/kept @(:state desk) (:room-id desk)) (screens/calls @(:state desk) (:room-id desk)))))))))

(defn with-memory-tools
  "Serve f while the agents of host's rooms can read Memories: through the
   Memory read tools, and as files under /memories in their Runs, where they can
   also start programs."
  [host f]
  (memory-tools/register!)
  (world-tools/register!)
  (sandbox/register-ns-injector! memory-query/inject!)
  (sandbox/register-ns-injector! library/inject!)
  (let [token (memory-tools/bind! (memory-reader host))
        worlds (world-tools/bind! (simulations host))]
    (try (memory-fs/serve (memory-access host)
                          #(programs/serve (programs-of host)
                             (if-let [root (:screens host)] (fn [] (screens/serve root (visible-screens host) f)) f)))
         (finally (world-tools/unbind! worlds) (memory-tools/unbind! token)))))

(defn- agent-workspace
  "The assignment’s default workspace or a fresh one for maintenance, with the
   room's Memories registered first so that it can mount them, also those that
   were attached since it opened."
  [host room endpoint fresh?]
  (let [desk (room-host host room)
        control (:control desk)
        memories (locking (:fence host)
                   (let [{:keys [catalog scope]} (directory-view host (:owner desk))]
                     (mapv (comp first :target) (memory/file-paths catalog scope room))))]
    (memory-fs/attach! control host memories)
    (let [w ((if fresh? ws/open! ws/default!) control endpoint)]
      (memory-fs/reach! control w memories)
      w)))

(defn- approved-summary
  "What a batch says about itself in the wiki, once its proposal is accepted."
  [host actor {:keys [turns]} item]
  (let [{:keys [reviews maintenance]} (turns (:last-run item))
        {:keys [status revision memory]} (first (git-server/rows host actor (take 1 reviews)))
        path (first (:journal maintenance))]
    (when (and path (= :accepted status) (= memory (:memory maintenance)))
      (let [conn ((:file-conn host) memory)
            before (some-> (repo/commit-by-id conn (parse-uuid revision)) :geschichte.commit/parents first :geschichte.commit/id str)]
        (rollup/excerpt item [{:path path :before (when before (files/source conn path before))
                               :after (files/source conn path revision)}] path)))))

(defn- link-history
  "Follow just this page's durable keys, independently of the directory's
   recent decisions."
  [host actor op args result target]
  (let [desk (if (= op :file-history) (room-host host (:room args)) target)
        owner? (and desk (can? desk actor :admin))
        rows (partial git-server/rows host actor)
        s (when owner? @(:state desk))
        changes (fn [row]
                  (if (= op :file-history)
                    (some->> (files/publishing-review ((:file-conn host) (:memory args)) (:revision row)) vector rows
                             (filter #(= (:revision row) (:revision %))))
                    (rows (get-in s [:turns (or (:run row) (get-in row [:model-run :run])) :reviews]))))
        ;; An id obeys the same rights as the proposal that it names.
        visible (fn [{:keys [run reviews] :as row}]
                  (let [seen (rows reviews)
                        turn (get-in s [:turns run])
                        {:keys [review memory evaluation]} (:revision-plan turn)]
                    (cond-> (dissoc row :reviews)
                      (seq seen) (assoc :reviews (mapv :id seen))
                      (and evaluation (= actor (:actor turn))
                           (or (some #(= review (:id %)) seen) (seq (rows [review])))
                           (not-any? #(= (:path evaluation) (first %))
                                     (hidden/pairs @((:file-conn host) memory))))
                      (assoc :measurement (assessment/progress turn (:run @(:active (:models desk))))))))
        enrich (fn [row]
                 (let [refs (seq (changes row))
                       author (when (= op :file-history) (get (:people desk) (:author row)))]
                   (cond-> row
                     (and (= op :wiki-history) (:node row)) (assoc :summary (approved-summary host actor s row))
                     author (assoc :author-name author)
                     refs (assoc :changes (vec refs)))))]
    (cond
      (or (:error result) (not (or owner? (= op :file-history)))) result
      (= op :workspace) (cond-> result (:models result) (update-in [:models :runs] #(mapv visible %)))
      (= op :model-run) (update result :run (comp enrich visible))
      (= op :file-history) (update result :history #(mapv enrich %))
      :else (update result :rows #(mapv enrich %)))))

(defn room-versions
  "Check under admission, including after encoding. Appends wake the next
   poll. Edits, removal and a fenced or replaced delivery invalidate this one."
  [{:keys [lookup]} actor rooms]
  (into {}
        (for [id rooms
              :when (access/id id)
              :let [{:keys [state delivery] :as desk} (lookup id)]
              :when (and delivery (access/can? desk actor :read))]
          ;; Edits and access changes are serialized by the host fence.
          ;; A worker can independently retire this owner. Sample its
          ;; monotone closed flag last, without waiting on its journal.
          (let [edit (:last-message-change @state)
                closed? (:closed? delivery)]
            [id [closed? @closed? edit]]))))

(defn- capture-activity
  "Called under admission, once per requested room across its windows.
   The returned delay can finish outside admission and holds no live desk."
  [host actor desk]
  (let [admin? (can? desk actor :admin)
        models (turn/capture-view desk actor admin?
                 (fn [input view]
                   (:models (link-history host actor :workspace {} {:models view} input))))
        live (when admin? {:monitor (automation/view desk) :guide (speaker/snapshot (:guide desk))})
        db @(:conn desk)]
    (delay
      (cond-> {}
        models (assoc :models @models)
        live (assoc :automations (merge live (schedules db)))))))

(defn capture-bases
  "Pin the readable rooms of a desktop observation under admission. Key
   each pair by the delivery owner's identity. A gap discards the entire
   attempt. Wait outside admission, then begin again with fresh authority."
  [{:keys [lookup]} versions]
  (reduce-kv
    (fn [result id [closed?]]
      (let [desk (lookup id)]
        (if-not (identical? closed? (get-in desk [:delivery :closed?]))
          result
          (let [changed @(::publications desk)]
            ;; Retirement before arming has already issued its final wake.
            (if @closed?
              result
              (if-let [basis (journal/read-basis desk)]
                ;; Local to this observation under admission. Only a full
                ;; workspace has the context and permissions to fill it.
                (assoc-in result [:bases closed?] (assoc basis ::activity (volatile! {})))
                (reduced {:pending changed})))))))
    {:bases {}} versions))

(defn- workspace-view [host actor desk cmd]
  ;; A worker may still be publishing or settling a Run. Wait only if
  ;; the journal commit overtook the fold. Even then, take just the pair
  ;; under the monitor and release it before projecting or linking Runs.
  (let [input (if (::defer desk)
                desk
                (let [basis (or (journal/read-basis desk)
                                (locking (:state desk)
                                  (require! (can? desk actor :read) :denied)
                                  (journal/read-basis desk)))]
                  (require! basis :unavailable)
                  (merge desk basis)))
        result (if (:compact cmd)
                 (do (require! (and (:anchor cmd) (not (or (:thread cmd) (:conversations cmd)))) :invalid)
                     (select-keys (conversation/window input (assoc cmd :actor actor :limit 1)) [:chat]))
                 (let [admin? (can? desk actor :admin)
                       reply (observe input (assoc cmd :actor actor :admin? admin?))
                       shared (::activity input)
                       activity (or (some-> shared deref (get actor))
                                    (let [view (capture-activity host actor input)]
                                      (when shared (vswap! shared assoc actor view))
                                      view))]
                   (if-let [render (::render reply)]
                     (assoc reply ::render #(merge (render) @activity))
                     (merge reply @activity))))]
    ;; Also covers direct and MCP callers without a desktop send check.
    (delivery/ensure-open! (:delivery desk))
    result))

(defn- wiki-destination [host actor room]
  (let [{:keys [catalog scope]} (directory-view host actor)
        id (native catalog room)]
    (require! (and id (not (get-in catalog [:rooms room :personal?]))) :denied)
    (assoc (select-keys (memory/admit catalog scope room [id :main] :propose)
                        [:generation :epoch :revision]) :memory id)))

(defn- busy?
  "Whether an agent works in the room. A workspace that waits for the next
   Run gets what the room can reach by then, see `agent-workspace`."
  [desk]
  (boolean (some-> desk :models :active deref)))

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

(def ^:private ^:dynamic *completions* nil)

(defn- collecting? []
  ;; Futures inherit bindings but must own their own completions.
  (identical? (:owner *completions*) (Thread/currentThread)))

(defn- after-admission! [finish]
  (if (collecting?)
    (vswap! (:calls *completions*) conj finish)
    (finish)))

(defn with-completions!
  "The caller owns the outer authorization fence inside f. Finish admitted
   work after f leaves the fence, before checking the session for delivery.
   Even a failed response must drain every admitted write."
  ([f] (with-completions! f {:error :unavailable}))
  ([f unavailable]
   (let [calls (volatile! [])
         failed? (volatile! false)
         result (try
                  (binding [*completions* {:calls calls :owner (Thread/currentThread)}] (f))
                  (finally
                    (doseq [finish @calls]
                      (try (finish)
                           (catch Exception _ (vreset! failed? true))))))]
     (if @failed? unavailable result))))

(defn- finish-opening! [host id]
  (after-admission! #(try (open-room! host id) (finally ((:notify! host))))))

(defn- narrows?
  "Whether a change to an attachment only takes rights away. That never waits
   for an agent: each of its operations checks the attachment again."
  [{:keys [organization]} {:keys [mode destination memory permission]}]
  (or (= "detach" mode)
      (let [order {:read 0 :propose 1 :write 2}
            now (organization/attached-level @organization (access/id destination) (access/id memory))]
        (boolean (and now (<= (order (directory/levels (or permission "read"))) (order now)))))))

(defn finish-erasures!
  "Erase what admins approved, or only `request`. What fails stays approved, and is tried
   again when the server starts or an admin approves it again. Not in the fence, as
   this waits for uploads."
  ([host] (run! (partial finish-erasures! host) (map :id (organization/erasures @(:organization host)))))
  ([{:keys [organization file-conn notify!]} request]
   (when-let [{:keys [memory oid decided-by]} (some #(when (and (= request (:id %)) (= :approved (:status %))) %)
                                                    (organization/erasures @organization))]
     (try (large/erase! (file-conn (str memory)) oid (str decided-by))
          (organization/erased! organization request)
          (catch Exception e
            (log/error ::erasure-failed "An approved file is not erased yet"
                       {:request request :reason (or (organization/reason e) (class e))}))
          (finally (notify!))))))

(defn- in-background! [f] (future (f)))

(declare invoke!)

(defn- large-file
  "What `args` name in a Memory that `actor` can read, for a request to erase it."
  [host actor args known?]
  (let [{:keys [error document]} (invoke! host actor :files (assoc (select-keys args [:room :memory :generation :path :revision]) :download true))
        {:keys [oid size state]} (:large document)]
    (require! (nil? error) error)
    (require! oid :invalid)
    (require! (or known? (nil? state)) (or state :missing))
    {:oid oid :size size}))

(defn- organize!
  "Change people, rooms or Memories. The organization authorizes and records
   the command. Opening a room takes a while, so do that after leaving the
   fence. Nobody sees the room before it is open."
  [{:keys [organization fence notify!] :as host} actor op args]
  (try
    (let [[_ action props required] (get (catalog) op)
          {:keys [id token had]}
          (locking fence
            (require! (can? host actor action) :denied)
            (require! (contract/valid? (contract/object props required) args) :invalid)
            (require! (or (not= op :set-default-model) (some #{(:route args)} (cons "off" (:routes host)))) :invalid)
            (require! (or (not= op :set-programs) (programs/offered? @organization args)) :invalid)
            ;; whether owners may choose any site is for the organization to say
            (require! (or (not= op :set-network) (= "any" (:reach args)) (some #{(:reach args)} (programs/networks @organization))) :invalid)
            (require! (or (not= op :transfer) (not= (some? (:room args)) (some? (:memory args)))) :invalid)
            (let [known? (organization/receipt? @organization (access/id (:command args)))
                  had (when (= op :set-programs) (organization/image @organization (access/id (:room args))))
                  cmd (cond-> (assoc args :op op)
                        (= op :ask-erasure) (merge (large-file host actor args known?)))
                  token (when (and (#{:add-person :invite :create-token} op) (not known?)) (organization/secret))]
              ;; A Run keeps the mounts that it began with. Let it finish before
              ;; giving the room more to reach.
              (when (and (= op :link-memory) (not= "default" (:mode args)) (not known?) (not (narrows? host args)))
                (when-let [desk ((:lookup host) (:destination args))]
                  (require! (not (and (can? desk actor :read) (busy? desk))) :busy)))
              (let [id (organization/change! organization (access/id actor)
                         (cond-> (directory/request cmd)
                           (and token (= :create-token op)) (merge (access-token token (:days args)))
                           (and token (not= :create-token op)) (assoc :invite (invitation token))))]
                (when (#{:set-status :remove-member :transfer} op)
                  ;; This fence also orders launch!. A Run may finish while
                  ;; we inspect it, so recheck any candidate under its monitor.
                  (doseq [desk (vals ((:desks host))) :when (busy? desk)]
                    (turn/stop-unentitled! desk)))
                (when (and (= :transfer op) (:room args))
                  (some-> ((:lookup host) (:room args)) turn/change-hands!))
                {:id id :token token :had had})))]
      (try
        (case op
          :create-room (finish-opening! host id)
          :decide-erasure (in-background! #(finish-erasures! host id))
          :add-person (finish-opening! host (organization/home @organization id))
          :set-room-memory (run! limit-memory! (if-let [room (:room args)]
                                                 (keep (:lookup host) [room])
                                                 (vals ((:desks host)))))
          (:set-programs :allow-programs)
          (doseq [desk (if-let [room (:room args)] (keep (:lookup host) [room]) (vals ((:desks host))))]
            ;; what runs has the files of the image that it started with
            (when-not (and (programs/runs? desk) (or (nil? had) (= had (:id (programs/image desk)))))
              (programs/end! desk))
            (limit-memory! desk))
          nil)
        (finally (when-not (#{:create-room :add-person} op) (notify!))))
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
      (when (and mine? (= op :recover))
        (when-let [id (case op-name
                       :create-room result
                       :add-person (organization/home @organization result)
                       nil)]
          (when-not ((:lookup host) (str id))
            (finish-opening! host id))))
      {:recorded mine?})
    (catch Exception _ {:error :unavailable})))

(defn- do-allowed!
  "Do what a Run asked for, as far as the owner allowed it before. What is
   refused stays a question to the people in the room."
  [host room run]
  (when-let [{:keys [owner] :as desk} (room-host host room)]
    (doseq [{:keys [id] :as request} (requests/waiting desk run) :when (requests/allowed? desk request)]
      (invoke! (assoc host ::allowed true) owner :answer-request {:room room :request id :answer "do" :command (str (random-uuid))}))))

(defn- model-version [state agent]
  [(:agent-version state) (:model-version state) (get-in state [:roster agent :session])])

(defn- capture-model
  "Pin ordinary requests under the same locks as admission. Replays and
   special workflows go straight to the existing handler."
  [{:keys [organization existing-memory lookup]} actor op {:keys [room agent command] :as args}]
  (let [[_ action props required] (get (catalog) op)]
    (when (and existing-memory (:text args) (not (some args [:review :activation :messages :workflow]))
               (contract/valid? (contract/object props required) args))
      (when-let [{:keys [state models control] :as desk} (lookup room)]
        (locking state
          (when (and models (can? desk actor action) (access/asks? desk actor agent)
                     (not (get-in @state [:receipts command]))
                     (not @(:active models)) (not @(:blocked? models)))
            (when-let [basis (journal/read-basis desk)]
              (let [db @organization
                    control-id (:id control)
                    turn (assoc (select-keys args [:agent :thread :unaddressed])
                                :endpoint (get-in @state [:roster agent :actor]))]
                {:db db :state state :assignment (model-version @state agent)
                 ::read (fn []
                          (let [snapshot (access/describe
                                          (assoc basis :organization (delay db) :room-id room
                                                 :control {:id control-id}))]
                            (assoc (authority/prepare-catalog db snapshot actor room agent existing-memory)
                                   :basis basis :posts (room-evidence/snapshot snapshot turn))))}))))))))

(defn- current-inputs
  "Revalidate with both admission and the selected room held."
  [{:keys [organization existing-memory]} agent inputs {:keys [state]}]
  (let [db @organization]
    (require! (and (identical? state (:state inputs))
                   (= (organization/version (:db inputs)) (organization/version db))
                   (= (:assignment inputs) (model-version @state agent))) :stale)
    ;; A hold can replace the DB without changing the catalog. The
    ;; assignment, actor and all Memory roots still need their own checks.
    (cond-> (select-keys inputs [:basis :posts])
      (and (organization/same-view? (:db inputs) db)
           (every? (fn [[id root]] (and root (identical? root (some-> (existing-memory id) deref))))
                   (:roots inputs)))
      (assoc :catalog (:catalog inputs)))))

(defn- invoke-room! [host actor op args]
  ;; The fence orders every admission with changes to the organization. The
  ;; selected room owns its journal, receipts, policy and Dvergr message log.
  (locking (:fence host)
    (let [inputs (::model-inputs host)
          host (if inputs (dissoc host ::model-inputs) host)
          path-op? (or (contract/file-ops op) (= :document op))
          target (if (host-ops op) host (room-host host (:room args)))
          capture? (and (::bases host) (#{:workspace :calendar} op))
          basis (when capture? (get (::bases host) (get-in target [:delivery :closed?])))]
      (cond
        (or (nil? target) (and capture? (nil? basis)) (and (contains? args :room) (not (contract/room-ops op)))) {:error :denied}
        :else
        (let [room (:room args)
              wiki-grant (partial wiki-destination host actor room)
              context (cond-> (assoc target ::submission (::submission host))
                        (= op :post) (assoc :after-admission! after-admission!)
                        (= op :workspace) (assoc :workspace-view (partial workspace-view host actor))
                        basis (merge basis {::defer true})
                        (= op :calendar) (assoc :calendar-journal (partial calendar-journal host actor room)
                                              :room-events (:room-events host))
                        (#{:set-room-model :set-monitor :wiki-note :ask-model :model-context} op) (assoc :wiki-grant wiki-grant :wiki-room room)
                        (= :wiki-note op)
                        (assoc :prepare-note
                               (fn [{:keys [command message]} text]
                                 (let [{:keys [memory]} (wiki-grant)]
                                   (assoc (draft/new-note ((:file-conn host) memory) actor command message text) :memory memory))))
                        (= op :propose-file)
                        (assoc :prepare-suggestion (fn [{:keys [room memory generation] :as cmd}]
                                           (let [{:keys [catalog scope]} (directory-view host actor)
                                                 grant (memory/admit catalog scope room [memory :main] :propose)]
                                             (require! (= generation (:generation grant)) :stale)
                                             (require! (not (get-in catalog [:rooms room :personal?])) :denied)
                                             #(assoc (draft/suggestion ((:file-conn host) memory) actor cmd) :memory memory))))
                        (#{:workspace :model-context :ask-model :source} op) (assoc :file-conn (:file-conn host))
                        (#{:model-context :ask-model} op)
                        (assoc :audience-note (when-let [note (:audience-note host)] (note room))
                               :read-source #(cited-file host actor room %)
                               :batch-basis! #(batch-basis (batch-authority host actor room %))
                               :draft-choices #(assessment/choices (:draft-checks host) room %)
                               :draft-check #(dissoc (assessment/resolve! (:draft-checks host) room %1 %2) :check))
                        (#{:agent-memories :model-context :ask-model} op)
                        (assoc :discover #(authority/agent-catalog host actor room %))
                        (= :ask-model op)
                        (assoc :wiki-cursor (::cursor host)
                               :measure! (partial assessment/measure! (partial invoke! host) (:draft-checks host) room)
                               :repair-from (::repair-from host)
                               :repair! (fn [from request]
                                          (invoke! (assoc host ::repair-from from) actor :ask-model
                                                   (assoc request :room room)))
                               :approved-summary (fn [memory item]
                                                   (let [s @(:state target)]
                                                     (when (= memory (get-in s [:turns (:last-run item) :maintenance :memory]))
                                                       (approved-summary host actor s item))))
                               :propose! (partial git-server/propose! host)
                               :copy-proposal! (partial branches/copy-files! (:branches host))
                               :workspace! (partial agent-workspace host room)
                               :do-allowed! (partial do-allowed! host room))
                        (= :answer-request op)
                        (assoc :allowed? (::allowed host)
                               :edit-memory (fn [memory generation]
                                              (let [{:keys [catalog scope]} (directory-view host actor)]
                                                (require! (= generation (:generation (memory/admit catalog scope room [memory :main] :decide))) :stale)
                                                ((:file-conn host) memory))))
                        (#{:post :ask-model :model-context} op)
                        (assoc :proposal #(git-server/in-room host actor room %)
                               :discuss! #(git-server/discuss! host (git-server/in-room host actor room %))))
              reply (if (or (= op :workspace) basis)
                      (execute! context actor op args)
                      (locking (or (:state target) (:fence host))
                        (execute! (cond-> context
                                    inputs (assoc :model-inputs (current-inputs host (:agent args) inputs target)))
                                  actor op args)))]
          (if (#{:wiki-history :message-history :run-history :file-history :model-run} op)
            (link-history host actor op args reply target)
            reply))))))

(defn slow?
  "Whether a command reads or merges whole trees, or commits to a branch. Call it
   outside the fence, which it enters by itself to check what the person may do
   and to publish."
  [op args]
  (or (#{:simulation-job :draft-trial} op) (contains? contract/proposal-ops op) (contains? #{:wiki-note :propose-file} op)
      (and (some? (:proposal args)) (contains? contract/file-ops op) (not= :file-receipt op))))

(defn prepare-views!
  "Bring what `requests` read of proposals up to date. Call it outside the fence,
   before `invoke!` reads them inside."
  [host actor requests]
  (doseq [[memory proposal] (distinct (map (juxt :memory :proposal) requests))
          :when (and (string? memory) (string? proposal) (parse-uuid proposal))]
    (try (git-server/prepare-view! host actor memory proposal)
         ;; Reading it says why.
         (catch clojure.lang.ExceptionInfo _ nil))))

(def ^:private draft-writes #{:edit-block :arrange-files :save-file :save-entity :run-action :install-crm :extend-crm :save-collection})

(defn- begun-title
  "What to call a draft after its first page."
  [conn path]
  (let [snapshot (atom @conn) revision (files/head snapshot)]
    (or (when (managed/record-id path)
          (get-in (collections/browse snapshot {:path path :compact true}) [:document :domain :record :title]))
        (draft/title path (files/source snapshot path revision)))))

(defn- draft-room
  "Those who decide cannot enter somebody's private room."
  [host actor room]
  (when-not (get-in (:catalog (directory-view host actor)) [:rooms room :personal?]) room))

(defn- may-draft! [host actor {:keys [room memory generation]}]
  (when room
    (let [{:keys [catalog scope]} (directory-view host actor)
          grant (memory/admit catalog scope room [memory :main] :propose)]
      (require! (= generation (:generation grant)) :stale))))

(defn- draft-operation!
  "Read or change files in a proposal or a new draft like those of the Memory."
  [host actor op {:keys [memory proposal path room] :as args}]
  (if (= :files op)
    (do (prepare-views! host actor [args])
        (invoke-room! host actor op args))
    (let [cmd (assoc (dissoc args :proposal) :op op)]
      (require! (and (draft-writes op) (not (#{"hide" "show"} (:kind args)))) :managed)
      (git-server/change! host actor
                          (cond-> (assoc args :room (draft-room host actor room)) (= "new" proposal) (dissoc :proposal))
                          #(may-draft! host actor args)
                          (fn [child]
                            (let [keep? (and (= :arrange-files op) (= "keep" (:kind args)))
                                  reply (when-not keep? (write-file! child actor cmd))
                                  path (or path (:destination (first (:files args))) (:path (first (:files args))))]
                              {:reply reply :keep? keep? :step (::actions/step (meta reply))
                               :title (or (:said reply) (if path (begun-title child path) "Changes"))}))))))

(defn- suggest!
  "Make a person's edit a proposal. The room checks it, then it is committed to a
   branch, then the room records it. An interrupted command can be repeated."
  [host actor op args]
  (let [{:keys [plan] :as reply} (invoke-room! host actor op args)]
    (if-not plan
      reply
      (let [{:keys [memory]} plan
            {:keys [id]} (git-server/propose! host actor memory (assoc plan :room (:room args)))]
        (require! id :invalid)
        (invoke-room! (assoc host ::submission {:proposal id :memory memory}) actor op args)))))

(defn- trial-card [host actor {:keys [room] :as origin}]
  (when-let [desk (room-host host room)]
    (when (can? desk actor :read)
      (steps/trial desk actor origin))))

(defn- draft-trial! [host actor {:keys [room] :as args}]
  (let [origin (dissoc args :command)
        allowed! (fn []
                   (may-draft! host actor args)
                   (or (trial-card host actor origin) (require! false :denied)))
        {:keys [action text revision]} (get-in (locking (:fence host) (allowed!)) [:trial :decision])]
    (git-server/change! host actor
                        (assoc args :room (draft-room host actor room) :basis revision)
                        allowed!
                        (fn [child]
                          (let [reply (actions/run! child actor
                                                    {:command (:command args) :basis revision :action action :text text :op :run-action})]
                            {:reply reply :title (:said reply)
                             :step (assoc (::actions/step (meta reply)) :origin origin)})))))

(defn- with-trial [host actor reply]
  ;; The proposal can outlive the reader's right to see the Run.
  (if-let [origin (get-in reply [:proposal :origin])]
    (let [{:keys [trial alternatives]} (locking (:fence host) (trial-card host actor origin))]
      (update reply :proposal #(cond-> (dissoc % :origin)
                                 trial (assoc :trial (assoc trial :run (:run origin) :room (:room origin))
                                              :alternatives alternatives))))
    reply))

(defn- proposal-operation! [host actor op args]
  (try
    (let [[_ _ props required] (get (catalog) op)]
      (require! (contract/valid? (contract/object props required) args) :invalid)
      (case op
        :draft-trial (draft-trial! host actor args)
        :simulation-job (simulation-job! host actor args)
        :read-proposal
        (let [{:keys [proposal] :as reply} (with-trial host actor (git-server/read! host actor args))
              {:keys [manage-agents? room shown version]} proposal
              offers (when (and manage-agents? room (= (:number shown) version))
                       (assessment/choices (:draft-checks host) room proposal))]
          (cond-> reply (seq offers) (assoc-in [:proposal :evaluations] offers)))
        :save-draft
        (git-server/save-draft! host actor (assoc args :room (draft-room host actor (:room args))) #(may-draft! host actor args))
        :decide-proposal (git-server/decide! host actor args)
        (:wiki-note :propose-file) (suggest! host actor op args)
        (draft-operation! host actor op args)))
    (catch Exception e
      (or (some->> (not-empty (select-keys (ex-data e) [:reason :problem])) (#(set/rename-keys % {:reason :error})))
          (do (log/error ::proposal-failed "A proposal command failed" {:op op :error (ex-message e)})
              {:error :unavailable})))))

(defn invoke-model!
  "Prepare immutable conversation and Memory reads before admitting an
   interactive request. The caller checks its session under the fence.
   Nothing is reserved, published or launched in the preparation phase."
  [{:keys [fence ^java.util.concurrent.Semaphore model-preparations] :as host} actor op args active?]
  (try
    (let [result (locking fence
                   (require! (and (#{:ask-model :model-context} op) (active?)) :denied)
                   (or (capture-model host actor op args) (invoke! host actor op args)))]
      (if-let [read! (::read result)]
        (do
          (require! (.tryAcquire model-preparations) :busy)
          (try
            (let [inputs (merge (dissoc result ::read) (read!))]
              (locking fence
                (require! (active?) :denied)
                (invoke! (assoc host ::model-inputs inputs) actor op args)))
            (finally (.release model-preparations))))
        result))
    (catch Exception e (operation-error e))))

(defn invoke! [host actor op args]
  (cond
    (not (and (map? args) (get (catalog) op) (can? host actor :signed-in))) {:error :denied}
    (and (some #{:command} (last (get (catalog) op))) (not (contract/always-ops op)) (large/full? (:organization host))) {:error :space}
    (contract/organization-ops op) (organize! host actor op args)
    (slow? op args) (proposal-operation! host actor op args)
    (and (#{:receipt :recover} op) (nil? (:room args)))
    (if (contract/valid? (contract/object {:command contract/id-field} [:command]) args)
      (recover! host actor op args)
      {:error :invalid})
    (and (= op :post) (not (collecting?))) (with-completions! #(invoke-room! host actor op args))
    :else (invoke-room! host actor op args)))

(defn render-view
  "Finish a captured calendar or workspace before compaction and the final delivery check."
  [view]
  (if-let [render (::render view)]
    (try (merge (dissoc view ::render) (render))
         (catch Exception e (operation-error e)))
    view))

(defn- draft-revision
  "The revision that `actor` sees of the draft or proposal that `cmd` names, or the `:error`."
  [host actor cmd]
  (invoke! host actor :files (assoc (select-keys cmd [:room :memory :generation :proposal]) :folder "/")))

(defn may-upload?
  "`{}` if `actor` can save a file of this size with `cmd` now, or else the `:error`. Says
   it before all of the file is sent. One that they already saved is sent again, as
   only that shows whether it is the same."
  [{:keys [fence file-conn] :as host} actor {:keys [memory basis path create-only proposal] :as cmd} size]
  (try
    (let [{:keys [error recorded]} (locking fence (invoke! host actor :file-receipt (select-keys cmd [:room :memory :generation :command])))
          error (or error (when proposal
                            (locking fence (may-draft! host actor cmd))
                            (:error (draft-revision host actor cmd))))
          conn (when-not error (file-conn memory))]
      (cond
        error {:error error}
        ;; A new file replaces nothing that somebody else saved. A draft is looked at when it changes.
        (not (or recorded create-only proposal (= basis (files/head conn)))) {:error :stale}
        :else (do (files/large-path! path) (large/room! conn size) {})))
    (catch clojure.lang.ExceptionInfo e {:error (or (:reason (ex-data e)) :unavailable)})))

(defn upload!
  "Save a large file with the command `:save-file` without its contents, which are the
   `size` bytes of `in`. They arrive outside the fence, so everything is checked again
   once they are there, and that they are `still?` signed in. Then a new file goes onto what others saved in the meantime. What
   is refused stays in the store until it is erased."
  [{:keys [fence file-conn] :as host} actor {:keys [memory create-only proposal] :as cmd} in size still?]
  (let [{:keys [error]} (may-upload? host actor cmd size)]
    (if error
      {:error error}
      (try
        (let [conn (file-conn memory) file (large/put! conn in size)
              save! (fn [head]
                      (if (still?)
                        (invoke! host actor :save-file (cond-> (vary-meta cmd assoc ::files/large file) create-only (assoc :basis head)))
                        {:error :denied}))]
          (if proposal
            ;; A draft enters the fence by itself.
            (save! (:revision (draft-revision host actor cmd)))
            (locking fence (save! (files/head conn)))))
        (catch clojure.lang.ExceptionInfo e {:error (or (:reason (ex-data e)) :unavailable)})))))

;; Files that a chat outside of Simmis brings into a room and takes out of it. For the host only.

(defn- memory-of
  "The Memory of a room that `chosen?` picks from those that this person has there."
  [host actor room chosen?]
  (some #(when (= room (:id %)) (first (filter chosen? (:memories %)))) (:directory (directory/describe (directory/view host actor)))))

(defn- free-path [conn path]
  (let [;; Also the names of folders
        taken? (into #{} (comp (map (comp str/lower-case :path)) (mapcat #(reductions (fn [a b] (str a "/" b)) (str/split % #"/")))) (:files (files/tree conn)))
        [_ base extension] (re-matches #"(?s)(.*?)(\.[^./]+)?" path)]
    (first (remove (comp taken? str/lower-case) (cons path (map #(str base " " % extension) (iterate inc 2)))))))

(defn place-file
  "What `keep-file!` is going to do with these bytes, for the owner of the room: the `:memory`, which is that of the attachments of
   the room, or its own if they could not hide files in the other one, and of a file beside the history its `:digest`, and that it is `:new?` if the Memory never had it. Write this
   down first, as nobody can tell afterwards."
  [{:keys [file-conn organization] :as host} owner {:keys [room path bytes]}]
  (let [can-hide? #(access/memory-can? host owner :hide (:id %))
        own (str (organization/own-memory @organization (parse-uuid room)))
        {memory :id :keys [permission]} (or (memory-of host owner room (every-pred :default? can-hide?)) (memory-of host owner room #(= own (:id %))))]
    (cond
      (not= "write" permission) {:error :denied}
      (or (office/office? path) (and (not (files/binary? path)) (some? (files/decode bytes)))) {:memory memory}
      :else (let [digest (.formatHex (java.util.HexFormat/of) (.digest (java.security.MessageDigest/getInstance "SHA-256") bytes))]
              {:memory memory :digest digest :new? (nil? (some-> (large/store (file-conn memory) false) (lfs-store/info digest)))}))))

(defn keep-file!
  "Save the bytes of a file where `place-file` said, with the rights of the owner of the room, who let others bring files,
   and by its `author`, near `path` if that is taken. Documents and texts are ordinary files, so that people and assistants can work with them.
   Others go beside the history, however small they are, so that they can be erased. Asks `still?` under the fence whether it is still
   wanted. Answers the `:path` and a `:link` for a message."
  [{:keys [fence file-conn] :as host} owner {:keys [room author command path memory digest still? ^bytes bytes]}]
  (let [{:keys [generation permission]} (memory-of host owner room #(= memory (:id %)))]
    (if (not= "write" permission)
      {:error :denied}
      (let [conn (file-conn memory)
            cmd (with-meta {:room room :memory memory :generation generation :command command :path (free-path conn path) :create-only true}
                  {::files/author (files/author conn author)})
            {:keys [error receipt]}
            (cond
              ;; It was saved before an interruption.
              (files/saved-revision conn command) {:receipt {:path (files/saved-path conn command)}}
              digest (upload! host owner cmd (java.io.ByteArrayInputStream. bytes) (alength bytes) still?)
              :else (locking fence
                      (if (still?)
                        (invoke! host owner :save-file (assoc cmd :basis (files/head conn) :base64 (.encodeToString (java.util.Base64/getEncoder) bytes)))
                        {:error :denied})))]
        (if error
          {:error error}
          {:path (:path receipt)
           :link (str "simmis:memory/" memory "/" generation "/" (files/saved-revision conn command) "/"
                      (str/replace (java.net.URLEncoder/encode ^String (:path receipt) "UTF-8") "+" "%20"))})))))

(defn forget-file!
  "Take away what `keep-file!` saved with these commands, for the owner of the room. A
   `:new?` file beside the history is erased for good. Others are deleted and hidden in all versions, also as
   others changed them. Something else
   that has the same name by now stays, under another one if need be."
  [{:keys [fence file-conn] :as host} owner {:keys [room memory digest new? command page]}]
  (try
    (let [{:keys [generation]} (memory-of host owner room #(= memory (:id %)))
          where (if generation {:room room :generation generation} {:generation directory/owned-generation})
          _ (require! (access/memory-can? host owner :hide memory) :denied)
          conn (file-conn memory)
          arrange! (fn [kind file]
                     (let [{:keys [error]} (invoke! host owner :arrange-files (merge where {:memory memory :kind kind :files [file] :command (str (random-uuid)) :basis (files/head conn)}))]
                       (require! (nil? error) error)))]
      (doseq [[id digest erase?] [[command digest new?] [page]] :when (and id (files/saved-revision conn id))]
        (locking fence
          (let [path (files/saved-path conn id) revision (files/head conn)
                ;; A folder can have that name by now.
                there? (some #(or (= path %) (str/starts-with? % (str path "/"))) (map :path (:files (files/tree conn))))
                other? (and there? (if digest
                                     (not= digest (:oid (large/pointer (repo/read-at conn (parse-uuid revision) path))))
                                     (files/replaced? conn id path)))]
            (cond
              (not erase?) (do (when other? (arrange! "move" {:path path :destination (free-path conn path)}))
                               (arrange! "hide" {:path path}))
              (and there? (not other?)) (arrange! "delete" {:path path})))))
      ;; Its bytes can be there without a revision that names them.
      (when (and new? (some-> (large/store conn false) (lfs-store/info digest))) (large/erase! conn digest owner))
      {})
    (catch clojure.lang.ExceptionInfo e {:error (or (:reason (ex-data e)) :unavailable)})))

(defn fetch
  "A file as a browser gets it by itself: its `:path` with its `:base64` or, of a large
   one, its `:oid` and the `:store` that has it. `target` is that of `:files` or, with a
   `:side`, of `:read-proposal`. Nil if `actor` may not read it or it is not here."
  [{:keys [fence file-conn] :as host} actor {:keys [proposal side memory] :as target}]
  (let [{:keys [document]} (cond
                             side (invoke! host actor :read-proposal target)
                             proposal (invoke! host actor :files (assoc target :download true))
                             :else (locking fence (invoke! host actor :files (assoc target :download true))))
        {:keys [oid state]} (:large document)]
    (cond (nil? document) nil
          (nil? oid) document
          (nil? state) {:path (:path document) :oid oid :store (large/store (file-conn memory) false)})))

(defn kept-file
  "The `:store` and `:oid` of a file beside the history that `keep-file!` saved, or nil if this person
   cannot read it, or something else is there by now."
  [host actor {:keys [room memory path digest]}]
  (when-let [{:keys [generation]} (memory-of host actor room #(= memory (:id %)))]
    (let [{:keys [oid] :as found} (fetch host actor {:room room :memory memory :generation generation :path path})]
      (when (and oid (= oid digest)) found))))

(defn linked-file
  "The file that a link in a message of a room names, as this person can read it there now: its
   `:name`, `:size` and a function `:open` for its bytes. Nil if they cannot."
  [host actor room link]
  (when-let [[_ memory generation revision path] (re-matches #"simmis:memory/([a-z0-9-]{1,64})/([0-9]{1,9})/([0-9a-f-]{36})/([^\s]+)" link)]
    (let [path (try (java.net.URLDecoder/decode ^String (str/replace path "+" "%2B") "UTF-8") (catch IllegalArgumentException _ nil))
          {:keys [base64 store oid]} (when path (fetch host actor {:room room :memory memory :generation (parse-long generation) :revision revision :path path}))
          bytes (when base64 (.decode (java.util.Base64/getDecoder) ^String base64))]
      (cond
        bytes {:name (last (str/split path #"/")) :size (alength bytes) :open #(java.io.ByteArrayInputStream. bytes)}
        oid {:name (last (str/split path #"/")) :size (:size (lfs-store/info store oid)) :open #(lfs-store/open-stream store oid)}))))

(defn kept-bytes [host actor row]
  (when-let [{:keys [store oid]} (kept-file host actor row)]
    (with-open [in ^java.io.InputStream (lfs-store/open-stream store oid)] (.readAllBytes in))))

(defn- observe-experiment! [host parked [room desk {:keys [run batch-basis] :as turn}]]
  (try
    (let [call (partial invoke! (assoc host ::batch-basis batch-basis))
          measure! (partial assessment/measure! call (:draft-checks host) room)
          result (turn/record-measurement! (assoc desk :measure! measure!) turn)]
      (cond-> parked (= :batch-stopped (:phase result)) (conj run)))
    (catch Exception e
      (log/error ::experiment-stopped "Experiment journal needs recovery"
                 {:run run :error (ex-message e)})
      (conj parked run))))

(defn with-experiment-supervision
  "One observer for the instance. The room journal supplies pending claims,
   the batch store owns samples. Park a stopped job until an explicit resume
   or reopen. Drain the observer before closing either store."
  [{:keys [desks batches] :as host} serve]
  (let [stop (promise)
        worker
        (future
          (loop [last-resume nil parked #{}]
            (let [resume @(:resumes batches)
                  parked (if (= last-resume resume) parked #{})
                  pending (for [[room desk] (desks)
                                :let [s @(:state desk)]
                                run (:experiments s)
                                :while (not (realized? stop))
                                :when (not (parked run))]
                            [room desk (get-in s [:turns run])])
                  paused (reduce (partial observe-experiment! host) parked pending)]
              (when-not (deref stop 1000 false) (recur resume paused)))))]
    (try (serve host)
         (finally (deliver stop true) @worker))))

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
            (or (maintenance/waiting s (:models desk)
                                     #(= :open (:status (branches/row (:branches root) (:memory destination) %))) plan)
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
  [control {:keys [organization notify! drive-wiki!] :as config} serve]
  (let [{room-id :id memory :memory home? :home?} (:room config)
        conn (room-store/room-connection control)
        workflow (hasch/uuid [::workspace])]
    (journal/install! conn)
    (conversation/install-time-index! conn)
    (agents/install! conn)
    (own/install! conn)
    (let [ticket (own/acquire! conn workflow (hasch/uuid [::workspace 1]) (own/active @conn workflow)
                               {:track-dependencies conversation/page-tracking})
          state (atom initial)
          delivery (delivery/owner state)
          desk (access/describe
                {::publications (journal/publications state delivery)
                 :screens (:screens config) :fence (:fence config) :drive-wiki! drive-wiki! :monitor-service (atom nil) :organization organization
                 :post-slots (java.util.concurrent.Semaphore. 64)
                 :room-id room-id :native-id memory :history-pages (atom []) :latest-page (volatile! (atom nil)) :member-list (atom nil) :delivery delivery
                 :projection (fn [s row] (concat (agents/projection s row) (conversation/change-tx conn s row))) :ticket ticket :workflow workflow :conn conn
                 :notebook (atom {}) :evaluation (atom {})})]
      (try
        (reset! state (reduce fold initial (journal/events desk)))
        (let [models (turn/open! control notify! home?)
              guide (speaker/open! control)
              host (assoc desk :guide guide :control control
                          :models models :state state :notify! notify!)]
          (try
            (limit-memory! host)
            (when-let [live (:live-call @state)]
              (call-event! host live :finished {}))
            ;; A share does not outlive the server. It ended about when its last picture was taken.
            (doseq [[share {:keys [start end]}] (:shares @state) :when (not end)]
              (finish-share! host (:screens config) share
                             (or (peek (screens/pictures (:screens config) room-id share)) start)))
            (turn/recover! host)
            (automation/recover-posts! host)
            (run! (partial conversation/issue! host) (vals (:issues @state)))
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
        (finally
          (conversation/invalidate-latest! desk)
          (delivery/close! delivery #(journal/release! desk)))))))
