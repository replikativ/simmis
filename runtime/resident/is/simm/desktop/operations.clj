(ns is.simm.desktop.operations
  "One local workspace. The supervisor binds subjects and the intake owner.
   Clients cannot select a tenant, wallet, interpreter, source or writer."
  (:require [clojure.java.io :as io]
            [jsonista.core :as json]
            [clojure.string :as str]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.books :as books]
            [is.simm.desktop.automation :as automation]
            [is.simm.desktop.maintenance :as maintenance]
            [is.simm.desktop.period :as period]
            [is.simm.desktop.coverage :as coverage]
            [is.simm.desktop.rollup :as rollup]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.participant :as participant]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.conversation :as conversation]
            [is.simm.desktop.collections :as collections]
            [is.simm.desktop.wiki :as wiki]
            [is.simm.desktop.comparison :as comparison]
            [is.simm.desktop.block-editor :as block-editor]
            [is.simm.desktop.draft :as draft]
            [is.simm.desktop.notebook :as notebook]
            [is.simm.desktop.evaluation :as evaluation]
            [dvergr.agent.run :as run]
            [dvergr.room.delivery :as delivery]
            [dvergr.scheduler.core :as scheduler]
            [dvergr.resource :as r]
            [dvergr.room.ownership :as own]
            [hasch.core :as hasch]
            [is.simm.desktop.directory :as directory]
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
            [is.simm.desktop.proposal :as proposal]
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

(def directory-ops #{:create-room :create-memory :rename-memory :link-memory})
(def file-ops #{:file-history :evaluate :files :wiki :knowledge :edit-block :save-file :file-receipt :save-entity :install-crm :install-evidence :extend-crm :save-collection})
(def file-fields {:memory text-field :generation {:type "integer" :minimum 1}})
(def file-selector (assoc file-fields :revision text-field :db-commit id-field
                          :as-of {:type "integer" :minimum 0}))
(def collection-command (assoc file-fields :path text-field :command id-field :basis text-field))
(def create-fields {:command id-field :parent text-field :title (assoc text-field :maxLength 80)
                    :basis {:type "integer" :minimum 0}})

(def model-fields {:thread id-field :review id-field :stack {:type "boolean"}
                   :activation id-field :messages text-field
                   :agent id-field :route text-field :direct id-field
                   :text text-field :message id-field :handoff id-field :continue-from id-field :citation text-field})

(def ^:private operations
  {:create-room ["Create a private room with its own Memory. Optional parent groups rooms without sharing access." :admin
                 create-fields [:command :title :basis]]
   :rename-memory ["Rename a managed Memory without changing its room, attachments or file revisions." :admin
                   (assoc (dissoc create-fields :parent) :memory text-field) [:command :memory :title :basis]]
   :create-memory ["Create a private standalone Memory. An optional parent Memory groups it." :admin
                   create-fields [:command :title :basis]]
   :knowledge ["Read one Markdown outline and its outgoing references at a published revision. Supply path or explicit page/block identity, or alias to list exact name candidates without merging identities. Alternatively query current file contents by literal word prefixes using query. For graph reads select at most one Geschichte revision, Datahike db-commit or as-of (inclusive Unix milliseconds)." :read
               (assoc file-selector :path text-field :identity id-field :query (assoc text-field :maxLength 128) :alias {:type "string" :maxLength 256}) [:memory :generation]]
   :file-history ["Page through Memory ancestry and room proposals without file bodies. Pass older-commits or older-proposals as page. Omit page to return to latest." :read
                  (assoc file-fields :page id-field) [:memory :generation]]
   :files ["Read a Memory tree, optional Markdown file and revision history. Select revision, db-commit or as-of (Unix milliseconds), locate a block by UUID. Folder (/ for root) or search returns 100 path entries per page without bodies. Open a Types file to list entities, optionally filtered by property and equals. Use as-type to preview a page form, focused for linked entries, compact for one file or record card. Omit room for direct ownership." :read
           (assoc file-selector :path text-field :if-head text-field
                  :as-type text-field :property text-field :equals text-field
                  :locate id-field :block-id id-field :editing-roles text-field :reference-search (assoc text-field :maxLength 100)
                  :focused {:type "boolean"} :compact {:type "boolean"} :folder text-field :search (assoc text-field :maxLength 128) :after-path text-field) [:memory :generation]]
   :wiki ["Read one Entities/<uuid>.md with incoming and outgoing typed links, or list typed records with named fields. Select revision, db-commit or as-of. Filter by as-type and optional qualified property and equals. Pin revision with after-path for subsequent pages." :read
          (assoc file-selector :revision id-field :path text-field :as-type text-field :property text-field :equals text-field :after-path id-field)
          [:memory :generation]]
   :install-crm ["Install the contact and matter vocabulary at Schema/managed.edn in this Memory." :admin
                 collection-command [:memory :generation :path :command :basis]]
   :install-evidence ["Add evidence, sourced claims and external identity candidates to an installed managed schema. No import or external fetch." :admin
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
   :save-file ["Commit a Markdown or text source file to a writable Memory at the observed revision." :admin
               (assoc file-fields :path text-field :inline {:type "boolean"} :text (assoc text-field :maxLength 32768 :minLength 0)
                      :command id-field :basis text-field) [:memory :generation :path :text :command :basis]]
   :file-receipt ["Check a file command after interruption." :admin
                  (assoc file-fields :command id-field) [:memory :generation :command]]
   :program ["Read the room's active local Guide program and grants." :admin {} []]
   :install-checklist ["Set the room's @guide check workflow. Text contains one to twelve space-separated field keys." :admin
                       {:command id-field :text (assoc text-field :maxLength 240) :basis {:type "integer" :minimum 0}}
                       [:command :basis :text]]
   :set-monitor ["Approve or reject a published research suggestion by Run id, pause/resume/stop the approved plan, start a local diagnostic or enable wiki notes. Use wiki or follow with coverage=room, agent and route to process future public room posts from all participants including agents. The provider can receive these posts and project Memory. Journal and wiki edits require review. Omit both for on-demand review only. Use follow to enroll an existing activation. Use now for an immediate check of an hourly plan. Target controls by activation id. Use workspace automations.monitor.basis." :admin
                 {:command id-field :basis {:type "integer" :minimum 0}
                  :activation id-field :run id-field :agent id-field :route text-field :coverage {:type "string" :enum ["room"]} :action {:type "string" :enum ["now" "follow" "wiki" "approve" "reject" "start" "pause" "resume" "stop"]}}
                 [:command :basis :action]]
   :set-guide ["Enable or pause the bundled Guide at its observed version." :admin
               {:command id-field :enabled {:type "boolean"} :basis {:type "integer" :minimum 0}}
               [:command :enabled :basis]]
   :source ["Inspect the installed room starter or read a pinned file. Source is inert." :admin
            {:path text-field :revision text-field} []]
   :link-memory ["Attach a Memory to a room (default read), change permission, detach or set the default. All members can read the files and history. Write permits direct human edits. Agents can only propose. The room's agents may read an attached Memory and send what they read, including its title and folder names, to their model provider." :admin
                 {:command id-field :destination text-field :memory text-field
                  :mode {:type "string" :enum ["attach" "permission" "detach" "default"]}
                  :permission {:type "string" :enum (vec (sort (keys directory/levels)))}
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
   :briefing ["Recent public conversation highlights and direct replies from accessible rooms, five per room. Pass next as offset." :signed-in
              {:offset {:type "integer" :minimum 0 :maximum 1000000}} []]
   :calendar ["UTC year, month or day containing date (YYYY-MM-DD, defaults to today). Page public messages with after. Supply native memory and generation for published journal summaries." :read
              {:date text-field :level {:type "string" :enum ["year" "month" "day"]}
               :after id-field :memory text-field :generation {:type "integer" :minimum 1}} []]
   :message-history ["Newest public room messages first. Pass older as before to continue." :read
                     {:before id-field :anchor id-field} []]
   :wiki-history ["Automatic wiki batches, newest groups first. Pass node to open a group or see a batch’s source messages." :admin
                  {:node id-field} []]
   :run-history ["Newest room model Runs first. Pass older as before to continue." :admin
                 {:before id-field} []]
   :search ["Search current accessible Memories by word prefixes, visible room names, public messages, recent Run summaries and proposals. Pass next as offset for more sources." :signed-in
            {:query (assoc text-field :maxLength 128) :offset {:type "integer" :minimum 0 :maximum 1000000}} [:query]]
   :workspace ["Read the team conversation, checklist, proposals and evidence. With compact and anchor read just that post." :read {:before id-field :anchor id-field :execution id-field :review id-field :thread id-field :compact {:type "boolean"} :limit {:type "integer" :minimum 1 :maximum 200}} []]
   :recover ["Resume your recorded room creation or local addressed post after interruption." :contribute
             {:command id-field} [:command]]
   :receipt ["Check your own team command after an interruption." :read {:command id-field} [:command]]
   :ask-model ["With thread, supply a public thread root ID to focus a new Run on that conversation. With review, supply text and agent to request a revision in the room thread. Set stack=true for a separate dependent proposal. Omit route for a direct text request using the effective room or assignment model. Specify route for a one-off dispatch. Supply text OR message (your contextual invitation). For manual wiki synthesis instead supply activation, messages (one to six space-separated own post IDs), and the assignment’s current route. Optional handoff quotes another assignment’s published reply from this room. Optional continue-from sends up to eight prior complete turns, citation sends the exact native Memory file at a simmis:memory URI. Ordinary assignments can query all room data including past messages and Run traces. The provider can receive query results." :admin
               (assoc model-fields :command id-field :context-digest id-field) [:command :agent]]
   :agent-memories ["List the attached Memories an agent assignment can find in this room: rights, operations and bounded summaries, never page titles. Its model context receives only ids, offered rights and counts." :admin
                    {:agent id-field} [:agent]]
   :model-context ["Preview an ask-model request without spending or posting. Returns context counts, source proof and history IDs. Pass context.digest as context-digest to pin the request." :admin
                   model-fields [:agent]]
   :steer-model ["Queue one user instruction for the next model step in a running task. It does not start a new step. Inspect guidance on model-run." :admin
                 {:command id-field :run id-field :text (assoc text-field :maxLength 1000)} [:command :run :text]]
   :stop-model ["Request cancellation of the active room Run. Poll model-run until terminal." :admin
                {:command id-field :run id-field} [:command :run]]
   :refresh-workspace ["Discard the named idle assignment fork and interpreter. The next hire opens a fresh fork. Use models.position and models.workspaces[agent]." :admin
                       {:command id-field :agent id-field :workspace id-field :basis {:type "integer" :minimum 0}}
                       [:command :agent :workspace :basis]]
   :workspace-review ["Supply review (exact submission) or run (first submission). Compare with main and the original workspace if still open. With command and decision, check that exact decision only." :admin
                      {:run id-field :command id-field :review id-field :decision {:type "string" :enum ["approved" "rejected"]}} []]
   :decide-workspace ["Approve or reject the complete note change. Use the proposal id from workspace-review as command." :admin
                      {:run id-field :command id-field :review id-field :onto id-field :decision {:type "string" :enum ["approved" "rejected"]}} [:run :command :decision]]
   :model-run ["Read a room Run and settlement. Set family to include up to 31 owned descendants." :admin {:run id-field :family {:type "boolean"}} [:run]]
   :add-agent ["Add an owner-defined local agent to this room. Handle omits @. Use workspace agent-version as basis." :manage-agents
               {:command id-field :basis {:type "integer" :minimum 0}
                :name (assoc text-field :maxLength 48) :handle (assoc text-field :maxLength 31)
                :persona {:type "string" :enum agents/personas} :policy {:type "string" :enum agents/policies}}
               [:command :basis :name :handle :persona :policy]]
   :set-room-model ["Authorize a default model for future direct requests including authorized Memory access. Use workspace.models.version as basis, off to disable inheritance. Supply agent, coverage=room and monitor-basis together to authorize hourly wiki maintenance on all future room posts and project Memory with the same provider." :admin
                    {:command id-field :basis {:type "integer" :minimum 0} :route text-field
                     :agent id-field :coverage {:type "string" :enum ["room"]}
                     :monitor-basis {:type "integer" :minimum 0}}
                    [:command :basis :route]]
   :set-agent ["Set policy, pause or remove an assignment. With contextual policy set route to a workspace model for direct mentions, inherit for the room default or off to disable direct replies. listen includes recent shared excerpts automatically. It does not limit explicit room queries. compact allows same-model summaries during a Run. Changing route or room instructions starts a fresh conversation. Empty instructions restores template defaults." :manage-agents
               {:command id-field :basis {:type "integer" :minimum 0} :agent id-field
                :proposals {:type "boolean"} :questions {:type "boolean"} :listen {:type "boolean"} :compact {:type "boolean"} :instructions (assoc text-field :minLength 0 :maxLength 1500)
                :route text-field :policy {:type "string" :enum (into agents/policies ["pause" "remove"])}}
               [:command :basis :agent :policy]]
   :post ["Supply review for a room-visible proposal comment. Post or reply. Mention @handle or use /ask @handle for a manual agent. Supply workspace.sharing.scope as share to make an ordinary post available to those models." :contribute {:review id-field :share id-field :command id-field :text text-field :reply id-field} [:command :text]]
   :wiki-note ["Propose your selected team message as a linked Markdown note in the native Memory." :admin
               {:command id-field :activation id-field :message id-field}
               [:command :activation :message]]
   :propose-file ["Submit ordinary Markdown for review. For Entities/<uuid>.md use kind create or patch and JSON text with optional roles (additive), set (qualified fields to strings or lists), clear (field names), append or body, card (ordered field names for chat, [] resets)." :contribute
                  (assoc collection-command :kind {:type "string" :enum ["create" "patch"]} :text (assoc text-field :maxLength 32768))
                  [:room :memory :generation :path :command :basis :text]]
   :propose ["Propose a complete replacement for the current checklist." :contribute
             {:command id-field :text text-field :basis {:type "integer" :minimum 0}} [:command :text :basis]]
   :benchmark ["Test a Studio screening worker. Supply SCI source or a pinned native Memory .clj citation. Optional parent scorecard. Omit both inputs to reuse parent or installed code. Resume with command alone." :admin
               {:command id-field :source (assoc text-field :maxLength 12000) :citation text-field :parent id-field} [:command]]
   :decide-workflow ["Install a passing Studio worker for future simulations or retain a rejection. Use scorecard.version as basis." :admin
                     {:command id-field :scorecard id-field :basis {:type "integer" :minimum 0}
                      :decision {:type "string" :enum ["approved" "rejected"]}}
                     [:command :scorecard :basis :decision]]
   :book-report ["Read a granted business book. Dates are inclusive UTC days (YYYY-MM-DD). as-of-tx is the recording cut in epoch milliseconds. For ledger supply account. Pass next as offset." :read
                 {:view {:type "string" :enum ["statements" "trial" "journal" "accounts" "ledger"]}
                  :from text-field :through text-field :account text-field
                  :as-of-tx {:type "integer" :minimum 0 :maximum 253402300799999}
                  :offset {:type "integer" :minimum 0 :maximum 100000000}} []]
   :shop-study ["Inspect the recorded shop decision, evidence and scenario outcomes." :admin {:report id-field} []]
   :evaluation-report ["Read a retained paired evaluation. Omit report for the default and available IDs." :admin {:report id-field} []]
   :scorecard ["Read a retained Studio comparison and nested evidence. Omit id for latest." :admin {:id id-field} []]
   :benchmark-receipt ["Resolve an exact Studio benchmark command without executing it." :admin {:command id-field} [:command]]
   :experiment-history ["Page through saved Team scenarios and their decisions without running a study." :read
                        {:before {:type "integer" :minimum 1}} []]
   :study ["Read the recorded synthetic warehouse study." :read {} []]
   :experiment ["Save a candidate from the study, optionally branching from a prior candidate." :contribute
                {:command id-field :study-id text-field :parent id-field
                 :scenario {:type "string" :enum (mapv :name (:states study))}
                 :budget {:type "integer" :minimum 0}} [:command :study-id :scenario :budget]]
   :resolve ["Approve or reject a pending proposal. No campaign is launched." :decide
             {:command id-field :proposal id-field :decision {:type "string" :enum ["approved" "rejected"]}}
             [:command :proposal :decision]]
   :import ["Assess the pinned synthetic email once." :assess {} []]
   :grant-policy ["Pause or resume new membership grants and account restorations in the local installation." :manage-policy
                  {:command id-field :frozen {:type "boolean"} :basis {:type "integer" :minimum 0}}
                  [:command :frozen :basis]]
   :membership ["Change one account's organization status, direct Team room access or shared team membership." :admin
                {:command id-field :subject text-field :relation {:type "string" :enum ["organization" "direct" "team"]}
                 :enabled {:type "boolean"} :basis {:type "integer" :minimum 0}}
                [:command :subject :relation :enabled :basis]]})

(def room-ops (into file-ops #{:book-report :shop-study :evaluation-report :calendar :wiki-history :message-history :run-history :agent-memories :model-context :ask-model :steer-model :stop-model :model-run :workspace-review :decide-workspace :refresh-workspace :set-room-model :add-agent :set-agent :execution :adopt-draft :repl :benchmark :decide-workflow :scorecard :benchmark-receipt :program :install-checklist :set-monitor :set-guide :source :document :workspace :post :propose :wiki-note :propose-file :resolve :receipt :recover}))

(def catalog
  (reduce #(assoc-in %1 [%2 2 :room] {:type "string" :minLength 1 :maxLength 64})
          (assoc operations :rooms ["List accessible rooms and reviewable workspace proposals, including recent decisions." :signed-in {} []]) room-ops))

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

(defn- room-model [s {:keys [route command]}]
  (assoc s :model-session command :room-route (when-not (= "off" route) route)))

(defn- fold [state {:keys [op command proposal decision enabled text position] :as row}]
  (let [s (-> state (assoc :position position) (assoc-in [:receipts command] row))]
    (case op
      (:ask-model :steer-model :guidance-taken :stop-model :model-result :model-published) (turn/fold state row)
      :decide-workflow (cond-> (assoc-in s [:workflow-decisions (:scorecard row)] row)
                         (= decision :approved) (assoc :installed (:scorecard row) :workflow-version position))
      :refresh-workspace (assoc-in s [:roster (:agent row) :session] command)
      :set-room-model (cond-> (assoc (room-model s row) :model-version position)
                        (:program row) (automation/project (assoc row :action "wiki")))
      (:add-agent :set-agent) (agents/change s row)
      (:create-room :create-memory :rename-memory :link-memory) (update s :catalog directory/change row)
      :install-checklist (assoc s :guide-version position
                                :checklist {:command command :fields (str/split text #" ")})
      :wiki-skip (assoc-in s [:activities (:activation row) :plan :cursor] (:cursor row))
      (:set-monitor :monitor-tick :observation-result) (automation/project s row)
      :set-guide (assoc s :guide-enabled enabled :guide-version position)
      :access (throw (ex-info "Unscoped access record requires a fresh demo" {:reason :unsupported}))
      :grant-policy (assoc s :grant-policy {:frozen (:frozen row) :basis position})
      :membership (access/apply-change s row)
      :wiki-note (-> s (draft/index-submission (:submission row))
                     (assoc-in [:wiki-notes (:message row)] (get-in row [:submission :id])))
      :propose-file (draft/index-submission s (:submission row))
      :propose (assoc-in s [:pending command] row)
      :experiment (-> s (update :experiment-order (fnil conj []) command) (assoc-in [:experiments command] row) (assoc-in [:pending command] row))
      :resolve (let [candidate (get-in s [:pending proposal])]
                 (cond-> (update s :pending dissoc proposal)
                   (= :experiment (:op candidate)) (assoc-in [:experiments proposal :review] row)
                   (and (= :propose (:op candidate)) (= decision :approved)) (assoc :page (:text candidate) :basis position)))
      s)))

(def initial {:agent-version 0 :roster {} :guide-enabled true :guide-version 0 :position 0 :relationships {} :basis 0 :pending {}
              :page "Confirm contact details and a preferred callback time before review."})

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn experiment-history
  "The cursor counts earlier submissions. Later reviews never move a page boundary."
  [{:keys [experiment-order experiments] :or {experiment-order []}} before]
  (let [end (or before (count experiment-order))
        start (max 0 (- end 20))]
    (require! (<= 0 start end (count experiment-order)) :invalid)
    {:older (when (pos? start) start)
     :rows (mapv (fn [id]
                   (let [{:keys [parent review] :as row} (experiments id)]
                     (assoc (select-keys row [:command :position :study-id :budget :scenario :evidence :parent])
                            :parent-position (get-in experiments [parent :position])
                            :decision (:decision review)
                            :decision-position (:position review))))
                 (rseq (subvec experiment-order start end)))}))

(defn comparisons
  "Bind trusted display exports once. Their IDs are stable under reordering."
  [data]
  (let [reports (if (map? data) [data] data)]
    (require! (and (vector? reports) (<= 1 (count reports) 32)
                   (every? #(and (= :simmis/paired-v1 (:format %)) (string? (:title %))
                                 (vector? (:rows %)) (<= 1 (count (:rows %)) 32)) reports)) :invalid)
    (mapv (fn [r]
            (cond-> {:id (str (hasch/uuid r)) :title (:title r) :data r}
              (:review r) (assoc :split (get-in r [:dataset :split]))))
          (distinct reports))))

(defn- read-comparison [reports id]
  (let [entry (if id (some #(when (= id (:id %)) %) reports) (first reports))]
    (require! (or (nil? id) entry) :missing)
    {:comparison (:data entry) :selected (:id entry) :reports (mapv #(dissoc % :data) reports)}))

(defn- record! [{:keys [state notify!] :as host} actor {:keys [op command basis proposal decision] :as cmd}]
  (let [s @state
        request (assoc cmd :actor actor)
        ;; Recheck the current attachment even on replay. Only a new
        ;; command needs to fork the file store and prepare a review.
        suggestion (when (= op :propose-file) ((:prepare-suggestion host) request))
        prior (get-in s [:receipts command])]
    (if prior
      (do (require! (= request (dissoc prior :position :evidence :native :starter :program :identity :submission)) :conflict)
          (own/transact! (:conn host) (:ticket host) [])
          {:receipt prior})
      (do
        (case op
          (:add-agent :set-monitor) nil
          :decide-workflow
          (do
            (require! (= :desktop-studio (:id (:control host))) :denied)
            (let [id (:scorecard cmd)
                  report (:report (evaluation/read-report host id))]
              (require! (and (= basis (:workflow-version s 0))
                             (nil? (get-in s [:workflow-decisions id]))) :stale)
              (when (= :approved decision)
                (require! (= basis (get-in report [:policy :basis])) :stale)
                (require! (:screening-passed? report) :invalid))))
          :refresh-workspace
          (let [a (get-in s [:roster (:agent cmd)])
                w (some #(when (and (:workspace/default? %) (= (:workspace cmd) (str (:workspace/id %)))) %)
                        (ws/workspaces (:control host) (:actor a)))]
            (require! (and (:active a) (= actor (:owner a)) (:models host)) :denied)
            (require! (and w (= basis (:position s))) :stale)
            (require! (not (or @(get-in host [:models :active]) (:endpoint @(:notebook host)))) :busy)
            (journal/acknowledge-duplicate! host)
            (ws/discard! w))
          :set-room-model
          (let [models (:models host)]
            (require! (and models (or (= "off" (:route cmd)) (some #{(:route cmd)} (:routes models)))) :denied)
            (require! (= basis (:model-version s 0)) :stale)
            (require! (nil? @(:active models)) :busy))
          :set-agent (when-let [route (:route cmd)]
                       (require! (and (= "contextual" (:policy cmd))
                                      (or (#{"off" "inherit"} route)
                                          (some #{route} (get-in host [:models :routes])))) :denied))
          :link-memory
          (let [desk (:mount-destination host)]
            ;; A fork retains its original interpreter and mounts. Require the
            ;; manager to finish or explicitly refresh it before changing access.
            (when (not= "default" (:mode cmd))
              (require! (not (or (some-> desk :models :active deref)
                                 (:endpoint @(:notebook desk))
                                 (seq (ws/workspaces (:control desk))))) :busy)))
          (:create-room :create-memory :rename-memory) nil ; directory/change validates before append
          (:wiki-note :propose-file) nil ; the caller rechecks the path before preparing a fork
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
          :grant-policy (require! (= basis (:basis (access/grant-policy s))) :stale)
          :membership (access/validate! host s cmd)
          :resolve (let [candidate (get-in s [:pending proposal])]
                     (require! (and candidate (or (= :experiment (:op candidate)) (= decision :rejected) (= (:basis s) (:basis candidate)))) :stale)))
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
                    (:add-agent :set-agent) (agents/prepare s request)
                    :create-room (assoc request :native (str (random-uuid)) :starter (bootstrap/prepare!))
                    :wiki-note (assoc request :submission ((:submit-note host) request (automation/wiki-note host (assoc request :room (:wiki-room host)))))
                    :propose-file (assoc request :submission (suggestion))
                    :experiment (assoc request :evidence (evidence cmd))
                    request)]
          (try {:receipt (journal/record! host fold row)}
               (finally (notify!))))))))

(def mail {:source "demo-mail/inbox/001" :revision "1"
           :fields {:name "Priya Example" :contact "priya@example.invalid"
                    :summary "I live in Toronto. Could we schedule a consultation about extending my work permit? I prefer an afternoon call."}})

(defn- mail-id [owner] (str (hasch/uuid [::source owner (:source mail) (:revision mail)])))

(defn- automations [{:keys [guide control] :as host}]
  (let [{:keys [plans outstanding]} (scheduler/activity control)]
    {:evaluation? (boolean (seq (:comparisons host))) :monitor (automation/view host) :guide (speaker/snapshot guide)
     :plans (mapv #(-> % (update :id str) (update :agent-id str)
                       (update :next-fire inst-ms) (update :last-run (fn [t] (some-> t inst-ms)))) plans)
     :outstanding (mapv #(-> % (update :id str) (update :schedule str) (update :agent-id str)
                             (update :definition str) (update :intended inst-ms)) outstanding)}))

(defn- observe [{:keys [state control run owner people source] :as host} args]
  (let [s @state]
    (cond-> (assoc (merge (conversation/window host args) (select-keys s [:page :basis :checklist]))
                   :sharing (agents/sharing s) :guide-version (:guide-version s) :guide-enabled (:guide-enabled s)
                   :journal-position (:position s) :speaker speaker/label
                   :pending (->> (:pending s) vals (filter #(= :propose (:op %))) (sort-by :position) vec)
                   :experiments (vec (sort-by :position > (vals (:experiments s))))
                   :people people
                   :members (agents/members owner people s)
                   :agent-version (:agent-version s) :manage-agents? (= owner (:actor args))
                   :agents (into [{:name speaker/label :handle "@guide" :policy :addressed
                             :active (:guide-enabled s) :operations []}] (map #(if (:admin? args)
                                                     (assoc (agents/effective s %) :template (agents/template-prompts (:persona %))
                                                              :preferred (get-in host [:models :preferences (:persona %)]))
                                                     (dissoc % :instructions))
                                                   (agents/visible s)))
                   :recent (->> (vals (:receipts s)) (remove #(or (#{:membership :grant-policy :monitor-tick :observation-result} (:op %)) (directory-ops (:op %)))) (sort-by :position)
                                (take-last 12) (mapv #(select-keys % [:op :position :actor :enabled :decision]))))
      (and (:admin? args) (get-in host [:shop-study :card]))
      (assoc :simulation-card (get-in host [:shop-study :card]))
      (:admin? args) (assoc :automations (automations host))
      (and (:admin? args) (:models host)) (assoc :models (turn/view host))
      (and (:admin? args) (:review args))
      (assoc :selected-review ((:workspace-review host) {:review (:review args)}))
      (and (:admin? args) (:execution args))
      (assoc :selected-execution (draft/projection (:file-conn host) (:actor args)
                                                   (:execution (notebook/lookup host (:actor args) (:execution args)))))
      (:admin? args) (assoc :executions (mapv (partial draft/projection (:file-conn host) (:actor args))
                                                (notebook/history host (:actor args))))
      (and source (:admin? args)) (assoc :source source)
      run (assoc :mail (assoc mail :case (mail-id owner))
                 :units (str (get (r/run-balance control run) intake/unit 0M))))))

(def can? access/can?)

(declare directory-view)

(defn- shared-writer? [host actor]
  (let [{:keys [catalog scope]} (directory-view host actor)]
    (boolean (some #(contains? (:rights %) :decide) (memory/paths catalog scope {:room "team"})))))

(defn- permitted-action? [host actor op action writer?]
  (or (can? host actor action)
      ;; File mutations still require :decide on the exact path in file-operation!.
      (and (file-ops op) (not= op :evaluate) @writer?)))

(defn available-tools [host actor]
  ;; A personal room can outlive access to the shared room.
  (let [writer? (delay (shared-writer? host actor))]
    (for [[op [description action props required]] catalog
          :when (and (can? host actor :signed-in)
                     (or (permitted-action? host actor op action writer?)
                         (and (room-ops op) (get-in host [:personal actor])
                              (#{:read :contribute :manage-agents} action))))]
      {:name (str "simmis_" (name op)) :description description
       :inputSchema (object props required)})))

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

(defn- directory-owner? [host actor]
  (and (some? (directory-version host)) (= actor (:owner host)) (can? host actor :admin)
       (some-> (:studio host) (can? actor :admin))))

(defn- directory-view [host actor]
  (let [admin? (directory-owner? host actor)
        ;; All readers see the current titles. Only visible paths leave the server.
        catalog (or (some-> host :studio :state deref :catalog)
                    (directory/seed (:owner host)))
        personal (get-in host [:personal actor])
        catalog (if personal (directory/with-personal catalog actor personal) catalog)
        rooms (into (cond-> (basic-rooms host actor) personal (conj personal))
                    (filter #(when-let [room (room-host host %)] (can? room actor :read)))
                    (when admin? (:created catalog)))
        scope (directory/scope catalog actor rooms
                               (if admin? 0 (access/revision @(:state host) actor)) admin?)]
    {:catalog catalog :scope scope :visible rooms :admin? admin?}))

(defn stage-recording!
  "Boot only, before clients are admitted. Use the ordinary proposal journal
   and review permissions. No RPC accepts a recording or a prepared cut."
  ([host room command changes] (stage-recording! host room command changes nil))
  ([host room command changes previous]
   (let [actor (:owner host)
         desk (room-host host room)
         memory (:native-id desk)
         conn ((:file-conn host) memory)
         {:keys [scope catalog]} (directory-view host actor)
         grant (memory/admit catalog scope room [memory :main] :propose)
         access {:id memory :generation (:generation grant) :rights #{:read :propose}
                 :grant (select-keys grant [:epoch :revision])}]
     (require! (and (directory-owner? host actor) (can? desk actor :admin)) :denied)
     (if-let [prior (get-in @(:state desk) [:receipts command :submission])]
       (do (require! (= previous (:previous prior)) :conflict) prior)
       (let [source (get-in @(:state desk) [:review-cuts previous])
             prepare (fn [request]
                       (when previous
                         (require! (and (= access (:access source))
                                        (not (get-in @(:state desk) [:successor previous]))
                                        (not (files/review-decision conn actor previous (:cut source)))) :stale))
                       #(cond-> (draft/stage-recording! conn actor access request changes)
                          previous (proposal/link source false)))]
         (get-in (record! (assoc desk :prepare-suggestion prepare)
                          actor {:op :propose-file :room room :memory memory :command command
                                 :generation (:generation grant) :basis (files/head conn)})
                 [:receipt :submission]))))))

(declare review-index)

(defn- settings [host actor]
  ;; Neither a room role nor a system role implies the other. Never expose
  ;; provider credentials, filesystem paths or a catalog of other accounts.
  (cond-> {:personal {:name (get (:people host) actor)}}
    (can? host actor :admin) (assoc :memberships (access/roster host))
    (directory-owner? host actor) (assoc :organization {:manage-directory? true})
    (and actor (= actor (:operator host))) (assoc :system {:template (:template host)
                                                               :grant-policy (access/grant-policy @(:state host))})))

(defn- describe [host actor]
  (let [{:keys [catalog scope visible admin?]} (directory-view host actor)
        reviews (review-index host actor visible)
        permissions (fn [{:keys [id personal?] :as room}]
                      (assoc room
                             :book (books/visible (room-host host id) actor)
                             :shop-study? (boolean (and (:shop-study (room-host host id))
                                                         (some-> (room-host host id) (can? actor :admin))))
                             :evaluation? (boolean (and (seq (:comparisons (room-host host id)))
                                                        (some-> (room-host host id) (can? actor :admin))))
                             :run-history? (boolean (some-> (room-host host id) (can? actor :admin)))
                             :manage-room? (boolean (some-> (room-host host id) (can? actor :manage-agents)))
                             :manage-links? (boolean (and admin? (not personal?) (some-> (room-host host id) (can? actor :admin))))))]
    (cond-> (-> (directory/describe catalog scope visible admin?)
                (update :directory #(mapv permissions %))
                (assoc :settings (settings host actor)))
      (seq reviews) (assoc :workspace-reviews reviews))))

(defn- briefing [host actor {:keys [offset] :or {offset 0}}]
  (let [rooms (take 13 (drop offset (sort (:visible (directory-view host actor)))))]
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
    (require! (= memory (get-in catalog [:rooms room :native])) :denied)
    (require! (= generation (:generation (memory/admit catalog scope room [memory :main] :read))) :stale)
    (period/journal-view ((:file-conn host) memory) room interval)))

(defn- find-visible [host actor cmd]
  (let [{:keys [catalog scope admin?]} (directory-view host actor)]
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
                       (get-in catalog [:memories id]))]
         (require! (and (= generation (:generation basis))
                        (or room (and admin? (= actor (:owner basis))))) :denied)
         (files/search ((:file-conn host) id) terms nil))))))

(defn- document [host actor {:keys [room memory generation]}]
  (let [{:keys [catalog scope visible]} (directory-view host actor)
        basis (memory/admit catalog scope room [memory :main] :read)]
    (require! (= generation (:generation basis)) :stale)
    (if-let [source ((set visible) (get-in catalog [:memories memory :source]))]
      (assoc (select-keys @(:state (room-host host source)) [:page :basis])
             :room room :memory memory :generation generation)
      {:room room :memory memory :generation generation :files-only? true})))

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

(defn- file-operation! [host actor {:keys [op room memory generation revision path command] :as cmd}]
  (let [{:keys [catalog scope admin?]} (directory-view host actor)
        entry (get-in catalog [:memories memory])
        action (if (#{:file-history :files :wiki :knowledge} op) :read :decide)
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
           (assoc target :wiki-query
                  (fn [query]
                    (locking (:state host)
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
                   (collections/managed? path) (collections/browse snapshot request)
                   (:compact cmd) {:document (files/compact-document snapshot request)}
                   :else (block-editor/browse snapshot request)))
        :file-receipt {:recorded (files/receipt conn actor command)}
        (:edit-block :save-file :save-entity :install-crm :install-evidence :extend-crm :save-collection)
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

(defn- execute! [{:keys [dispatch! owner state] :as host} actor op args]
  (locking state
    (try
      (let [[_ action props required] (get catalog op)]
        ;; Memory reads are authorized by the exact mount in document/file-operation!.
        (require! (and action (permitted-action? host actor op
                                                  (if (#{:document :knowledge :files :wiki :file-history} op) :signed-in action)
                                                  (delay (shared-writer? host actor)))) :denied)
        (let [args (cond-> args
                     (#{:approved :rejected} (:decision args)) (update :decision name))]
          (require! (valid? (object props required) args) :invalid)
          (let [cmd (cond-> (assoc args :op op) (:decision args) (update :decision keyword))
                id (mail-id owner)]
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
              (:file-history :evaluate :files :wiki :knowledge :edit-block :save-file :file-receipt :install-crm :install-evidence :extend-crm :save-entity :save-collection) (file-operation! host actor cmd)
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
                    mine? (if prior (= actor (:actor prior)) (= (keyword actor) (:from post)))]
                (when (and mine? post (= op :recover))
                  (conversation/post! host actor
                                      (cond-> {:command (:command cmd) :text (:content post)}
                                        (:in-reply-to post) (assoc :reply (str (:in-reply-to post))))))
                {:recorded mine?})
              :post (do (require! (not (contains? (:receipts @state) (:command cmd))) :conflict)
                        (if-let [review (:review cmd)]
                          (do
                            (require! (and (can? host actor :admin) (not (:reply cmd)) (not (:share cmd))) :denied)
                            (let [row ((:workspace-review host) {:review review :op ::summary})]
                              (conversation/comment! host actor (:command cmd) row (:text cmd))))
                          (conversation/post! host actor cmd)))
              :book-report (books/read-report host actor cmd)
              :shop-study (do
                            (require! (or (nil? (:report cmd))
                                          (= (:report cmd) (get-in host [:shop-study :card :id]))) :missing)
                            (or (:shop-study host) {:error :missing}))
              :evaluation-report (read-comparison (:comparisons host) (:report cmd))
              (:benchmark :scorecard :benchmark-receipt)
              (do (require! (= :desktop-studio (:id (:control host))) :denied)
                  (case op
                    :benchmark (evaluation/submit! host actor (:command cmd) (select-keys cmd [:source :citation :parent]))
                    :benchmark-receipt (evaluation/receipt host actor (:command cmd))
                    :scorecard (let [result (evaluation/status host (:id cmd))]
                                 (assoc result :selection (:id cmd) :starter evaluation/starter
                                        :installed (:installed @state) :version (:workflow-version @state 0)
                                        :review (get-in @state [:workflow-decisions (get-in result [:report :id])])))))
              :experiment-history (experiment-history @state (:before cmd))
              :study study
              (:decide-workflow :refresh-workspace :set-room-model :add-agent :set-agent :set-monitor :set-guide :install-checklist :experiment :propose :wiki-note :propose-file :resolve :membership :grant-policy :create-room :create-memory :rename-memory :link-memory)
              (do (when (and (= op :set-agent) (:models host) (not (get-in @state [:receipts (:command cmd)])))
                    (let [active (:run @(:active (:models host)))]
                      (require! (not= (:agent cmd) (get-in @state [:turns active :agent])) :busy)
                      (require! (nil? (:endpoint @(:notebook host))) :busy)))
                  (require! (nil? (conversation/message (:control host) (:command cmd))) :conflict)
                  (let [result (record! host actor cmd)]
                    (when (or (= op :set-monitor) (and (= op :set-room-model) (:agent cmd)))
                      (automation/supervise! host fold))
                    (when (= op :set-agent) (turn/retire! host (:agent cmd)))
                    (if (#{:wiki-note :propose-file} op)
                      {:receipt {:command (:command cmd) :review (get-in result [:receipt :submission :id])}}
                      result)))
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
    (let [desk (room-host host room)
          state @(:state desk)
          turn (get-in state [:turns (str run-id)])
          scope (assoc (agent-scope host initiator room agent) :room room :actor (:actor p) :turn turn)]
      (if-let [id (get-in turn [:maintenance :memory])]
        (do
          (require! (and (= :enabled (get-in state [:activities (:activation turn) :plan :state]))
                         (= id (get-in scope [:catalog :rooms room :native]))) :denied)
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
        (locking (:state host)
          (let [{owner :actor turn :turn} (run-scope host control-id run-id)]
            (if run
              ;; SCI has no tool-call actor. Bind it to the active desktop
              ;; assignment. Maintenance has its own narrower tool policy.
              (require! (and (= :running (:status turn)) (= owner (:endpoint turn))
                             (not (:maintenance turn))) :denied)
              (require! (= owner actor) :denied)))
          (fn [op {:keys [memory] :as input}]
            (if (= :room-db op)
              ;; Only the SCI path above supplies a Run. It has already
              ;; checked the live assignment, initiator and execution policy.
              (do (require! run :denied)
                  @(:conn (room-host host room)))
              (let [[grant basis]
                    (locking (:state host)
                      (let [{:keys [catalog scope room turn]} (run-scope host control-id run-id)
                            basis (get-in turn [:maintenance :basis])]
                        (require! (or (nil? basis) (nil? (:revision input)) (= basis (:revision input))) :stale)
                        [(if (= op :query-view)
                           (memory/recheck! catalog scope (:grant input))
                           (memory/admit catalog scope room [memory :main] :read))
                         basis]))]
                (memory-read ((:file-conn host) memory) op
                             (cond-> (assoc input :generation (:generation grant))
                               (= op :query-description) (assoc :grant grant)
                               basis (assoc :revision basis)))))))))))

(defn- memory-access
  "What a Run of host's rooms mounts at /memories (`memory-fs/provider`):
   the Memories its assignment may read for its initiator, and the check
   each operation makes against the live Run (`memory-fs/admit`)."
  [host]
  {:memories
   (fn [{:keys [run-id room-id]}]
     (when (room-of host room-id)
       (locking (:state host)
         (when (run-principals host room-id run-id)
           (let [{:keys [catalog scope room]} (run-scope host room-id run-id)]
             (mapv (fn [{[id] :target}]
                     {:id id :native? (= id (get-in catalog [:rooms room :native]))})
                   (memory/paths catalog scope {:room room})))))))
   :allowed?
   (fn [{:keys [run-id room-id]} id action]
     (boolean
      (when (room-of host room-id)
        (locking (:state host)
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
        memories (locking (:state host)
                   (let [{:keys [catalog scope]} (directory-view host (:owner desk))]
                     (mapv (comp first :target) (memory/paths catalog scope {:room room}))))]
    (memory-fs/attach! control (:file-conn host) memories
                       (fn [id]
                         {:room room :target [id :main] :fence (:state host)
                          :current (fn [_] (throw (ex-info "Adoption from a workspace is not open" {:reason :denied})))
                          :decision (constantly nil)}))
    ((if fresh? ws/open! ws/default!) control endpoint)))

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

(defn- workspace-review
  "Read and decide under the same directory and desk locks as admission.
   The client can name a cut, never supply its bytes, payer or reviewer."
  [host desk actor room {:keys [op run command decision review onto]}]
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
        _ (require! (and id (if author (can? desk actor :admin)
                                      (and (= actor (:actor turn)) (= :completed (:status turn))))) :denied)
        {:keys [scope catalog]} (if author (directory-view host author) (agent-scope host actor room agent))
        grant (memory/admit catalog scope room target :propose)
        _ (require! (and (= (:generation access) (:generation grant))
                         (= (:grant access) (select-keys grant [:epoch :revision]))) :stale)
        human (directory-view host actor)
        ;; A proposal-only mount cannot publish. The reviewer must hold
        ;; independent authority over the original project or owned Memory.
        _ (if-let [source (get-in catalog [:memories memory :source])]
            (memory/admit (:catalog human) (:scope human) source target :decide)
            (require! (and (:admin? human) (= actor (get-in catalog [:memories memory :owner]))) :denied))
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
              :approved (draft/publish-workspace! conn actor workspace-proposal onto)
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
                     :comparisons (mapv (partial comparison/review-file source (assoc main :basis (:basis cut))) notes)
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
  (let [room (get args :room "team")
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

(defn- link-authorized? [host actor {:keys [destination memory]}]
  (let [{:keys [catalog]} (directory-view host actor)
        {:keys [owner source]} (get-in catalog [:memories memory])
        manages? #(when-let [desk (room-host host %)] (can? desk actor :admin))]
    (and (get-in catalog [:rooms destination]) (manages? destination)
         (if source (manages? source) (= actor owner)))))

(defn- wiki-destination [host actor room]
  (let [{:keys [catalog scope]} (directory-view host actor)
        id (get-in catalog [:rooms room :native])]
    (require! (and id (not (get-in catalog [:rooms room :personal?]))) :denied)
    (assoc (select-keys (memory/admit catalog scope room [id :main] :propose)
                        [:generation :epoch :revision]) :memory id)))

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
      (if (and (map? args) target (can? host actor :signed-in)
               (or (not admin-op?) (directory-owner? host actor))
               (or (not= op :link-memory) (link-authorized? host actor args))
               (not (and (#{:create-room :create-memory} op) (reserved-id? host (:command args))))
               (or (not (contains? args :room)) (room-ops op)))
        (let [room (get args :room "team")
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
                        (= op :link-memory) (assoc :mount-destination (room-host host (:destination args)))
                        ;; The catalog lives on the studio journal. Team readers
                        ;; also need a fresh projection when their paths change.
                        (or (and (= op :link-memory) (= "team" (:destination args)))
                            (and (= op :rename-memory)
                                 (get-in @(:state target) [:catalog :rooms "team" :links [(:memory args) :main]])))
                        (assoc :notify! (:notify! host))
                        (#{:workspace :execution :model-context :ask-model :source} op) (assoc :file-conn (:file-conn host))
                        (#{:model-context :ask-model :repl :benchmark} op)
                        (assoc :read-source #(cited-file host actor (:room args) op %))
                        (#{:agent-memories :model-context :ask-model} op)
                        (assoc :discover #(agent-catalog host actor (get args :room "team") %))
                        (= :ask-model op)
                        (assoc :wiki-cursor (::cursor host)
                               :approved-summary (fn [memory item]
                                                   (when (= memory (get-in @(:state target) [:turns (:last-run item) :maintenance :memory]))
                                                     (approved-summary host target actor room item)))
                               :workspace! #(agent-workspace host (get args :room "team") % (or (:activation args) (:review args))))
                        (#{:post :workspace :workspace-review :decide-workspace :ask-model :model-context} op)
                        (assoc :workspace-review #(workspace-review host target actor (get args :room "team") %))
                        (#{:repl :adopt-draft} op)
                        (assoc :draft-config #(draft-config host target actor (:room args) %))
                        (and (= :repl op) (:draft args))
                        (assoc :evaluate-draft!
                               (fn [source opts]
                                 (draft/evaluate! (:control target)
                                                  (draft-config host target actor (:room args) source)
                                                  source opts))))
              reply (execute! context actor op (if (or path-op? (#{:repl :adopt-draft :propose-file} op)) args (dissoc args :room)))
              result (if (#{:workspace :wiki-history :message-history :run-history :file-history :model-run} op)
                       (link-history host actor op args reply)
                       reply)]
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

(defn drive-wiki!
  "Drive one bounded batch from the room clock. No model IO inside either
   fence. Admission journals the cursor and Run together before launch."
  [root {:keys [state delivery monitor-service] :as desk} id clock]
  (locking (:state root)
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

(defn with-workspace [control run owner people dispatch! notify! serve & [policy]]
  (let [conn (get-in control [:store :conn])
        workflow (hasch/uuid [::workspace owner])]
    (journal/install! conn)
    (conversation/install-time-index! conn)
    (agents/install! conn)
    (access/install! conn)
    (own/install! conn)
    (let [ticket (own/acquire! conn workflow (hasch/uuid [::workspace 1]) (own/active @conn workflow))
          state (atom initial)
          delivery (delivery/owner state)
          desk {:drive-wiki! (:drive-wiki! policy) :monitor-service (atom nil) :limited? (:limited? policy) :history-pages (atom []) :projection (fn [s row] (or (agents/projection s row) (access/projection s row))) :ticket ticket :workflow workflow :conn conn :notebook (atom {}) :evaluation (atom {})}]
      (try
        (reset! state (reduce fold (cond-> initial
                                     (= :desktop-studio (:id control))
                                     (assoc :catalog (directory/seed owner) :page "Record the hypothesis, baseline and evidence for each experiment.")
                                     (and (nil? run) (not= :desktop-studio (:id control)))
                                     (assoc :page "Record the room’s working notes here."))
                              (journal/events desk)))
        (let [models (turn/open! control notify!)
              guide (speaker/open! control)
              host (assoc desk :guide guide :control control :run run :owner owner :people people
                          :models models :state state :delivery delivery
                          :dispatch! dispatch! :notify! notify!)]
          (try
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
