(ns is.simm.desktop.operations
  "One local workspace. The supervisor binds subjects and the intake owner.
   Clients cannot select a tenant, wallet, interpreter, source or writer."
  (:require [clojure.java.io :as io]
            [jsonista.core :as json]
            [clojure.string :as str]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.participant :as participant]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.conversation :as conversation]
            [is.simm.desktop.collections :as collections]
            [is.simm.desktop.block-editor :as block-editor]
            [is.simm.desktop.draft :as draft]
            [is.simm.desktop.notebook :as notebook]
            [is.simm.desktop.evaluation :as evaluation]
            [dvergr.agent.run :as run]
            [dvergr.room.delivery :as delivery]
            [dvergr.resource :as r]
            [dvergr.room.ownership :as own]
            [hasch.core :as hasch]
            [is.simm.desktop.directory :as directory]
            [is.simm.desktop.discovery :as discovery]
            [is.simm.desktop.memory-fs :as memory-fs]
            [is.simm.desktop.memory-tools :as memory-tools]
            [dvergr.agent.workspace :as ws]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.bootstrap :as bootstrap]
            [is.simm.desktop.speaker :as speaker]
            [is.simm.memory :as memory]
            [is.simm.intake.host :as intake]
            [is.simm.rooms.journal :as journal]))

(def text-field {:type "string" :minLength 1 :maxLength 4000})
(def id-field {:type "string" :format "uuid"})
(defn object [properties required]
  {:type "object" :properties properties :required required :additionalProperties false})

(def study
  (json/read-value (io/resource "is/simm/desktop/warehouse.json")
                   (json/object-mapper {:decode-key-fn true})))

(defn- evidence [{:keys [scenario budget study-id]}]
  (when (= study-id (:sha256 study))
    (first (for [s (:states study) :when (= scenario (:name s))
                 p (:plans s) :when (== budget (:budget p))]
             (assoc p :baseline (:reference-budget s) :draws (:draws study))))))

(def directory-ops #{:create-room :create-memory :link-memory})
(def file-ops #{:evaluate :files :knowledge :edit-block :save-file :file-receipt :save-entity :install-crm :extend-crm :save-collection})
(def file-fields {:memory text-field :generation {:type "integer" :minimum 1}})
(def file-selector (assoc file-fields :revision text-field :db-commit id-field
                          :as-of {:type "integer" :minimum 0}))
(def collection-command (assoc file-fields :path text-field :command id-field :basis text-field))
(def create-fields {:command id-field :parent text-field :title (assoc text-field :maxLength 80)
                    :basis {:type "integer" :minimum 0}})

(def model-fields {:agent id-field :route text-field :direct id-field
                   :text text-field :message id-field :continue-from id-field :citation text-field})

(def ^:private operations
  {:create-room ["Create a private room with its own Memory. Optional parent groups rooms without sharing access." :admin
                 create-fields [:command :title :basis]]
   :create-memory ["Create a private standalone Memory. An optional parent Memory groups it." :admin
                   create-fields [:command :title :basis]]
   :knowledge ["Read one Markdown outline and its outgoing references at a published revision. Supply path or explicit page/block identity. Select at most one Geschichte revision, Datahike db-commit or as-of (inclusive Unix milliseconds)." :read
               (assoc file-selector :path text-field :identity id-field) [:memory :generation]]
   :files ["Read a Memory tree, optional Markdown file and revision history. Select revision, db-commit or as-of (Unix milliseconds), locate a block by UUID. Folder (/ for root) or search returns 100 path entries per page without bodies. Open a Types file to list entities, optionally filtered by property and equals. Use as-type to preview a page form, focused for linked entries. Omit room for direct ownership." :read
           (assoc file-selector :path text-field :if-head text-field
                  :as-type text-field :property text-field :equals text-field
                  :locate id-field :block-id id-field :editing-roles text-field :reference-search (assoc text-field :maxLength 100)
                  :focused {:type "boolean"} :folder text-field :search (assoc text-field :maxLength 128) :after-path text-field) [:memory :generation]]
   :install-crm ["Install the contact and matter vocabulary at Schema/managed.edn in this Memory." :admin
                 collection-command [:memory :generation :path :command :basis]]
   :extend-crm ["Add a derived role or optional property to as-type at Schema/managed.edn. Property is a lowercase slug. A ref requires a target role." :admin
                (assoc collection-command :as-type text-field :property text-field
                       :kind {:type "string" :enum ["role" "text" "integer" "ref"]} :target text-field)
                [:memory :generation :path :command :basis :as-type :property :kind]]
   :save-entity ["Save Entities/<uuid>.md. Text is JSON containing roles (names), values (field UUID to string or string array, references use entity UUIDs), and body (Markdown). Get fields from Schema/managed.edn." :admin
                 (assoc collection-command :text (assoc text-field :maxLength 32768))
                 [:memory :generation :path :command :basis :text]]
   :save-collection ["Save a named table as Collections/<name>.edn with a role and optional exact property match." :admin
                     (assoc collection-command :as-type text-field :property text-field :equals text-field)
                     [:memory :generation :path :command :basis :as-type]]
   :evaluate ["Evaluate an exact saved Clojure unit in your private Room SCI session. Use the unit ID returned by files." :admin
              (assoc collection-command :unit id-field) [:room :memory :generation :path :basis :unit :command]]
   :repl ["Run scratch Clojure privately or supply agent to change its live SCI session. With agent, optionally delegate one attached file by pinned simmis:memory citation for (simmis.memory/input). Add draft=true to fork this assignment and stage an edit to that current Markdown note with (simmis.memory/save! text). Inspect execution before adoption. For a proposal set command to its Run ID, agent to the assignment, text to the exact expression and decision to approved or rejected. Receipts are private." :admin
          {:text text-field :command id-field :agent id-field :citation text-field :draft {:type "boolean"} :decision {:type "string" :enum ["approved" "rejected"]}} [:room :text :command]]
   :adopt-draft ["Publish your reviewed assignment draft. Supply the original execution command. Refuses stale content or authority." :admin
                 {:command id-field} [:room :command]]
   :execution ["Read your own execution receipt without starting work. With adoption=true, check only for a published draft." :admin {:command id-field :adoption {:type "boolean"}} [:command]]
   :preview-markdown ["Parse unsaved Markdown into inline editor sections without reading or publishing files." :read
                      {:path (assoc text-field :maxLength 512) :text (assoc text-field :maxLength 32768 :minLength 0)}
                      [:path :text]]
   :edit-block ["Promote a section by UTF-16 position, move identity to destination (optional before UUID), rename an ordinary Markdown file to destination, or set properties using the managed record JSON with empty body. Supply the observed Memory basis." :admin
                (assoc collection-command :kind {:type "string" :enum ["promote" "move" "rename" "properties"]}
                       :position {:type "integer" :minimum 0} :identity id-field :before id-field
                       :destination text-field :text (assoc text-field :maxLength 32768))
                [:memory :generation :path :kind :command :basis]]
   :save-file ["Commit a Markdown or text source file to an owned or native Memory at the observed revision." :admin
               (assoc file-fields :path text-field :inline {:type "boolean"} :text (assoc text-field :maxLength 32768 :minLength 0)
                      :command id-field :basis text-field) [:memory :generation :path :text :command :basis]]
   :file-receipt ["Check a file command after interruption." :admin
                  (assoc file-fields :command id-field) [:memory :generation :command]]
   :program ["Read the room's active local Guide program and grants." :admin {} []]
   :install-checklist ["Set the room's @guide check workflow. Text contains one to twelve space-separated field keys." :admin
                       {:command id-field :text (assoc text-field :maxLength 240) :basis {:type "integer" :minimum 0}}
                       [:command :basis :text]]
   :set-guide ["Enable or pause the bundled Guide at its observed version." :admin
               {:command id-field :enabled {:type "boolean"} :basis {:type "integer" :minimum 0}}
               [:command :enabled :basis]]
   :source ["Inspect the installed room starter or read a pinned file. Source is inert." :admin
            {:path text-field :revision text-field} []]
   :link-memory ["Attach read-only, detach or select a private room's default Memory. The room's agents may read an attached Memory and send what they read, including its title and folder names, to their model provider." :admin
                 {:command id-field :destination text-field :memory text-field
                  :mode {:type "string" :enum ["attach" "detach" "default"]}
                  :basis {:type "integer" :minimum 0}} [:command :destination :memory :mode :basis]]
   :document ["Read a checklist via a current room attachment." :read
              {:memory text-field :generation {:type "integer" :minimum 1}} [:room :memory :generation]]
   :list ["Observe enquiries and their history." :read {:after {:type "integer" :minimum 0}} []]
   :assess ["Submit a fictional enquiry or a correction for metered assessment." :assess
            {:event id-field :case id-field :revision id-field
             :fields (object (zipmap [:name :contact :summary] (repeat (assoc text-field :minLength 0))) [])} [:event :fields]]
   :decide ["Record a human intake decision. No mail is sent." :decide
            {:command id-field :case id-field :revision id-field
             :decision {:type "string" :enum ["approved" "rejected"]}} [:command :case :revision :decision]]
   :workspace ["Read the team conversation, checklist, proposals and evidence." :read {:before id-field :anchor id-field :execution id-field :thread id-field :limit {:type "integer" :minimum 1 :maximum 200}} []]
   :recover ["Resume your recorded room creation or local addressed post after interruption." :contribute
             {:command id-field} [:command]]
   :receipt ["Check your own team command after an interruption." :read {:command id-field} [:command]]
   :ask-model ["Authorize one model dispatch. Supply text OR message (your contextual invitation). Optional continue-from sends up to eight prior complete turns, citation sends the exact native Memory file at a simmis:memory URI. Luna shares these inputs with Codex." :admin
               (assoc model-fields :command id-field :context-digest id-field) [:command :agent :route]]
   :agent-memories ["List the attached Memories an agent assignment can find in this room: rights, operations and bounded summaries, never page titles. Its model context receives only ids, offered rights and counts." :admin
                    {:agent id-field} [:agent]]
   :model-context ["Preview an ask-model request without spending or posting. Returns context counts, source proof and history IDs. Pass context.digest as context-digest to pin the request." :admin
                   model-fields [:agent :route]]
   :stop-model ["Request cancellation of the active Studio Run. Poll model-run until terminal." :admin
                {:command id-field :run id-field} [:command :run]]
   :model-run ["Read a Studio Run and its settlement by id." :admin {:run id-field} [:run]]
   :add-agent ["Add an owner-defined local agent to this room. Handle omits @. Use workspace agent-version as basis." :manage-agents
               {:command id-field :basis {:type "integer" :minimum 0}
                :name (assoc text-field :maxLength 48) :handle (assoc text-field :maxLength 31)
                :persona {:type "string" :enum agents/personas} :policy {:type "string" :enum agents/policies}}
               [:command :basis :name :handle :persona :policy]]
   :set-agent ["Set policy, pause or remove an assignment. With contextual policy set route to a workspace model for direct mentions, or off to clear it. Changing route or room instructions starts a fresh conversation. Empty instructions restores template defaults." :manage-agents
               {:command id-field :basis {:type "integer" :minimum 0} :agent id-field
                :proposals {:type "boolean"} :instructions (assoc text-field :minLength 0 :maxLength 1500)
                :route text-field :policy {:type "string" :enum (into agents/policies ["pause" "remove"])}}
               [:command :basis :agent :policy]]
   :post ["Post or reply. Mention @handle or use /ask @handle for a manual agent. Start with @guide for local help." :contribute {:command id-field :text text-field :reply id-field} [:command :text]]
   :propose ["Propose a complete replacement for the current checklist." :contribute
             {:command id-field :text text-field :basis {:type "integer" :minimum 0}} [:command :text :basis]]
   :benchmark ["Start or resume one offline campaign comparison in studio. Poll scorecard or benchmark-receipt." :admin {:command id-field} [:command]]
   :scorecard ["Read a retained Studio comparison and nested evidence. Omit id for latest." :admin {:id id-field} []]
   :benchmark-receipt ["Resolve an exact Studio benchmark command without executing it." :admin {:command id-field} [:command]]
   :study ["Read the recorded synthetic warehouse study." :read {} []]
   :experiment ["Save a candidate from the study, optionally branching from a prior candidate." :contribute
                {:command id-field :study-id text-field :parent id-field
                 :scenario {:type "string" :enum (mapv :name (:states study))}
                 :budget {:type "integer" :minimum 0}} [:command :study-id :scenario :budget]]
   :resolve ["Approve or reject a pending proposal. No campaign is launched." :decide
             {:command id-field :proposal id-field :decision {:type "string" :enum ["approved" "rejected"]}}
             [:command :proposal :decision]]
   :import ["Assess the pinned synthetic email once." :assess {} []]
   :access ["Change the demo colleague's workspace membership." :admin
            {:command id-field :enabled {:type "boolean"} :basis {:type "integer" :minimum 0}}
            [:command :enabled :basis]]})

(def room-ops (into file-ops #{:agent-memories :model-context :ask-model :stop-model :model-run :add-agent :set-agent :execution :adopt-draft :repl :benchmark :scorecard :benchmark-receipt :program :install-checklist :set-guide :source :document :workspace :post :propose :resolve :receipt :recover}))

(def catalog
  (reduce #(assoc-in %1 [%2 2 :room] {:type "string" :minLength 1 :maxLength 64})
          (assoc operations :rooms ["List accessible rooms." :read {} []]) room-ops))

(defn- valid? [{:keys [type format enum properties required minimum maximum minLength maxLength]} v]
  (case type
    "object" (and (map? v) (every? #(contains? v %) required)
                  (every? (fn [[k value]] (when-let [spec (properties k)] (valid? spec value))) v))
    "string" (and (string? v) (or (= 0 minLength) (not (str/blank? v))) (<= (count v) (or maxLength 4000))
                  (or (not= format "uuid") (= v (str (parse-uuid v))))
                  (or (nil? enum) (some #{v} enum)))
    "integer" (and (integer? v) (<= minimum v (or maximum Long/MAX_VALUE)))
    "boolean" (boolean? v)
    false))

(defn tools [allowed?]
  (for [[op [description action props required]] catalog :when (allowed? action)]
    {:name (str "simmis_" (name op)) :description description
     :inputSchema (object props required)}))

(defn- fold [state {:keys [op command proposal decision enabled text position] :as row}]
  (let [s (-> state (assoc :position position) (assoc-in [:receipts command] row))]
    (case op
      (:ask-model :stop-model :model-result :model-published) (turn/fold state row)
      (:add-agent :set-agent) (agents/change s row)
      (:create-room :create-memory :link-memory) (update s :catalog directory/change row)
      :install-checklist (assoc s :guide-version position
                                :checklist {:command command :fields (str/split text #" ")})
      :set-guide (assoc s :guide-enabled enabled :guide-version position)
      :access (assoc s :enabled enabled :generation position)
      :propose (assoc-in s [:pending command] row)
      :experiment (-> s (assoc-in [:experiments command] row) (assoc-in [:pending command] row))
      :resolve (let [candidate (get-in s [:pending proposal])]
                 (cond-> (update s :pending dissoc proposal)
                   (= :experiment (:op candidate)) (assoc-in [:experiments proposal :review] row)
                   (and (= :propose (:op candidate)) (= decision :approved)) (assoc :page (:text candidate) :basis position)))
      s)))

(def initial {:agent-version 0 :roster {} :guide-enabled true :guide-version 0 :position 0 :generation 0 :enabled true :basis 0 :pending {}
              :page "Confirm contact details and a preferred callback time before review."})

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- record! [{:keys [state notify!] :as host} actor {:keys [op command basis proposal decision] :as cmd}]
  (let [s @state
        request (assoc cmd :actor actor)
        prior (get-in s [:receipts command])]
    (if prior
      (do (require! (= request (dissoc prior :position :evidence :native :program :identity)) :conflict)
          (own/transact! (:conn host) (:ticket host) [])
          {:receipt prior})
      (do
        (case op
          :add-agent nil
          :set-agent (when-let [route (:route cmd)]
                       (require! (and (= "contextual" (:policy cmd))
                                      (or (= route "off")
                                          (some #{route} (get-in host [:models :routes])))) :denied))
          (:create-room :create-memory :link-memory) nil ; directory/change validates before append
          :propose (require! (= basis (:basis s)) :stale)
          :experiment (require! (and (evidence cmd)
                                     (or (nil? (:parent cmd))
                                         (get-in s [:experiments (:parent cmd)]))) :invalid)
          :install-checklist
          (let [fields (str/split (:text cmd) #" " -1)]
            (require! (= basis (:guide-version s)) :stale)
            (require! (and (<= 1 (count fields) 12) (apply distinct? fields)
                           (every? #(re-matches #"[a-z][a-z0-9-]{0,31}" %) fields)) :invalid))
          :set-guide (require! (= basis (:guide-version s)) :stale)
          :access (require! (= basis (:generation s)) :stale)
          :resolve (let [candidate (get-in s [:pending proposal])]
                     (require! (and candidate (or (= :experiment (:op candidate)) (= decision :rejected) (= (:basis s) (:basis candidate)))) :stale)))
        (let [row (case op
                    (:add-agent :set-agent) (agents/prepare s request)
                    :create-room (assoc request :native (str (random-uuid)))
                    :experiment (assoc request :evidence (evidence cmd))
                    request)]
          (try {:receipt (journal/record! host fold row)}
               (finally (notify!))))))))

(def mail {:source "demo-mail/inbox/001" :revision "1"
           :fields {:name "Priya Example" :contact "priya@example.invalid"
                    :summary "I live in Toronto. Could we schedule a consultation about extending my work permit? I prefer an afternoon call."}})

(defn- mail-id [owner] (str (hasch/uuid [::source owner (:source mail) (:revision mail)])))

(defn- observe [{:keys [state control run owner people source] :as host} args]
  (let [s @state]
    (cond-> (assoc (merge (conversation/window host args) (select-keys s [:page :basis :generation :enabled :checklist]))
                   :guide-version (:guide-version s) :guide-enabled (:guide-enabled s)
                   :journal-position (:position s) :speaker speaker/label
                   :pending (->> (:pending s) vals (filter #(= :propose (:op %))) (sort-by :position) vec)
                   :experiments (vec (sort-by :position > (vals (:experiments s))))
                   :people people
                   :members (agents/members owner people (:enabled s))
                   :agent-version (:agent-version s) :manage-agents? (= owner (:actor args))
                   :agents (into [{:name speaker/label :handle "@guide" :policy :addressed
                             :active (:guide-enabled s) :operations []}] (map #(if (:admin? args)
                                                     (assoc % :template (agents/template-prompts (:persona %))
                                                              :preferred (get-in host [:models :preferences (:persona %)]))
                                                     (dissoc % :instructions))
                                                   (agents/visible s)))
                   :recent (->> (vals (:receipts s)) (remove #(directory-ops (:op %))) (sort-by :position)
                                (take-last 12) (mapv #(select-keys % [:op :position :actor :enabled :decision]))))
      (and (:admin? args) (:models host)) (assoc :models (turn/view host))
      (and (:admin? args) (:execution args))
      (assoc :selected-execution (draft/projection (:file-conn host) (:actor args)
                                                   (:execution (notebook/lookup host (:actor args) (:execution args)))))
      (:admin? args) (assoc :executions (mapv (partial draft/projection (:file-conn host) (:actor args))
                                                (notebook/history host (:actor args))))
      (and source (:admin? args)) (assoc :source source)
      run (assoc :mail (assoc mail :case (mail-id owner))
                 :units (str (get (r/run-balance control run) intake/unit 0M))))))

(defn can? [{:keys [owner people state delivery limited?]} actor action]
  (and (not @(:closed? delivery)) (contains? people actor)
       (if (= owner actor)
         (if limited?
           (contains? #{:read :contribute :manage-agents} action)
           (contains? #{:read :assess :decide :contribute :admin :manage-agents} action))
         (and (:enabled @state) (contains? #{:read :contribute} action)))))

(defn available-tools [host actor]
  (tools #(or (can? host actor %)
              (and (= % :manage-agents) (get-in host [:personal actor]) (can? host actor :read)))))

(defn- basic-rooms [host actor]
  (cond-> []
    (can? host actor :read) (conj "team")
    (and (:studio host) (can? (:studio host) actor :read)) (conj "studio")))

(defn- room-host [host id]
  (case id
    "team" host
    "studio" (:studio host)
    (when-let [lookup (:lookup host)] (lookup id))))

(defn directory-version [host]
  (when-let [studio (:studio host)]
    (when (can? studio (:owner host) :read) (:version (:catalog @(:state studio))))))

(defn- directory-view [host actor]
  (let [admin? (and (can? host actor :admin) (some? (directory-version host)))
        catalog (or (when admin? (some-> host :studio :state deref :catalog))
                    (directory/seed (:owner host)))
        personal (get-in host [:personal actor])
        catalog (if personal (directory/with-personal catalog actor personal) catalog)
        rooms (into (cond-> (basic-rooms host actor) personal (conj personal))
                    (filter #(when-let [room (room-host host %)] (can? room actor :read)))
                    (:created catalog))
        scope (directory/scope catalog actor rooms
                               (if admin? 0 (:generation @(:state host))) admin?)]
    {:catalog catalog :scope scope :visible rooms :admin? admin?}))

(defn- describe [host actor]
  (let [{:keys [catalog scope visible admin?]} (directory-view host actor)]
    (directory/describe catalog scope visible admin?)))

(defn- document [host actor {:keys [room memory generation]}]
  (let [{:keys [catalog scope]} (directory-view host actor)
        basis (memory/admit catalog scope room [memory :main] :read)]
    (require! (= generation (:generation basis)) :stale)
    (if-let [source (get-in catalog [:memories memory :source])]
      (assoc (select-keys @(:state (room-host host source)) [:page :basis])
             :room room :memory memory :generation generation)
      {:room room :memory memory :generation generation :files-only? true})))

(defn- file-operation! [host actor {:keys [op room memory generation revision path command] :as cmd}]
  (let [{:keys [catalog scope admin?]} (directory-view host actor)
        entry (get-in catalog [:memories memory])
        action (if (#{:files :knowledge} op) :read :decide)
        basis (if room
                (memory/admit catalog scope room [memory :main] action)
                (do (require! (and admin? (= actor (:owner entry))) :denied) entry))]
    (require! (= generation (:generation basis)) :stale)
    (let [conn ((:file-conn host) memory)]
      (case op
        :evaluate
        (let [target (room-host host room)
              authorize! (fn []
                           (locking (:state host)
                             (require! (and target (= memory (get-in catalog [:rooms room :native]))
                                            (can? target actor :admin) (can? host actor :admin)) :denied)))]
          (authorize!)
          (notebook/submit!
           target actor cmd
           (fn []
             (require! (not (collections/managed? path)) :invalid)
             (require! (= (:basis cmd) (files/head conn)) :stale)
             (let [doc (files/document conn {:path path :revision (:basis cmd)})
                   unit (some #(when (= (:unit cmd) (:id %)) %) (:units doc))]
               (require! unit :invalid)
               (merge (select-keys cmd [:path :basis :memory :generation :unit])
                      (select-keys unit [:code :offset]))))
           authorize!))
        :knowledge (files/knowledge conn cmd)
        :files (let [snapshot (atom @conn)
                     revision (if (or (:db-commit cmd) (:as-of cmd))
                                (:revision (files/publication snapshot cmd)) revision)
                     path (if-let [id (:locate cmd)]
                            (files/location snapshot revision id) path)
                     request (assoc cmd :path path :revision revision)]
                 (if (collections/managed? path)
                   (collections/browse snapshot request)
                   (block-editor/browse snapshot request)))
        :file-receipt {:recorded (files/receipt conn actor command)}
        (:edit-block :save-file :save-entity :install-crm :extend-crm :save-collection)
        (let [result (case op
                       :edit-block (block-editor/write! conn actor cmd)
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

(defn- execute! [{:keys [dispatch! owner state] :as host} actor op args]
  (locking state
    (try
      (let [[_ action props required] (get catalog op)]
        (require! (and action (can? host actor action)) :denied)
        (let [args (cond-> args
                     (#{:approved :rejected} (:decision args)) (update :decision name))]
          (require! (valid? (object props required) args) :invalid)
          (let [cmd (cond-> (assoc args :op op) (:decision args) (update :decision keyword))
                id (mail-id owner)]
            (case op
              :rooms (describe host actor)
              :preview-markdown (files/preview (:path cmd) (:text cmd))
              (:evaluate :files :knowledge :edit-block :save-file :file-receipt :install-crm :extend-crm :save-entity :save-collection) (file-operation! host actor cmd)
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
              :source (let [{:keys [root room-id]} host]
                        (require! (and root room-id) :denied)
                        (if (:path cmd)
                          (do (require! (:revision cmd) :invalid)
                              (bootstrap/source root room-id (:revision cmd) (:path cmd)))
                          (:source host)))
              :document (document host actor cmd)
              :agent-memories ((:discover host) (:agent cmd))
              :model-context (turn/preview host actor cmd)
              :model-run (if-let [entry (turn/receipt host (:run cmd))] {:run entry} {:error :missing})
              (:ask-model :stop-model)
              (do (require! (nil? (conversation/message (:control host) (:command cmd))) :conflict)
                  (turn/command! host actor cmd))
              :workspace (observe host (assoc cmd :actor actor :admin? (can? host actor :admin)))
              (:receipt :recover)
              (let [prior (get-in @state [:receipts (:command cmd)])
                    post (when-not prior (conversation/message (:control host) (:command cmd)))
                    mine? (if prior (= actor (:actor prior)) (= (keyword actor) (:from post)))]
                (when (and mine? post (= op :recover))
                  (conversation/post! host actor
                                      (cond-> {:command (:command cmd) :text (:content post)}
                                        (:in-reply-to post) (assoc :reply (str (:in-reply-to post))))))
                {:recorded mine?})
              :post (do (require! (not (contains? (:receipts @state) (:command cmd))) :conflict)
                        (conversation/post! host actor cmd))
              (:benchmark :scorecard :benchmark-receipt)
              (do (require! (= :desktop-studio (:id (:control host))) :denied)
                  (case op
                    :benchmark (evaluation/submit! host actor (:command cmd))
                    :benchmark-receipt (evaluation/receipt host actor (:command cmd))
                    :scorecard (assoc (evaluation/status host (:id cmd)) :selection (:id cmd))))
              :study study
              (:add-agent :set-agent :set-guide :install-checklist :experiment :propose :resolve :access :create-room :create-memory :link-memory)
              (do (when (= op :create-room) (bootstrap/prepare!))
                  (when (and (= op :set-agent) (:models host) (not (get-in @state [:receipts (:command cmd)])))
                    (let [active (:run @(:active (:models host)))]
                      (require! (not= (:agent cmd) (get-in @state [:turns active :agent])) :busy)
                      (require! (nil? (:endpoint @(:notebook host))) :busy)))
                  (require! (nil? (conversation/message (:control host) (:command cmd))) :conflict)
                  (let [result (record! host actor cmd)]
                    (when (= op :set-agent) (turn/retire! host (:agent cmd)))
                    result))
              :import (let [view (dispatch! owner {:op :list})]
                        (if (or (:error view) (some #(= id (:case %)) (:cases view))) view
                            (dispatch! owner {:op :assess :event id :fields (:fields mail)})))
              :assess (do (require! (not= id (:event cmd)) :invalid)
                          (dispatch! actor cmd))
              :decide (dispatch! actor cmd)
              :list (dispatch! owner cmd)))))
      (catch Exception e {:error (or (:reason (ex-data e)) :unavailable)}))))

(defn- reserved-id? [{:keys [personal]} id]
  ;; Creation commands also name stores. Never let a directory entry alias
  ;; a private store, even if its identifier is known.
  (some (fn [[actor room]] (or (= id room) (= id (agents/notes actor)))) personal))

(defn- cited-file [host actor room destination uri]
  ;; Local operator delegation may select an attached file. Provider
  ;; disclosure still requires the room's own native Memory.
  (locking (:state host)
    (let [[_ memory gen revision encoded]
          (re-matches #"simmis:memory/([a-z0-9-]{1,64})/([0-9]+)/([0-9a-f-]{36})/([^\s]+)" uri)
          {:keys [catalog scope admin?]} (directory-view host actor)]
      (require! (and admin? memory
                     (or (= :repl destination) (= memory (get-in catalog [:rooms room :native])))
                     (can? (room-host host room) actor :admin)) :denied)
      (let [basis (memory/admit catalog scope room [memory :main] :read)
            path (java.net.URLDecoder/decode encoded "UTF-8")]
        (require! (= gen (str (:generation basis))) :stale)
        (let [text (:text (files/document ((:file-conn host) memory) {:path path :revision revision}))]
          (require! (and (string? text) (<= (count text) 12000)) :limit)
          {:text text :proof {:path path :revision revision :generation (:generation basis)
                              :memory memory :digest (str (hasch/uuid text))}})))))

(defn- agent-scope
  "The directory and scope of agent in room for a Run actor starts: the
   rights its owner and actor both hold, limited to read and propose.
   Call under the host lock."
  [host actor room agent]
  (let [desk (room-host host room)
        {:keys [roster agent-version]} (some-> desk :state deref)
        {:keys [owner] :as assignment} (get roster agent)
        views (into {} (map (fn [a] [a (directory-view host a)])) (distinct [owner actor]))]
    (require! (and assignment (can? desk actor :admin)) :denied)
    {:catalog (:catalog (views owner))
     :scope (discovery/scope room assignment agent-version (update-vals views :scope))}))

(defn- agent-catalog
  "The attached Memories agent can find in room when actor starts its Run."
  [host actor room agent]
  (locking (:state host)
    (let [{:keys [catalog scope]} (agent-scope host actor room agent)]
      (discovery/catalog catalog scope room
                         (fn [memory] (some-> (:file-conn host) (apply [memory]) discovery/summary))))))

(defn- room-of [host control-id]
  ;; The Simmis room whose Dvergr control room this is, among those the host serves.
  (let [created (some-> host :studio :state deref :catalog :created)]
    (some #(when (= control-id (some-> (room-host host %) :control :id)) %)
          (distinct (concat ["team" "studio"] (vals (:personal host)) created)))))

(defn- memory-read [conn op {:keys [path folder search revision after_path identity] :as input}]
  (case op
    :files (if path
             (do (require! (nil? (or folder search after_path)) :invalid)
                 (select-keys (files/document conn {:path path :revision revision}) [:path :revision :text :links]))
             (files/listing (files/tree conn revision) {:folder folder :search search :after-path after_path}))
    :knowledge (do (require! (nil? (or folder search after_path)) :invalid)
                   (files/knowledge conn (select-keys input [:path :identity :revision])))))

(defn- run-principals
  "Who a live Run of host's rooms acts for: the room, the assignment (its
   actor is the Run's actor) and the initiator (its trigger's sender). Nil
   when the Run is not live or not an assignment's. Call under the host lock."
  [host control-id run-id]
  (when-let [room (room-of host control-id)]
    (let [desk (room-host host room)
          control (:control desk)
          row (when (uuid? run-id) (run/run control run-id))
          trigger (some->> (:run/trigger row) (speaker/lookup-message control))
          initiator (some-> (:from trigger) name)
          actor (:run/actor row)
          agent (some (fn [[id a]] (when (= actor (:actor a)) id)) (:roster @(:state desk)))]
      (when (and agent initiator (= :running (:run/status row)))
        {:room room :agent agent :initiator initiator :actor actor}))))

(defn- run-scope
  "The catalog and scope a live Run reads Memories under, or :denied."
  [host control-id run-id]
  (let [{:keys [room agent initiator] :as p} (run-principals host control-id run-id)]
    (require! p :denied)
    (assoc (agent-scope host initiator room agent) :room room)))

(defn- memory-reader
  "Authorize one Memory tool call from its Dvergr tool context: the live Run
   must belong to an active assignment's actor in one of this host's rooms.
   Its trigger's sender is the initiator. The assignment reads only what its
   owner and the initiator both may, under the room's attachments."
  [host]
  (fn [{:keys [control-room actor run-id]}]
    (when-let [control-id (some-> control-room :id)]
      (when (room-of host control-id)
        (locking (:state host)
          (require! (= actor (:actor (run-principals host control-id run-id))) :denied)
          (run-scope host control-id run-id)
          (fn [op {:keys [memory] :as input}]
            (locking (:state host)
              (let [{:keys [catalog scope room]} (run-scope host control-id run-id)]
                (memory/admit catalog scope room [memory :main] :read)))
            (memory-read ((:file-conn host) memory) op input)))))))

(defn- memory-access
  "What a Run of host's rooms mounts at /memories (`memory-fs/provider`):
   the Memories its assignment may read for its initiator, each operation
   checked again against the live Run."
  [host]
  (fn [{:keys [run-id room-id]}]
    (when (room-of host room-id)
      (locking (:state host)
        (when (run-principals host room-id run-id)
          (let [{:keys [catalog scope room]} (run-scope host room-id run-id)]
            {:memories (into {} (map (fn [{[id] :target :keys [rights]}] [id rights]))
                             (memory/paths catalog scope {:room room}))
             :allowed? (fn [id action]
                         (locking (:state host)
                           (try
                             (let [{:keys [catalog scope room]} (run-scope host room-id run-id)]
                               (memory/admit catalog scope room [id :main] action)
                               true)
                             (catch clojure.lang.ExceptionInfo _ false))))}))))))

(defn with-memory-tools
  "Serve f while the agents of host's rooms can read Memories: through the
   Memory read tools, and as files under /memories in their Runs."
  [host f]
  (memory-tools/register!)
  (let [token (memory-tools/bind! (memory-reader host))]
    (try (memory-fs/serve (memory-access host) f)
         (finally (memory-tools/unbind! token)))))

(defn- agent-workspace
  "The default workspace of the assignment `endpoint` in room, with the
   room's Memories registered first so that it can mount them. Adoption from
   it is refused until proposals are reviewed."
  [host room endpoint]
  (let [desk (room-host host room)
        control (:control desk)
        memories (locking (:state host)
                   (let [{:keys [catalog scope]} (directory-view host (:owner desk))]
                     (mapv (comp first :target) (memory/paths catalog scope {:room room}))))]
    (memory-fs/attach! control (:file-conn host) memories
                       (fn [id]
                         {:room room :target [id :main] :fence (:state host)
                          :current (fn [_] (throw (ex-info "Adoption from a workspace is not open" {:reason :denied})))
                          :decision (constantly nil)}))
    (ws/default! control endpoint)))

(defn- draft-config [host desk actor room {:keys [agent input]}]
  ;; One execution delegates only the selected note. Bind both admission
  ;; and later use to the same assignment version and attachment.
  (let [target [(:memory input) :main]
        current (fn [principal]
                  (locking (:state host)
                    (let [{:keys [catalog scope admin?]} (directory-view host actor)
                          {:keys [roster agent-version]} @(:state desk)
                          assignment (roster agent)]
                      (require! (and admin? (= agent principal) (:active assignment)
                                     (= actor (:owner assignment)) (can? desk actor :admin)) :denied)
                      (let [basis (memory/admit catalog scope room target :decide)]
                        (require! (= (:generation input) (:generation basis)) :stale)
                        {:catalog catalog
                         :scope {:organization (:organization basis) :actor principal
                                 :grants {[room target] {:rights #{:read :propose}
                                                        :epoch (:epoch basis)
                                                        :revision [actor (:revision basis) agent-version]}}}}))))]
    {:lookup (:file-conn host) :fence (:state host) :room room :target target :current current}))

(defn invoke! [host actor op args]
  ;; The team monitor orders all admissions with membership changes. The
  ;; selected room owns its journal, receipts, policy and Dvergr message log.
  (locking (:state host)
    (let [admin-op? (directory-ops op)
          path-op? (or (file-ops op) (= :document op))
          target (cond admin-op? (:studio host)
                       path-op? host
                       (= "team" (get args :room "team")) host
                       (some? (directory-version host)) (room-host host (:room args)))]
      (if (and (map? args) target (can? host actor :read)
               (not (and (#{:create-room :create-memory} op) (reserved-id? host (:command args))))
               (or (not (contains? args :room)) (room-ops op)))
        (let [context (cond-> target
                        (#{:workspace :execution} op) (assoc :file-conn (:file-conn host))
                        (#{:model-context :ask-model :repl} op)
                        (assoc :read-source #(cited-file host actor (:room args) op %))
                        (#{:agent-memories :model-context :ask-model} op)
                        (assoc :discover #(agent-catalog host actor (get args :room "team") %))
                        (= :ask-model op)
                        (assoc :workspace! #(agent-workspace host (get args :room "team") %)
                               :file-conn (:file-conn host))
                        (#{:repl :adopt-draft} op)
                        (assoc :draft-config #(draft-config host target actor (:room args) %))
                        (and (= :repl op) (:draft args))
                        (assoc :evaluate-draft!
                               (fn [source opts]
                                 (draft/evaluate! (:control target)
                                                  (draft-config host target actor (:room args) source)
                                                  source opts))))
              result (execute! context actor op (if (or path-op? (#{:repl :adopt-draft} op)) args (dissoc args :room)))]
          ;; Recover a durable creation intent whose installation was interrupted.
          (let [intent (when (and (= op :recover) (:recorded result) (identical? target (:studio host)))
                         (get-in @(:state target) [:receipts (:command args)]))]
            (if (or (and (= op :create-room) (:receipt result))
                    (and (= :create-room (:op intent)) (not (room-host host (:command args)))))
              (try
                ((:install! host) (:command args) (:title (or intent args)))
                ((:notify! target))
                result
                (catch Exception _ {:error :unavailable}))
              result)))
        {:error :denied}))))

(defn with-workspace [control run owner people dispatch! notify! serve]
  (let [conn (get-in control [:store :conn])
        workflow (hasch/uuid [::workspace owner])]
    (journal/install! conn)
    (agents/install! conn)
    (own/install! conn)
    (let [ticket (own/acquire! conn workflow (hasch/uuid [::workspace 1]) (own/active @conn workflow))
          state (atom initial)
          delivery (delivery/owner state)
          desk {:projection agents/projection :ticket ticket :workflow workflow :conn conn :notebook (atom {}) :evaluation (atom {})}]
      (try
        (reset! state (reduce fold (cond-> initial
                                     (= :desktop-studio (:id control))
                                     (assoc :catalog (directory/seed owner) :page "Record the hypothesis, baseline and evidence for each experiment.")
                                     (and (nil? run) (not= :desktop-studio (:id control)))
                                     (assoc :page "Record the room’s working notes here."))
                              (journal/events desk)))
        (let [models (turn/open! control)
              guide (speaker/open! control)
              host (assoc desk :guide guide :control control :run run :owner owner :people people
                          :models models :state state :delivery delivery
                          :dispatch! dispatch! :notify! notify!)]
          (try
            (turn/recover! host)
            (serve host)
            (finally
              (try
                (when-let [worker (:worker @(:notebook desk))] @worker)
                (finally
                  (try
                    (when-let [worker (:worker @(:evaluation desk))] @worker)
                    (finally (try (turn/close! host) (finally (speaker/close! guide))))))))))
        (finally (delivery/close! delivery #(journal/release! desk)))))))
