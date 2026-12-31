(ns is.simm.desktop.contract
  "Operation names, required permissions and request schemas shared by the
   desktop and MCP. Authorization still runs on every invocation."
  (:require [clojure.string :as str]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.directory :as directory]
            [is.simm.desktop.issues :as issues]))

(def wiki-batch-chars 12000)
(def text-field {:type "string" :minLength 1 :maxLength 4000})
(def id-field {:type "string" :format "uuid"})
(defn object [properties required]
  {:type "object" :properties properties :required required :additionalProperties false})

(def people-ops #{:add-person :invite :set-role :set-status :change-credit :set-allowance :set-default-model :allow-programs :set-room-memory})
(def organization-ops
  "Changes to who and what exists. They belong to no single room."
  (into people-ops #{:ask-erasure :decide-erasure :create-room :create-memory :rename-room :rename-memory :link-memory
                     :add-member :remove-member :transfer :set-room-limit :set-programs :set-network :create-token :revoke-token}))
(def always-ops
  "What works when the disk is full, too: it only asks what became of a command, makes room, ends work or takes a right away."
  #{:receipt :recover :file-receipt :execution :stop-model :clear-screen :ask-erasure :decide-erasure :set-programs :allow-programs
    :set-network :set-room-memory :set-agent :set-room-model :set-room-limit :set-status :set-role :remove-member :revoke-token :withdraw-permission})
(def by-hand-ops "What a person does in the browser, and no program in their name." #{:decide-erasure})
(def proposal-ops "Proposals are branches of a Memory, made here or pushed." #{:read-proposal :save-draft :decide-proposal})
(def file-ops #{:git-status :git-sync :file-history :evaluate :files :wiki :knowledge :code :edit-block :arrange-files :save-file :file-receipt :save-entity :run-action :install-crm :install-evidence :extend-crm :save-collection
                :book-report :create-book :post-entry :reverse-entry})
(def max-bytes "Of an uploaded file." (* 16 1024 1024))
(def max-large-bytes "Of a file that is kept beside the history." (* 2 1024 1024 1024))
(def max-base64 (* 4 (quot (+ max-bytes 2) 3)))
(def file-fields {:memory text-field :generation {:type "integer" :minimum 1}})
(def ^:private in-proposal
  "Files of the Memory as it would be with a proposal, or for a change also `new`
   to begin a draft."
  {:proposal {:type "string" :maxLength 36}})
(def file-selector (assoc file-fields :revision text-field :db-commit id-field
                          :as-of {:type "integer" :minimum 0}))
(def collection-command (assoc file-fields :path text-field :command id-field :basis text-field))
(def create-fields {:command id-field :parent id-field :title (assoc text-field :maxLength 80)})

(def ^:private sample-fields
  {:seconds {:type "integer" :minimum 1 :maximum 60}
   :workers {:type "integer" :minimum 1 :maximum 2}
   :repetitions {:type "integer" :minimum 1 :maximum 100000}
   :seed {:type "integer" :minimum 0 :maximum 2147483647}})

(def model-fields {:thread id-field :review id-field :evaluation id-field :stack {:type "boolean"} :repair {:type "integer" :minimum 1 :maximum 2}
                   :max-microdollars {:type "integer" :minimum 1 :maximum 1000000000000}
                   :workflow (object {:path (assoc text-field :maxLength 512) :source-id id-field
                                      :output (assoc text-field :maxLength 512)
                                      :batch (object sample-fields (vec (keys sample-fields)))
                                      :timeout-ms {:type "integer" :minimum 1 :maximum 600000}}
                                     [:path :source-id :timeout-ms])
                   :activation id-field :messages text-field
                   :agent id-field :route text-field :direct id-field
                   :text text-field :message id-field :handoff id-field :continue-from id-field :citation text-field})

(def ^:private issue-fields
  {:title (assoc text-field :maxLength 200) :owner (assoc text-field :minLength 0 :maxLength 64)
   :helpers {:type "array" :maxItems 20 :items (assoc text-field :maxLength 64)}
   :due (assoc text-field :minLength 0 :maxLength 10)})

(def calendar-entry
  (object {:title (assoc text-field :maxLength 160)
           :from (assoc text-field :maxLength 22 :description "Start, YYYY-MM-DDTHH:mm with Z or ±HH:mm offset.")
           :until (assoc text-field :maxLength 22 :description "End, same format. At most 24 hours after start.")
           :people (assoc text-field :maxLength 200 :description "Optional names for the room to see. No invitations." )}
          [:title :from :until]))

(def chat-fields
  {:search (assoc text-field :maxLength 128) :thread id-field :before id-field :message id-field
   :limit {:type "integer" :minimum 1 :maximum 50}})

(def book-fields
  "What to read of a business book."
  {:view {:type "string" :enum ["statements" "trial" "journal" "accounts" "ledger"]}
   :from text-field :through text-field :account text-field
   :as-of-tx {:type "integer" :minimum 0 :maximum 253402300799999}
   :offset {:type "integer" :minimum 0 :maximum 100000000}})

(def ^:private sheet-edit
  "A change to a workbook, as `is.simm.sheet.book` describes them."
  (let [cells (assoc text-field :maxLength 24) flag {:type "boolean"} words (assoc text-field :maxLength 255 :minLength 0) reference (assoc text-field :maxLength 300)]
    (object {:sheet (assoc text-field :maxLength 31)
             :cell cells :formula (assoc text-field :maxLength 8192) :number {:type "number"} :text (assoc text-field :maxLength 32767 :minLength 0) :logical flag :clear flag
             :style (object (merge (zipmap [:bold :italic :underline :strike :wrap :top :bottom :left :right] (repeat flag))
                                   {:format words :ink words :fill words :align words :valign words :size {:type "number"}}) [])
             :add flag :rename (assoc text-field :maxLength 31) :remove flag :position {:type "integer" :minimum 0 :maximum 250}
             :insert cells :delete cells :size cells :pixels {:type "integer" :minimum 0 :maximum 2000}
             :merge cells :unmerge cells :freeze cells
             :filter cells :column cells :values {:type "array" :maxItems 10000 :items (assoc text-field :maxLength 32767 :minLength 0)} :unfilter flag
             :sort cells :by cells :descending flag
             :chart (assoc text-field :maxLength 20) :data cells :title words :at cells :remove-chart {:type "integer" :minimum 0 :maximum 1000}
             :series {:type "array" :minItems 1 :maxItems 50 :items (object {:name reference :name-ref reference :categories reference :values reference} [:values])}}
            [:sheet])))

(def batch-fields
  "Only options that identify a batch in simmis_simulation. Trials also take seconds."
  (assoc (dissoc sample-fields :seconds)
         :batch {:type "string" :enum ["start" "status" "cancel" "resume"]}
         :batch_id id-field :attempt id-field :verify {:type "boolean"}))

(def batch-guide
  (str "For the room owner, batch=start repeats a pinned playtest in the background from init, "
       "using consecutive seeds and the same inputs. Supply proposal, version, tip, path, seed, repetitions, "
       "seconds (integer 1–60), optional inputs JSON and workers (1 or 2). Same settings return the existing job. "
       "On start, verify=true runs every seed twice. Only repeatable?=true confirms identical states and final metrics. "
       "A mismatch refuses the batch. Replay checks repeatability only, never accuracy. "
       "With that pin and path use batch=status and batch_id for progress and final metric means. "
       "Report result-id, seed count and explanation with the figures. "
       "With at least two repetitions, sample-sd measures spread across seeds and mean-se estimates Monte Carlo error of the mean. "
       "Use batch=cancel or resume with batch_id and attempt. Resume a stopped batch from its saved seed. "
       "It does not change a live copy or accept a proposal."))

(def ^:private operations
  {:create-room ["Create a room only you can open, with its own Memory. The command id becomes the room id. Optional parent groups rooms without sharing access." :create-room
                 create-fields [:command :title]]
   :rename-room ["Rename a room you own." :signed-in
                 (assoc (dissoc create-fields :parent) :room id-field) [:command :room :title]]
   :rename-memory ["Rename a Memory you own without changing its room, attachments or file revisions." :signed-in
                   (assoc (dissoc create-fields :parent) :memory id-field) [:command :memory :title]]
   :create-memory ["Create a private standalone Memory. The command id becomes the Memory id. An optional parent Memory groups it." :create-memory
                   create-fields [:command :title]]
   :add-member ["Let a person read and post in a room you own. Private assistants rooms cannot be shared." :signed-in
                {:command id-field :room id-field :person id-field} [:command :room :person]]
   :remove-member ["Remove a person from a room you own, or leave a room. Their work under this membership ends." :signed-in
                   {:command id-field :room id-field :person id-field} [:command :room :person]]
   :transfer ["Hand a room or standalone Memory to someone who can already read it. An admin may do this once the owner is suspended." :signed-in
              {:command id-field :room id-field :memory id-field :person id-field} [:command :person]]
   :set-room-limit ["Limit what agents may spend in a room you own per calendar month (UTC), in microdollars. Without an amount there is no limit." :signed-in
                    {:command id-field :room id-field :microdollars {:type "integer" :minimum 0 :maximum 1000000000000}}
                    [:command :room]]
   :set-programs ["Choose which programs agents may run in a room you own: python, node and clojure, or none. With image they are from this image of the server from now on, by its name, or from the server itself if that is empty. Another image ends what runs. They run on the server, on the files of a Memory as the Run has it. An admin has to allow programs first." :signed-in
                  {:command id-field :room id-field :programs {:type "array" :maxItems 8 :items {:type "string" :enum ["python" "node" "clojure"]}}
                   :image {:type "string" :minLength 0 :maxLength 40}}
                  [:command :room :programs]]
   :set-network ["Choose what the programs of a room you own reach outside, from now on, also those that run already: off for nothing, packages for those of PyPI, npm, Maven Central and Clojars, sites to connect by https to the names in sites too, such as api.example.com or *.example.com, any for every public site, if an admin allowed that. Programs can send what the room has to a site that they reach. Without sites the names stay as they are." :signed-in
                 {:command id-field :room id-field :reach {:type "string" :enum ["off" "packages" "sites" "any"]}
                  :sites {:type "array" :maxItems 50 :items {:type "string" :minLength 3 :maxLength 253}}}
                 [:command :room :reach]]
   :add-person ["Create an account with its private assistants room. Returns a one-time invitation secret, shown only now. Role is user or admin." :manage-people
                {:command id-field :name (assoc text-field :maxLength 80) :email (assoc text-field :maxLength 254)
                 :role {:type "string" :enum ["user" "admin"]}} [:command :name :email]]
   :invite ["Replace the invitation of a person who has not joined yet." :manage-people
            {:command id-field :person id-field} [:command :person]]
   :set-role ["Make a person an admin or a user. Admins manage people. They cannot open rooms they are not in." :manage-people
              {:command id-field :person id-field :role {:type "string" :enum ["user" "admin"]}} [:command :person :role]]
   :set-status ["Suspend a person, ending their sessions and work, or restore them. Nothing they own is deleted." :manage-people
                {:command id-field :person id-field :status {:type "string" :enum ["suspended" "active"]}} [:command :person :status]]
   :create-token ["Create an access token, with which Git can act as you: read the Memories you can read and push branches where you may propose. Returns its secret, shown only now. Git asks for a user name, which may be anything, and takes the secret as the password." :signed-in
                  {:command id-field :name (assoc text-field :maxLength 80) :days {:type "integer" :minimum 1 :maximum 365}}
                  [:command :name]]
   :revoke-token ["End one of your access tokens at once." :signed-in
                  {:command id-field :token id-field} [:command :token]]
   :simulation-job [batch-guide :admin
                    (merge batch-fields file-fields
                           {:proposal id-field :version {:type "integer" :minimum 1} :tip text-field
                            :seconds (:seconds sample-fields)
                            :path (assoc text-field :maxLength 512)
                            :inputs (assoc text-field :maxLength 20000)})
                    [:memory :generation :path :proposal :version :tip :batch]]
   :read-proposal ["Read a proposal to change a Memory, including its versions, commits and changed files, what is missing before it is accepted, and what people say about it. On the latest draft, see proposal.evaluations for the owner’s optional checks by id and file. The rooms command lists proposals, and with each Memory the address for git clone as git. Reviewers find the branches of agents at the address with -review before .git. Supply version to compare an earlier one, path for a file whose texts were left out, and side as well for its original bytes as base64. The files command with this proposal reads its files, and everything else in the Memory with it. With effects=true, read instead which functions, sections and cells it changes, and what else in the Memory uses these, those of removed ones first. With findings=true, read instead what checks find in its Clojure code that they did not find before, such as text from a request that names a file. That can take a minute." :signed-in
                   {:memory id-field :proposal id-field :version {:type "integer" :minimum 1}
                     :path (assoc text-field :maxLength 512) :side {:type "string" :enum ["before" "after"]}
                     :effects {:type "boolean"} :findings {:type "boolean"}} [:memory :proposal]]
   :save-draft ["Save an edited text file in a draft, which is a proposal that nobody is asked to decide yet. Its author and those who can decide can read it, and the Memory stays as it is. Supply path, the complete text and as basis the revision of the Memory that you edited. Without proposal this begins a draft, which title can name. With the id of a draft it adds to that one. The room is where people discuss it. Propose it with decide-proposal." :signed-in
                (assoc file-fields :command id-field :room text-field :basis id-field :path (assoc text-field :maxLength 512)
                       :text {:type "string" :maxLength 262144} :proposal id-field :title (assoc text-field :maxLength 200))
                [:command :memory :basis :path :text]]
   :decide-proposal ["Accept, reject or withdraw a proposal, or propose or discard a draft. Accepting merges its commits into main. Supply as tip the commit you reviewed. Needs write access to the Memory, or to be the author for everything but accepting and rejecting. A title renames a draft that you propose." :signed-in
                     {:command id-field :memory id-field :proposal id-field :tip (assoc text-field :maxLength 40)
                      :decision {:type "string" :enum ["accepted" "rejected" "withdrawn" "proposed" "discarded"]}
                      :title (assoc text-field :maxLength 200)}
                     [:command :memory :proposal :tip :decision]]
   :change-credit ["Add to the credit the organization's allowances are paid from, or take away unused credit with a negative amount. In microdollars at provider list price." :manage-people
                   {:command id-field :microdollars {:type "integer" :minimum -1000000000000 :maximum 1000000000000}}
                   [:command :microdollars]]
   :set-allowance ["Set what a person may spend per month from the organization's credit, in microdollars. Without a person, set it for everyone who has no allowance of their own. Without an amount, a person gets that one again." :manage-people
                   {:command id-field :person id-field :microdollars {:type "integer" :minimum 0 :maximum 1000000000000}}
                   [:command]]
   :set-default-model ["Set the model that rooms created from now on start with, or off. Existing rooms keep theirs. Owners change it in their room. Agents can send what they read to the provider at the owner's cost." :manage-people
                       {:command id-field :route text-field} [:command :route]]
   :set-room-memory ["Limit how much of the server's memory the code of agents may keep, in megabytes: in one room, or without a room in each. Without an amount one room follows the others, and all follow the default, a quarter of the server's memory. With of \"programs\" it is the memory of programs that keep running, which has a limit of its own." :manage-people
                     {:command id-field :room id-field :megabytes {:type "integer" :minimum 64 :maximum 1048576}
                      :of {:type "string" :enum ["code" "programs"]}} [:command]]
   :allow-programs ["Let owners choose programs, Python or Node, that agents may run in their rooms, or stop that everywhere. With any_site owners may let them reach every public site; without the argument that stays as it is. Allow programs only if you trust everyone here." :manage-people
                    {:command id-field :enabled {:type "boolean"} :any_site {:type "boolean"}} [:command :enabled]]
   :ask-erasure ["Ask an admin to erase a large file of a Memory for good, in all versions and wherever the Memory has the same content. For who owns the Memory or its room. The admin sees who asks, the name and size of the file and the name of the Memory." :signed-in
                 (assoc file-fields :command id-field :room id-field :path text-field :revision text-field)
                 [:command :memory :generation :path :revision]]
   :decide-erasure ["Decide a request to erase a large file for good. An admin says approved, which cannot be undone, or refused. Who may ask can say withdrawn." :signed-in
                    {:command id-field :erasure id-field :decision {:type "string" :enum ["approved" "refused" "withdrawn"]}}
                    [:command :erasure :decision]]
   :git-status ["Read Git import availability or a Git review for a managed Memory. Optional path selects a file comparison." :admin
                (assoc file-fields :path text-field) [:memory :generation]]
   :git-sync ["Preview a configured pull or push. For an empty Memory without a remote, mode github previews an https://github.com/owner/repo URL in repository and an optional branch. Public by default. To use a personal connection supply its credential (id) and credential-version (revision) from git-status, never a token. Set keep to true for later reviewed pulls. Read git-status for progress or pass its connection to disconnect. Apply or discard only the reviewed token. Push exports reachable history." :admin
              (assoc file-fields :command id-field :review id-field
                     :repository (assoc text-field :maxLength 200) :branch (assoc text-field :maxLength 501)
                     :keep {:type "boolean"} :connection id-field :credential id-field :credential-version id-field
                     :mode {:type "string" :enum ["pull" "push" "github" "apply" "discard" "disconnect"]})
              [:memory :generation :command :mode]]
   :knowledge ["Read one Markdown outline and its outgoing references at a published revision. Supply path or explicit page/block identity, or alias to list exact name candidates without merging identities. Alternatively query current file contents by literal word prefixes using query. For graph reads select at most one Geschichte revision, Datahike db-commit or as-of (inclusive Unix milliseconds)." :read
               (assoc file-selector :path text-field :identity id-field :query (assoc text-field :maxLength 128) :alias {:type "string" :maxLength 256}) [:memory :generation]]
   :code ["Ask what the current files of a Memory define and use, as people name it: app.model.Task.run in Python, namespace/name in Clojure, doc/guide.md#use for a section, budget.xlsx#Costs!B3 for a cell, or a path. definitions says where that is, uses what refers to it, impact also what uses that and so on, with the distance, history which commits changed it. Answers name the revision and cite each file. They come from reading the source, so no uses found is a hint and no proof." :read
          (assoc file-fields :name (assoc text-field :maxLength 512) :question {:type "string" :enum ["definitions" "uses" "impact" "history"]})
          [:memory :generation :name :question]]
   :file-history ["Page through Memory ancestry without file bodies. Forks are the proposals that it has not taken. Pass older-commits as page. Omit page to return to latest." :read
                  (assoc file-fields :page id-field) [:memory :generation]]
   :files ["Read a Memory tree, optional document and revision history. Request download for original file bytes as base64. Select revision, db-commit or as-of (Unix milliseconds), locate a block by UUID. Folder (/ for root) or search returns 100 path entries per page without bodies. Open Schema/managed.edn with as-type to list the pages of a type, optionally filtered by property and equals. Use focused for linked entries, compact for one file or record card. With proposal read the Memory as it would be with that proposal in it. To change it there, send that and the revision as basis to save-file, save-entity, extend-crm, edit-block or arrange-files. This makes the next version, or a draft of your own that builds on it if it is not yours. With proposal new and a revision of the Memory these begin a draft. Omit room for direct ownership." :read
           (assoc (merge file-selector in-proposal) :path text-field :if-head text-field :download {:type "boolean"} :grid {:type "boolean"}
                  :as-type text-field :property text-field :equals text-field
                  :locate id-field :editing-roles text-field :reference-search (assoc text-field :maxLength 100)
                  :focused {:type "boolean"} :compact {:type "boolean"} :folder text-field :search (assoc text-field :maxLength 128) :after-path text-field) [:memory :generation]]
   :wiki ["Read one typed page or Entities/<uuid>.md with incoming and outgoing typed links, or list typed records with named fields. Select revision, db-commit or as-of. Filter by as-type and optional qualified property and equals. Pin revision with after-path for subsequent pages." :read
          (assoc file-selector :revision id-field :path text-field :as-type text-field :property text-field :equals text-field :after-path id-field)
          [:memory :generation]]
   :install-crm ["Install the contact and matter vocabulary at Schema/managed.edn in this Memory." :admin
                 (merge collection-command in-proposal) [:memory :generation :path :command :basis]]
   :install-evidence ["Add evidence, sourced claims and external identity candidates to an installed managed schema. No import or external fetch." :admin
                      collection-command [:memory :generation :path :command :basis]]
   :extend-crm ["Add a type, or an optional property of the type as-type, at Schema/managed.edn. The first type makes that file. Property is a lowercase slug and names either. A type can build on as-type and then has its properties too. A ref requires a target type and a choice its choices. A file is the path of any file in the Memory. Naming a choice property again adds choices to it." :admin
                (assoc (merge collection-command in-proposal) :as-type text-field :property text-field
                       :kind {:type "string" :enum ["type" "text" "integer" "decimal" "date" "boolean" "choice" "ref" "file"]} :target text-field
                       :choices {:type "array" :minItems 1 :maxItems 32 :items (assoc text-field :maxLength 100)})
                [:memory :generation :path :command :basis :property :kind]]
   :save-entity ["Give a Markdown page types and properties, or save the record Entities/<uuid>.md. Text is JSON containing roles (names of types), values (field UUID to string or string array, references use the IDs of pages, files their paths, dates are YYYY-MM-DD, decimals 12.50, yes or no is true or false), and body (Markdown). Without body an ordinary page keeps its text. Get fields from Schema/managed.edn." :admin
                 (assoc (merge collection-command in-proposal) :text (assoc text-field :maxLength 262144))
                 [:memory :generation :path :command :basis :text]]
   :run-action ["Run an action of this Memory, a file named *.action.clj, on its records as they are now. Text is JSON with a value for each input: page IDs, dates as YYYY-MM-DD, decimals as 12.50, true or false. Basis is the revision in which you read the action, and today your date. In a draft it is run again before the draft is accepted. Returns the sentence for what was done. Undo it with arrange-files, kind undo and the revision of the receipt." :admin
                (assoc (merge collection-command in-proposal) :action (assoc text-field :maxLength 512) :text (assoc text-field :maxLength 65536) :today (assoc text-field :maxLength 10))
                [:memory :generation :action :command :basis :text]]
   :save-collection ["Save a named table as Collections/<name>.edn with a role and optional exact property match." :admin
                     (assoc (merge collection-command in-proposal) :as-type text-field :property text-field :equals text-field)
                     [:memory :generation :path :command :basis :as-type]]
   :evaluate ["Evaluate an exact saved Clojure unit in your private Room SCI session. Use the unit ID returned by files." :admin
              (assoc collection-command :unit id-field) [:room :memory :generation :path :basis :unit :command]]
   :repl ["Run scratch Clojure in your private session of this room. Nobody else sees the result." :admin
          {:text (assoc text-field :maxLength 32768) :command id-field} [:room :text :command]]
   :execution ["Read your own execution receipt without starting work." :admin {:command id-field} [:command]]
   :preview-markdown ["Parse unsaved Markdown into inline editor sections without reading or publishing files." :read
                      {:path (assoc text-field :maxLength 512) :text (assoc text-field :maxLength 262144 :minLength 0)}
                      [:path :text]]
   :edit-block ["With kind promote give the part of a page at UTF-16 position an identity: the paragraph, table or list that begins there, with a heading its section, or else the list item around it. With move take identity to destination, to its end or before another UUID. Links to it follow. Supply the observed Memory basis." :admin
                (assoc (merge collection-command in-proposal) :kind {:type "string" :enum ["promote" "move"]}
                       :position {:type "integer" :minimum 0} :identity id-field :before id-field
                       :destination text-field)
                [:memory :generation :path :kind :command :basis]]
   :arrange-files ["Delete, move or bring back files as one revision. With kind delete list files by path. With move give each a destination, its full new path, and links to it are repaired. A path can be a folder. With restore, path gets the content it had at revision. With undo, everything that revision changed is taken back. With keep, a proposal keeps its version of the files that it and the Memory both changed, as files with that proposal shows them under conflicts. With hide, which only an owner may do, the files are deleted and nobody can read any version of them, also not of files deleted before, until show with the same paths. The receipt names copies that stay. Hidden is not erased: the server and existing Git clones still hold them, and Git reads are refused meanwhile." :admin
                   (assoc (merge file-fields in-proposal) :kind {:type "string" :enum ["delete" "move" "restore" "undo" "keep" "hide" "show"]}
                          :files {:type "array" :minItems 1 :maxItems 100
                                  :items (object {:path text-field :destination text-field} [:path])}
                          :path text-field :revision text-field :command id-field :basis text-field)
                   [:memory :generation :kind :command :basis]]
   :save-file ["Supply text or base64 at the observed revision. Any file up to 16 MiB, Office documents up to 4 MiB. People can upload larger ones in the browser or with Git LFS. Text of more than 256 KiB is stored but not shown or searched. Use create-only to prevent replacement. For an XLSX supply edits instead, done in order. Each names a sheet and one change: cell (B2 or a range) with formula, number, text, logical or clear and optionally style; insert or delete rows (3:4) or columns (B:C); size with pixels; merge, unmerge, freeze, filter with column and values, sort with by; chart with data, title and at; add, rename, remove or position for sheets. With create-only the edits make a new workbook that begins with Sheet1." :admin
               (assoc (merge file-fields in-proposal) :path text-field :inline {:type "boolean"} :text (assoc text-field :maxLength 262144 :minLength 0)
                       :correction (object {:part text-field :index {:type "integer" :minimum 0}
                                           :text (assoc text-field :maxLength 8192)
                                           :replacement (assoc text-field :minLength 0 :maxLength 8192)}
                                          [:part :index :text :replacement])
                       :edits {:type "array" :minItems 1 :maxItems 10000 :items sheet-edit}
                      :base64 (assoc text-field :maxLength max-base64 :minLength 0) :create-only {:type "boolean"}
                      :command id-field :basis text-field) [:memory :generation :path :command :basis]]
   :file-receipt ["Check a file or book command after interruption." :admin
                  (assoc file-fields :command id-field) [:memory :generation :command]]
   :program ["Read the room's active local Guide program and grants." :admin {} []]
   :install-checklist ["Set the room's @guide check workflow. Text contains one to twelve space-separated field keys." :admin
                       {:command id-field :text (assoc text-field :maxLength 240) :basis {:type "integer" :minimum 0}}
                       [:command :basis :text]]
   :set-monitor ["Approve or reject a published research suggestion by Run id, pause/resume/stop the approved plan, start a local diagnostic or enable wiki notes. Use wiki or follow with coverage=room, agent and route to process future public room posts from all participants including agents. The provider can receive these posts and project Memory. Journal and wiki edits require review. Omit both for on-demand review only. Use follow to enroll an existing activation. Use now for an immediate check of an hourly plan. Target controls by activation id. Use workspace automations.monitor.basis." :admin
                 {:command id-field :basis {:type "integer" :minimum 0}
                  :activation id-field :run id-field :agent id-field :route text-field :coverage {:type "string" :enum ["room"]} :action {:type "string" :enum ["now" "follow" "wiki" "approve" "reject" "start" "pause" "resume" "stop"]}}
                 [:command :basis :action]]
   :set-call-default ["Whether calls of the room are written down, or with kind video recorded, unless somebody turns it off. Both are on by default. Who joins is told, and everyone in a call can turn it off for that call." :admin
                      {:command id-field :enabled {:type "boolean"} :kind {:type "string" :enum ["transcript" "video"]} :basis {:type "integer" :minimum 0}}
                      [:command :enabled :basis]]
   :set-guide ["Enable or pause the bundled Guide at its observed version." :admin
               {:command id-field :enabled {:type "boolean"} :basis {:type "integer" :minimum 0}}
               [:command :enabled :basis]]
   :source ["Inspect the installed room starter or read a pinned file. Source is inert." :admin
            {:path text-field :revision text-field} []]
   :link-memory ["Attach a Memory you own to a room you are in (default read), or change its permission by attaching it again. Its owner or the room's owner may detach it. The room's owner sets the default. All members can read the files and history. Write permits direct human edits. Agents can only propose. The room's agents may read an attached Memory and send what they read, including its title and folder names, to their model provider." :signed-in
                 {:command id-field :destination id-field :memory id-field
                  :mode {:type "string" :enum ["attach" "detach" "default"]}
                  :permission {:type "string" :enum (vec (sort (keys directory/levels)))}} [:command :destination :memory :mode]]
   :document ["Check that a room can still read an attached Memory." :read
              {:memory text-field :generation {:type "integer" :minimum 1}} [:room :memory :generation]]
   :briefing ["Recent public conversation highlights and direct replies from accessible rooms, five per room. Pass next as offset." :signed-in
              {:offset {:type "integer" :minimum 0 :maximum 1000000}} []]
   :issues ["The issues of every room you can read: what has to be solved, who is responsible, who helps, until when and how far it is. Lists who can be asked in each room, and the last closed ones." :signed-in {} []]
   :screen-pictures ["When the pictures of a screen you shared were taken, in epoch milliseconds, the parts of its video and what was said. Supply at for one of the pictures." :read
                     {:share id-field :at {:type "integer" :minimum 0}} [:share]]
   :keep-screen ["Keep the video of a screen you shared for longer than 30 days, or not." :read
                 {:share id-field :keep {:type "boolean"}} [:share :keep]]
   :clear-screen ["Delete the video, the pictures and the recorded speech of a screen you shared. What was posted in the room stays." :read
                  {:share id-field} [:share]]
   :raise-issue ["Raise an issue in a room: a title, and optionally who is responsible (a person or agent id from issues), who helps and a due date (YYYY-MM-DD). It appears as a card in the room and is discussed in its thread. Supply message, the id of a post that starts a thread, to make that post the issue. You are asked to agree once it is solved." :contribute
                 (assoc issue-fields :command id-field :message id-field) [:command :title]]
   :change-issue ["Change an open issue: title, responsible, helpers, due date or stage. An empty owner or due removes it. Use the issue’s version as basis." :contribute
                  (assoc issue-fields :command id-field :issue id-field :basis {:type "integer" :minimum 1}
                         :stage {:type "string" :enum issues/stages}) [:command :issue :basis]]
   :settle-issue ["Say that an issue is solved, as whoever is responsible. The person who raised it then agrees or reopens it. If that is you, it is done at once. Use the issue’s version as basis." :contribute
                  {:command id-field :issue id-field :basis {:type "integer" :minimum 1} :note (assoc text-field :maxLength 1000)
                   :answer {:type "string" :enum ["solved" "agreed" "reopened"]}} [:command :issue :basis :answer]]
   :answer-request ["Decide about an action that an agent asks for under its answer, by the id in requests. Do it, no declines it, undo takes back what was done, and always does it and allows this action in this room without asking, until its file changes. That is for the owner of the room. Memory actions need edit rights. For a calendar entry only the requester can answer. Supply the complete event with do, or use no or undo. Today is your date." :contribute
                    {:command id-field :request id-field :event calendar-entry :today (assoc text-field :maxLength 10) :answer {:type "string" :enum ["do" "no" "undo" "always"]}}
                    [:command :request :answer]]
   :withdraw-permission ["Ask again before an action that is allowed in this room. See allowed in the workspace." :admin
                         {:command id-field :memory text-field :action (assoc text-field :maxLength 512)} [:command :memory :action]]
   :change-message ["Correct one of your messages in a room, or delete one. Supply either text or delete. The room's owner can delete anybody's. Everybody then sees the new text, or that a message was deleted. Assistants are not asked again. The earlier text stays in the server's history until it is erased." :contribute
                    {:command id-field :message id-field :text (assoc text-field :maxLength 4000) :delete {:type "boolean"}} [:command :message]]
   :calendar ["Year, month, week (starts Monday) or day containing date (YYYY-MM-DD, defaults to today) in an optional named time zone (default UTC). Page public messages with after. Supply native memory and generation for published journal summaries." :read
              {:date text-field :zone (assoc text-field :maxLength 64) :level {:type "string" :enum ["year" "month" "week" "day"]}
               :after id-field :memory text-field :generation {:type "integer" :minimum 1}} []]
   :message-history ["Newest public room messages first. Pass older as before to continue." :read
                     {:before id-field :anchor id-field} []]
   :wiki-history ["Automatic wiki batches, newest groups first. Pass node to open a group or see a batch’s source messages." :admin
                  {:node id-field} []]
   :run-history ["Newest room model Runs first. Pass older as before to continue." :admin
                 {:before id-field} []]
   :search ["Search current accessible Memories by word prefixes, visible room names, public messages, recent Run summaries and proposals. Pass next as offset for more sources." :signed-in
            {:query (assoc text-field :maxLength 128) :offset {:type "integer" :minimum 0 :maximum 1000000}} [:query]]
   :workspace ["Read the room conversation, checklist, proposals and evidence. With compact and anchor read just that post. With conversations group threads by latest activity and pass the older map to continue." :read
               {:conversations {:type "boolean"} :through id-field :edition id-field
                :before id-field :anchor id-field :execution id-field :thread id-field :compact {:type "boolean"} :limit {:type "integer" :minimum 1 :maximum 200}} []]
   :recover ["Resume your recorded room creation (without room) or local addressed post after interruption." :signed-in
             {:command id-field} [:command]]
   :receipt ["Check your own command after an interruption. A recorded ask-model also returns its Run ID without starting work. Omit room for changes to rooms, Memories and people." :signed-in {:command id-field} [:command]]
   :ask-model ["With workflow the owner executes a reviewed draft program in Dvergr SCI. Require review, max-microdollars and context-digest. The program may hire helpers. For a revision, the owner can set max-microdollars to limit the whole Run including helpers. Omit helper-reserve and repair with this limit. With thread, supply a public thread root ID to focus a new Run on that conversation. For a draft revision, the owner can pass an evaluation id from proposal.evaluations to measure that exact file after the Run. Omit stack and repair. With review, the id of a proposal made in this room, supply text and agent to request its next version. Set stack=true for a separate proposal that builds on it. Only the owner can set repair to 1 or 2 on a text request without stack to authorize that many additional paid Runs if the Memory enables automatic repair. Omit route for a direct text request using the effective room or assignment model. Specify route for a one-off dispatch. Supply text OR message (your contextual invitation). For manual wiki synthesis instead supply activation, messages (one to six space-separated own post IDs), and the assignment’s current route. Optional handoff quotes another assignment’s published reply from this room. Optional continue-from sends up to eight prior complete turns, citation sends the exact native Memory file at a simmis:memory URI. Ordinary assignments can query all room data including past messages and Run traces. The provider can receive query results. The owner pays. Other people can only start agents whose ask setting is room, with text, optionally thread or the review of a proposal of their own, and the agent's own model. If they do not decide about a Memory, what the agent changes there is their draft. Only the owner may include helper-reserve, additional microdollars to hold at admission for concurrent hires within existing limits. Set unaddressed when the message names nobody, so that the agent may stay silent." :ask
               (assoc model-fields :command id-field :context-digest id-field :unaddressed {:type "boolean"}
                      :helper-reserve {:type "integer" :minimum 1 :maximum 1000000000000}) [:command :agent]]
   :agent-memories ["List the attached Memories an agent assignment can find in this room: rights, operations and bounded summaries, never page titles. Its model context receives titles, ids, rights and counts." :admin
                    {:agent id-field} [:agent]]
   :model-context ["Preview an ask-model request without spending or posting. Returns context counts, source proof and history IDs. For a revision, check context.review-basis for the tip and status. Pass context.digest as context-digest to pin the request. For workflow, inspect read-proposal with version, path and side=after. Supply path, document.source-id and timeout-ms. Optional output names the expected file, without limiting writes. Review access and evaluations in the preview. To select a check, preview again with its evaluation id before ask-model. For a .model.clj output with a check, workflow.batch can specify seed, repetitions, seconds and workers for verified replay before scoring." :ask
                   (assoc model-fields :unaddressed {:type "boolean"}) [:agent]]
   :steer-model ["Add a message to a running task. This wakes a coordinator waiting for helpers. The agent reads it before its next model step, with any others added since the last one. If it has just written its answer, it takes one more step and posts one complete answer. A message stays unread if the Run stops, fails or has no steps or credit left. Only the person the Run works for can steer it. Inspect guidance on model-run." :ask
                 {:command id-field :run id-field :text text-field} [:command :run :text]]
   :stop-model ["Request cancellation of the active room Run, as its owner or the person it works for. Poll model-run until terminal." :ask
                {:command id-field :run id-field} [:command :run]]
   :refresh-workspace ["Discard the named idle assignment fork and interpreter. The next hire opens a fresh fork. Use models.position and models.workspaces[agent]." :admin
                       {:command id-field :agent id-field :workspace id-field :basis {:type "integer" :minimum 0}}
                       [:command :agent :workspace :basis]]
   :model-run ["Read a room Run and settlement. An optional measurement reports the checked draft version, phase and score. waiting-for-helpers? marks a parked coordinator. Set family to include up to 31 owned descendants." :admin {:run id-field :family {:type "boolean"}} [:run]]
   :draft-trial ["Start a draft with the action tried in one simulation copy. Use the run and decision id from a trial card. The Memory must still be at the revision used for the trial." :read
                 (assoc file-fields :run id-field :trial id-field :command id-field)
                 [:memory :generation :run :trial :command]]
   :run-step ["Read one step of a room Run in full: a tool call's input and result, or a thought. Take run and step from a message's model-run. Refused unless you may read every Memory the Run could use." :read
              {:run id-field :step id-field} [:run :step]]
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
   :set-agent ["Set policy, pause or remove an assignment. With contextual policy set route to a workspace model for direct mentions, inherit for the room default or off to disable direct replies. listen, on unless set to false, gives the agent the latest of the room's conversation with each request. Agents can look it up either way. compact defaults to true. The same model can summarize earlier steps of a long Run within its budget. Set false to stop at the context limit instead. ask says who may start the agent at your cost: owner, or room for everyone in it. answers says which messages reach it in a shared room: mentions, also unaddressed questions, or decides for every unaddressed message. Changing route or room instructions starts a fresh conversation. Empty instructions restores template defaults." :manage-agents
               {:command id-field :basis {:type "integer" :minimum 0} :agent id-field
                :ask {:type "string" :enum agents/askers} :answers {:type "string" :enum agents/answering} :listen {:type "boolean"} :compact {:type "boolean"} :instructions (assoc text-field :minLength 0 :maxLength 1500)
                :route text-field :policy {:type "string" :enum (into agents/policies ["pause" "remove"])}}
               [:command :basis :agent :policy]]
   :import-transcript ["Share a short WebVTT meeting or plain screen narration (format narration) as one room post. Existing wiki automation may process it. No direct dispatch." :contribute
                       {:command id-field :title (assoc text-field :maxLength 120) :format {:type "string" :enum ["narration"]}
                        :text (assoc text-field :maxLength wiki-batch-chars)}
                       [:room :command :title :text]]
   :post ["Supply review, the id of a proposal, to comment on it in its thread in the room. Post or reply. Mention @handle or use /ask @handle for a manual agent." :contribute {:review id-field :command id-field :text text-field :reply id-field} [:command :text]]
   :wiki-note ["Propose your selected team message as a linked Markdown note in the native Memory." :admin
               {:command id-field :activation id-field :message id-field}
               [:command :activation :message]]
   :propose-file ["Submit ordinary Markdown for review. For typed pages, anywhere or as Entities/<uuid>.md, use kind create or patch and JSON text with optional roles (additive), set (qualified fields to strings or lists), clear (field names), append or body, card (ordered field names for chat, [] resets). Roles name types. A patch can also give a plain page types." :contribute
                  (assoc collection-command :kind {:type "string" :enum ["create" "patch"]} :text (assoc text-field :maxLength 262144))
                  [:room :memory :generation :path :command :basis :text]]
   :create-book ["Start the business book of a Memory you own. Whoever can read the Memory can read its book. Currency is an ISO code such as USD." :admin
                 (assoc file-fields :command id-field :title (assoc text-field :maxLength 80) :currency {:type "string" :minLength 3 :maxLength 3})
                 [:memory :generation :command :title :currency]]
   :post-entry ["Post an entry to the business book of a Memory you can edit. Put one account and amount per line, such as Expenses:Software 89.50 and Assets:Bank -89.50. Positive amounts are debits and all lines sum to zero. Accounts start with Assets, Liabilities, Equity, Income or Expenses and are created when first used. The date is a UTC day. Entries cannot be changed later, only reversed." :admin
                (assoc file-fields :command id-field :date (assoc text-field :maxLength 10) :note (assoc text-field :maxLength 200)
                       :lines text-field :currency {:type "string" :minLength 3 :maxLength 3})
                [:memory :generation :command :date :note :lines]]
   :reverse-entry ["Undo a posted entry with a second, opposite one. Entry is the id from the journal. The date defaults to today." :admin
                   (assoc file-fields :command id-field :entry {:type "integer" :minimum 1} :date (assoc text-field :maxLength 10))
                   [:memory :generation :command :entry]]
   :book-report ["Read the business book of a Memory. Dates are inclusive UTC days (YYYY-MM-DD). as-of-tx is the recording cut in epoch milliseconds. For ledger supply account. Pass next as offset." :read
                 (merge file-fields book-fields) [:memory :generation]]})

(def room-ops (into file-ops #{:simulation-job :draft-trial :change-message :screen-pictures :keep-screen :clear-screen :calendar :wiki-history :message-history :run-history :agent-memories :model-context :ask-model :steer-model :stop-model :model-run :run-step :refresh-workspace :set-room-model :add-agent :set-agent :execution :repl :program :install-checklist :set-monitor :set-call-default :set-guide :source :document :workspace :raise-issue :change-issue :settle-issue :answer-request :withdraw-permission :post :import-transcript :wiki-note :propose-file :receipt :recover}))

(def room-required
  ;; A Memory reached through ownership, and a command that is not a room's,
  ;; have no room to name.
  (reduce disj room-ops (into file-ops #{:receipt :recover})))

(def catalog
  (reduce (fn [catalog op]
            (cond-> (assoc-in catalog [op 2 :room] {:type "string" :minLength 1 :maxLength 64})
              (and (room-required op) (not-any? #{:room} (get-in catalog [op 3]))) (update-in [op 3] #(vec (cons :room %)))))
          (assoc operations
                 :rooms ["List accessible rooms, Memories and proposals, including recent decisions." :signed-in {} []]) room-ops))

(defn valid? [{:keys [type format enum properties required minimum maximum minLength maxLength items minItems maxItems]} v]
  (case type
    "object" (and (map? v) (every? #(contains? v %) required)
                  (every? (fn [[k value]] (when-let [spec (properties k)] (valid? spec value))) v))
    "string" (and (string? v) (or (= 0 minLength) (not (str/blank? v))) (<= (count v) (or maxLength 4000))
                  (or (not= format "uuid") (= v (str (parse-uuid v))))
                  (or (nil? enum) (some #{v} enum)))
    "integer" (and (integer? v) (<= minimum v (or maximum Long/MAX_VALUE)))
    "number" (and (number? v) (Double/isFinite (double v)))
    "boolean" (boolean? v)
    "array" (and (sequential? v) (<= (or minItems 0) (count v) (or maxItems 1000)) (every? #(valid? items %) v))
    false))
