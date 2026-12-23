(ns is.simm.desktop.contract
  "Operation names, required permissions and request schemas shared by the
   desktop and MCP. Authorization still runs on every invocation."
  (:require [clojure.string :as str]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.directory :as directory]))

(def wiki-batch-chars 12000)
(def text-field {:type "string" :minLength 1 :maxLength 4000})
(def id-field {:type "string" :format "uuid"})
(defn object [properties required]
  {:type "object" :properties properties :required required :additionalProperties false})

(def directory-ops #{:create-room :create-memory :rename-memory :link-memory})
(def file-ops #{:file-history :evaluate :files :wiki :knowledge :edit-block :save-file :sync-files :file-receipt :save-entity :install-crm :install-evidence :extend-crm :save-collection})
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
   :files ["Read a Memory tree, optional document and revision history. Request download for original file bytes as base64. Select revision, db-commit or as-of (Unix milliseconds), locate a block by UUID. Folder (/ for root) or search returns 100 path entries per page without bodies. Open a Types file to list entities, optionally filtered by property and equals. Use as-type to preview a page form, focused for linked entries, compact for one file or record card. Omit room for direct ownership." :read
           (assoc file-selector :path text-field :if-head text-field :download {:type "boolean"}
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
   :save-file ["Supply text or base64 at the observed revision. Text up to 32 KiB, documents, images and archives up to 1 MiB. Use create-only to prevent replacement." :admin
               (assoc file-fields :path text-field :inline {:type "boolean"} :text (assoc text-field :maxLength 32768 :minLength 0)
                       :correction (object {:part text-field :index {:type "integer" :minimum 0}
                                           :text (assoc text-field :maxLength 8192)
                                           :replacement (assoc text-field :minLength 0 :maxLength 8192)}
                                          [:part :index :text :replacement])
                      :base64 (assoc text-field :maxLength 1398104 :minLength 0) :create-only {:type "boolean"}
                      :command id-field :basis text-field) [:memory :generation :path :command :basis]]
   :sync-files ["Publish a reviewed GitHub folder change at an exact Memory basis. The caller supplies all bytes. No network access." :admin
                (assoc file-fields :command id-field :basis text-field
                       :repository text-field :commit text-field :folder text-field
                       :changes {:type "array" :minItems 1 :maxItems 128
                                 :items (object {:path text-field :remove {:type "boolean"}
                                                 :base64 (assoc text-field :minLength 0 :maxLength 1398104)}
                                                [:path])})
                [:command :memory :generation :basis :repository :commit :folder :changes]]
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
   :set-call-default ["Offer transcription when joining. Participants must still confirm consent." :admin
                      {:command id-field :enabled {:type "boolean"} :basis {:type "integer" :minimum 0}}
                      [:command :enabled :basis]]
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
   :import-transcript ["Share a short WebVTT meeting or plain screen narration (format narration) as one room post. Existing wiki automation may process it. No direct dispatch." :contribute
                       {:command id-field :title (assoc text-field :maxLength 120) :format {:type "string" :enum ["narration"]}
                        :text (assoc text-field :maxLength wiki-batch-chars)}
                       [:room :command :title :text]]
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

(def room-ops (into file-ops #{:book-report :shop-study :evaluation-report :calendar :wiki-history :message-history :run-history :agent-memories :model-context :ask-model :steer-model :stop-model :model-run :workspace-review :decide-workspace :refresh-workspace :set-room-model :add-agent :set-agent :execution :adopt-draft :repl :benchmark :decide-workflow :scorecard :benchmark-receipt :program :install-checklist :set-monitor :set-call-default :set-guide :source :document :workspace :post :import-transcript :propose :wiki-note :propose-file :resolve :receipt :recover}))

(defn- campaign-operations [study]
  {:study ["Read the recorded synthetic warehouse study." :read {} []]
   :experiment ["Save a candidate from the study, optionally branching from a prior candidate." :contribute
                {:command id-field :study-id text-field :parent id-field
                 :scenario {:type "string" :enum (mapv :name (:states study))}
                 :budget {:type "integer" :minimum 0}} [:command :study-id :scenario :budget]]})

(defn catalog [study]
  (reduce #(assoc-in %1 [%2 2 :room] {:type "string" :minLength 1 :maxLength 64})
          (assoc (cond-> operations study (merge (campaign-operations study)))
                 :rooms ["List accessible rooms and reviewable workspace proposals, including recent decisions." :signed-in {} []]) room-ops))

(defn valid? [{:keys [type format enum properties required minimum maximum minLength maxLength minItems maxItems items]} v]
  (case type
    "object" (and (map? v) (every? #(contains? v %) required)
                  (every? (fn [[k value]] (when-let [spec (properties k)] (valid? spec value))) v))
    "string" (and (string? v) (or (= 0 minLength) (not (str/blank? v))) (<= (count v) (or maxLength 4000))
                  (or (not= format "uuid") (= v (str (parse-uuid v))))
                  (or (nil? enum) (some #{v} enum)))
    "array" (and (vector? v) (<= minItems (count v) maxItems) (every? #(valid? items %) v))
    "integer" (and (integer? v) (<= minimum v (or maximum Long/MAX_VALUE)))
    "boolean" (boolean? v)
    false))
