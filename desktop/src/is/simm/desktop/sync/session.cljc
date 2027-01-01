(ns is.simm.desktop.sync.session
  "Own transient editor state across layout and roster transitions."
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.feedback :as feedback]
            [is.simm.desktop.workspace.layout :as panes]))

(defn calendar-copy-status
  "A durable claim in any tab supersedes an earlier rejection. Until the
   new receipt arrives, never pair a new result with old account details."
  [receipt reply]
  (cond
    (#{:created :unknown :locked} (:outcome receipt)) receipt
    (or (:pending reply) (:error reply) (:outcome reply)) reply
    :else receipt))

(defn mirror-timeout-ms [reply]
  ;; The folder form stays open for the life of the host page. File
  ;; listings and content have a shorter preview window.
  (if (:page reply) 300000 60000))

;; Filtering changes the presentation, never the lifetime of a preview.
(defn filter-mirror [state view-id query]
  (if (and view-id (= view-id (get-in state [:enquiries :mirror-reply :view-id])))
    (assoc-in state [:enquiries :mirror-reply :query] query)
    state))

(defn expire-mirror [state location view-id]
  (if (and view-id (= view-id (get-in state [:enquiries location :view-id])))
    (update state :enquiries dissoc location)
    state))

(defn forget-sources [state]
  (cond-> (update state :enquiries dissoc :room-mail :external :mirror-reply :room-mirror-reply)
    (get-in state [:enquiries :activity :data :schedule])
    (update-in [:enquiries :activity :data] dissoc :schedule)))

(defn change-window [state pane window]
  (-> state
      (assoc-in [:enquiries :windows pane] window)
      (update-in [:enquiries :room-mail] #(when % (dissoc % (panes/route pane))))))

(defn change-layout
  "Retire editor state only when a pane actually leaves the layout.
   A command and its receipt outlive the editor that issued it."
  [{:keys [layout] :as state} f & args]
  (let [next-layout (apply f layout args)
        retained (set (panes/tabs next-layout))
        removed (remove retained (panes/tabs layout))]
    (reduce (fn [s pane]
              (update s :enquiries
                      (fn [q]
                        (cond-> q
                          (:drafts q) (update :drafts dissoc pane)
                          (:editors q) (update :editors dissoc pane)
                          (:cell-runs q) (update :cell-runs dissoc pane)
                          (:sources q) (update :sources dissoc pane)
                          (:steps q) (update :steps dissoc pane)
                          (:windows q) (update :windows dissoc pane)
                          (:opened q) (update :opened dissoc pane)
                          (= pane (:origin q)) (dissoc :origin)))))
            (cond-> (assoc state :layout next-layout)
              (and (get-in state [:enquiries :mirror-reply])
                   (not (some #{:settings} (panes/showing next-layout))))
              (update :enquiries dissoc :mirror-reply)
              (and (get-in state [:enquiries :room-mirror-reply])
                   (not (some #(and (= :room (panes/kind %)) (:settings (panes/resource %))
                                    (= (panes/room %) (get-in state [:enquiries :room-mirror-reply :room])))
                              (panes/showing next-layout))))
              (update :enquiries dissoc :room-mirror-reply)
              (get-in state [:enquiries :external])
              (update-in [:enquiries :external]
                         #(not-empty (select-keys % (for [tab (panes/showing next-layout)
                                                          :when (and (= :room (panes/kind tab)) (not (panes/resource tab)))]
                                                      (panes/room tab)))))
              (get-in state [:enquiries :room-mail])
              (update-in [:enquiries :room-mail] select-keys (map panes/route (panes/showing next-layout))))
            removed)))

(defn private-drafts [q directory]
  (let [personal (fn [rows] (some #(when (:personal? %) %) rows))
        room (personal directory)]
    (when (and room (= room (personal (:directory q))))
      (let [mine? #(and (= (:id room) (panes/room %)) (not (panes/document %)))]
        (into {} (for [k [:drafts :editors]]
                   [k (into {} (filter (comp mine? key)) (get q k))]))))))

(def organization-writes
  #{:create-room :create-memory :rename-room :rename-memory :link-memory :add-member :remove-member
    :transfer :create-token :revoke-token :add-person :invite :set-role :set-status :change-credit :set-allowance :set-default-model :allow-programs :set-room-memory
    :ask-erasure :decide-erasure})

(def book-writes #{:create-book :post-entry :reverse-entry})

(def file-writes "They can also go to a draft." #{:edit-block :arrange-files :save-file :save-entity :run-action :install-crm :extend-crm :save-collection})

(defn interrupted [{:keys [op command room] :as cmd}]
  ;; After sign-out retain only a locator. Recovery must be explicitly requested.
  (cond
    ;; The next look at the job or the proposal says what became of these.
    (#{:git-sync :decide-proposal :save-draft} op) nil
    (nil? command) cmd
    (#{:repl :evaluate :execution} op) {:op :execution :command command :room room}
    (or (file-writes op) (book-writes op) (= :file-receipt op))
    (assoc (select-keys cmd [:room :memory :generation :command]) :op :file-receipt)
    (organization-writes op) {:op (if (= :create-room op) :recover :receipt) :command command}
    :else (cond-> {:op (if (#{:post :recover} op) :recover :receipt) :command command}
            room (assoc :room room))))

(defn reply-to [pane draft] (or (:reply draft) (panes/thread pane)))

(defn changed?
  "The text of an editing session differs from the last saved one."
  [{:keys [text saved]}]
  (not= text saved))

(defn follow-block
  "The block that was selected, as it is in the displayed revision. A block with an
   identity stays the same block when its page is saved. Anything else was a place
   in the text of that revision, and has to be selected again."
  [{:keys [id basis item items] :as block} revision sections]
  (let [now (when (and id revision (not= basis revision))
              (some #(when (some #{id} (:groups %)) %) sections))
        part (when item (:id (some #(when (= item (:from %)) %) items)))
        item-now (when part (:from (some #(when (= part (:id %)) %) (:items now))))]
    (if (and now (or (nil? item) item-now))
      (cond-> (merge block now {:id id :basis revision}) item-now (assoc :item item-now))
      block)))

(defn- undoable
  "What the last change to whole files did, with the command to take it back."
  [{:keys [kind files path] :as cmd} {:keys [revision copies proposal]}]
  (let [[{from :path :keys [destination]} & more] files]
    (cond->
     {:label (cond->
               (case kind
                 "delete" (if more (str "Deleted " (count files) " files or folders") (str "Deleted " from))
                 "move" (if more (str "Moved " (count files) " files or folders") (str "Moved " from " to " destination))
                 "restore" (str "Restored " path)
                 "hide" (str "Hidden. Nobody can open any version."
                             (when (seq copies) (str " The same content is still in " (str/join ", " (take 3 copies))
                                                     (when (next (drop 2 copies)) " and others") ".")))
                 "show" "Its versions can be opened again, from the revision history.")
               proposal (str " in the draft"))}
     ;; Hiding is taken back in the list of hidden files.
     (not (#{"hide" "show"} kind))
     (assoc :command (cond-> (assoc (select-keys cmd [:op :room :memory :generation])
                                    :kind "undo" :revision revision :basis revision)
                       proposal (assoc :proposal proposal))))))

(defn finish-command
  "Only the still-attached origin may consume its submitted text."
  [{:keys [origin drafts] :as q} cmd {:keys [error problem said recorded receipt invitation token]} unknown?]
  (if (not= cmd (:waiting q))
    q
    (cond-> (assoc q :issue (if (or (:base64 cmd) (:size cmd))
                              (case error
                                :conflict (if (:create-only cmd) :file-exists error)
                                :invalid :invalid-file
                                :limit :file-limit
                                error)
                              (get {[:arrange-files :conflict] :name-taken [:save-draft :conflict] :drafted} [(:op cmd) error] error))
                   ;; The rules of an action say in words what is wrong.
                   :problem problem :working? false)
      ;; Shown once, to whoever will pass it on. It is not stored anywhere.
      token (assoc :access-token token)
      invitation (assoc :invitation {:person (or (:person receipt) (:id receipt)) :token invitation})
      (boolean? recorded) (assoc :recovered (if recorded :recorded :absent))
      (not unknown?) (dissoc :waiting :origin :submitted-editor :submitted-draft)
      (and (nil? error) origin (:review cmd) (#{:post :ask-model} (:op cmd)))
      (assoc-in [:editors origin :feedback-sent] (:command cmd))
      (and origin (:workflow cmd) (not unknown?) (= (:command cmd) (get-in q [:editors origin :program :command])))
      (assoc-in [:editors origin :program] (if error {:error error} {:run (:run receipt)}))

      ;; Only an acknowledgement of this editing session advances its basis.
      (and (nil? error) origin (= :save-file (:op cmd)) (:revision receipt)
           (get-in q [:submitted-editor :draft :id])
           (= (get-in q [:submitted-editor :draft :id]) (get-in q [:editors origin :draft :id])))
      (update-in [:editors origin :draft] assoc :basis (:revision receipt) :saved (:text cmd))
      (and (nil? error) (file-writes (:op cmd))) (dissoc :undo)
      (and (nil? error) (= :arrange-files (:op cmd)) (not (#{"undo" "keep"} (:kind cmd))) (:revision receipt))
      (assoc :undo (undoable cmd receipt))
      (and (nil? error) origin (= :save-draft (:op cmd)) (:proposal receipt)
           (= (:submitted-editor q) (get-in q [:editors origin])))
      (update :editors dissoc origin)
      (and (nil? error) (= :run-action (:op cmd)) (:revision receipt))
      (assoc :undo {:label (cond-> said (:proposal receipt) (str " in the draft"))
                    :command (merge (select-keys cmd [:room :memory :generation]) (select-keys receipt [:proposal])
                                    {:op :arrange-files :kind "undo" :revision (:revision receipt) :basis (:revision receipt)})})
      ;; Its form closes, also beside text that is not saved yet.
      (and (nil? error) origin (= :run-action (:op cmd))) (update-in [:editors origin] dissoc :action)
      ;; A page can get a type that was made while its form was open.
      (and (nil? error) origin (= :extend-crm (:op cmd)) (:revision receipt) (:basis cmd)
           (= (:basis cmd) (get-in q [:editors origin :entity :basis])))
      (assoc-in [:editors origin :entity :basis] (:revision receipt))
      ;; Someone who adds a property to a type often adds the next one there too.
      (and (nil? error) origin (file-writes (:op cmd)) (not (#{:extend-crm :run-action} (:op cmd)))
           (not (get-in q [:submitted-editor :draft :id]))
           (or (not (contains? q :submitted-editor))
               (= (:submitted-editor q) (get-in q [:editors origin])))
           (or (nil? (get-in q [:editors origin :draft]))
               (= (:text cmd) (get-in q [:editors origin :draft :text]))))
      (update :editors dissoc origin)
      ;; The panel of a block also closes beside a note that is still open.
      (and (nil? error) origin (= :edit-block (:op cmd))
           (= (:submitted-editor q) (get-in q [:editors origin]))
           (not (changed? (get-in q [:editors origin :draft]))))
      (update :editors dissoc origin)
      (and (nil? error) origin (#{:post :ask-model :steer-model} (:op cmd))
           (= (:submitted-draft q) (get-in drafts [origin :draft-id])) (= (:text cmd) (get-in drafts [origin :text]))
           (or (:review cmd) (and (:thread cmd) (= (:thread cmd) (panes/thread origin) (reply-to origin (get drafts origin))))
               (= (:reply cmd) (reply-to origin (get drafts origin)))))
      (update :drafts dissoc origin))))

(defn permission
  "What a person may do in the Memory of a pane, as its room has it."
  [directory pane]
  (let [room (panes/room pane)
        base (assoc (panes/base pane) 2 0)]
    (if (= room "owned")
      "write"
      (some (fn [r]
              (when (= room (:id r))
                (some #(when (= base (panes/attachment room %)) (:permission %)) (:memories r))))
            directory))))

(defn file-request
  "What every request about the files of a pane names. It has the draft that they
   are read and changed in. Who can only propose changes begins one."
  [directory pane]
  (let [room (panes/room pane)
        [_ memory generation] (panes/document pane)
        native (when-not memory (some #(when (= room (:id %)) (first (filter :native? (:memories %)))) directory))
        proposal (or (panes/draft pane) (when (and (= :memory (panes/kind pane)) (= "propose" (permission directory pane))) "new"))]
    (when (and (= :memory (panes/kind pane)) (or memory native))
      (cond-> {:memory (or memory (:id native)) :generation (or generation (:generation native))}
        (not= room "owned") (assoc :room room)
        proposal (assoc :proposal proposal)))))

(defn pending?
  "A draft or an open proposal can still change."
  [{:keys [status]}]
  (contains? #{:draft :open} status))

(defn draft-row
  "The proposal that a pane of a Memory shows the files with, if it is listed."
  [{:keys [proposals]} pane]
  (when-let [id (panes/draft pane)] (some #(when (= id (:id %)) %) proposals)))

(defn writable?
  "Whether the files of a pane can be changed: in the Memory, or in a draft."
  [{:keys [directory] :as q} pane]
  (let [id (panes/draft pane)]
    (and (contains? #{"write" "propose"} (permission directory pane))
         (or (contains? #{nil "new"} id) (pending? (draft-row q pane))))))

(defn drafting?
  "Whether what one saves in a pane goes to a draft."
  [{:keys [directory]} pane]
  (some? (:proposal (file-request directory pane))))

(defn actions
  "Commands to offer in one pane."
  [{:keys [directory actions manage-actions] :as q} pane]
  (let [room (panes/room pane)
        writes #(into #{} (map (fn [op] (str "simmis_" (name op)))) %)]
    (cond
      ;; Only files change in a draft.
      (and (= :memory (panes/kind pane)) (drafting? q pane))
      (into (filterv (complement (conj (writes file-writes) "simmis_evaluate")) actions)
            (when (writable? q pane) (filter (writes file-writes) manage-actions)))
      (or (= room "owned") (some #(and (= room (:id %)) (:manage-room? %)) directory))
      (into (vec actions) manage-actions)
      (and room (writable? q pane))
      (into (vec actions) (filter (writes file-writes)) manage-actions)
      :else actions)))

(defn drafted
  "The page in a draft where a command left its files, unless `pane` shows that."
  [pane {:keys [op path]} {:keys [proposal]}]
  (when (and proposal (= :memory (panes/kind pane)) (not= proposal (panes/draft pane))
             (or (file-writes op) (= :save-draft op)))
    (let [at (dissoc (panes/resource pane) :proposal :revision)]
      (panes/address pane (assoc (if (or (nil? path) (= path (:path at))) at {:path path}) :proposal proposal)))))

(defn reference [directory pane path revision]
  (let [{:keys [memory generation]} (file-request directory pane)]
    (str "simmis:memory/" memory "/" generation "/" revision "/"
         #?(:cljs (js/encodeURIComponent path)
            :clj (java.net.URLEncoder/encode path "UTF-8")))))

(defn code-draft
  "The editing session of a source file. The file is always open for editing:
   without a session of its own the text starts from the current revision. An
   untouched session follows the file, a changed one never loses its text."
  [{:keys [draft discarded path]} {current :text :as document} revision]
  (let [{:keys [text saved was]} draft]
    (cond
      (nil? document) draft
      (and draft (not= text saved)) (cond-> draft (= saved current) (assoc :basis revision))
      (and draft (= text current)) (assoc draft :basis revision)
      ;; Saved, and the browser still shows the revision before that.
      (and draft was (= was current)) draft
      :else {:id (str path "@" (hash current) "/" (or discarded 0)) :code? true
             :path path :text current :saved current :basis revision})))

(defn note-draft
  "The editing session of a note, which is read and edited in the same place.
   Changed text always stays. Without changes the session follows the note: a
   paragraph being edited returns to the rendered note when its text changed
   elsewhere, the Markdown source shows the new text."
  [{:keys [draft]} {current :text :as document} revision]
  (let [{:keys [text saved was inline? preview]} draft]
    (cond
      (or (nil? draft) (nil? document)) draft
      (not= text saved) (cond-> draft (= saved current) (assoc :basis revision))
      (= text current) (when-not preview (assoc draft :basis revision))
      (and was (= was current)) draft
      inline? nil
      :else (assoc draft :id [(:id draft) revision] :text current :saved current :basis revision))))

(defn block-selection-ready?
  "A save can be acknowledged before the page with its new block offsets arrives."
  [note revision]
  (and (some? revision)
       (or (nil? note)
           (and (not (changed? note)) (= revision (:basis note))))))

(defn unsaved?
  "Closing this pane would lose text of a file."
  [q pane]
  (let [{:keys [draft entity]} (get-in q [:editors pane])]
    (boolean (or (changed? draft) entity))))

(defn moved?
  "Someone else changed the file under text that is not saved."
  [{:keys [saved was] :as draft} document]
  (boolean (and (changed? draft) document (not (contains? #{saved was} (:text document))))))

(defn- window-for [q pane]
  (let [resource (panes/resource pane)]
    (merge (get-in q [:windows pane] (select-keys resource [:anchor]))
           (select-keys resource [:thread :execution]))))

(defn- editor-for [q pane]
  (merge (get-in q [:editors pane]) (select-keys (panes/resource pane) [:path :revision])))

(defn rail-key [pane folder] (str "rail:" (panes/route pane) ":" folder))

(defn rail-requests [{:keys [trees directory names owned]}]
  (into {}
        (for [[pane {:keys [open? focus expanded search pages]}] trees
              :when (and open? (contains? names pane) (not (panes/conversation-memory owned pane)))
              :let [base (file-request directory pane)]
              :when base
              folder (if search [:search] (cons (or focus "/") expanded))]
          [(rail-key pane folder)
           (cond-> (merge base (if search {:search search} {:folder folder}))
             (get pages folder) (assoc :after-path (get pages folder)))])))

(defn change-tree [q pane tree]
  (let [next (assoc-in q [:trees pane] tree)]
    (if (> (count (rail-requests next)) 16)
      (assoc q :issue :close-another-folder)
      (dissoc next :issue))))

(defn- citation-request [q pane]
  (let [room (panes/room pane)
        picker (get-in q [:editors pane :picker])
        attachment (select-keys picker [:memory :generation])]
    (when (and (= :room (panes/kind pane)) (:memory picker)
               (some #(and (= (:memory picker) (:id %)) (= (:generation picker) (:generation %)))
                     (:memories (some #(when (= room (:id %)) %) (:directory q)))))
      (merge {:room room} attachment (select-keys picker [:search :folder :after-path])))))

(defn- record-request [q pane]
  (let [room (panes/room pane)
        {:keys [memory generation path revision] :as preview} (get-in q [:editors pane :record-preview])]
    (when (and (= :room (panes/kind pane)) revision path
               (some #(and (= memory (:id %)) (= generation (:generation %)))
                     (:memories (some #(when (= room (:id %)) %) (:directory q)))))
      (assoc (select-keys preview [:memory :generation :path :revision]) :room room :compact true))))

(defn- file-interest [q pane]
  (or (citation-request q pane)
      (record-request q pane)
      (when (panes/memory-settings? pane)
        (when-let [request (some-> (file-request (:directory q) pane) (dissoc :proposal))]
          (cond-> (assoc request :git? true)
            (get-in q [:editors pane :git-path]) (assoc :path (get-in q [:editors pane :git-path])))))
      (when-let [request (when-not (panes/memory-settings? pane) (file-request (:directory q) pane))]
        (let [{:keys [entity] :as editor} (editor-for q pane)]
          (cond-> (merge request (select-keys editor [:path :revision :as-type :property :equals :after-path]))
            (:block (panes/resource pane)) (assoc :locate (:block (panes/resource pane)))
            (seq (:roles entity)) (assoc :editing-roles (str/join "," (sort (:roles entity))))
            (seq (:search entity)) (assoc :reference-search (:search entity)))))))

(defn book-scope
  "The Memories with a book this person can read, each by the path that allows
   most, the Memories they could start one in, and what to read."
  [{:keys [directory owned editors]}]
  (let [paths (concat (for [{room :id :keys [memories]} directory m memories]
                        (assoc m :room room :writable? (= "write" (:permission m))))
                      (map #(assoc % :writable? true) (remove panes/conversation-memory? owned)))
        memories (->> (sort-by (complement :writable?) paths)
                      (reduce (fn [[seen rows] {:keys [id] :as m}]
                                (if (seen id) [seen rows] [(conj seen id) (conj rows m)])) [#{} []])
                      second
                      (mapv #(select-keys % [:id :title :book :room :generation :writable? :manage?])))
        books (filterv :book memories)
        {:keys [memory] :as selection} (:accounting editors)
        {:keys [room id generation]} (if memory (some #(when (= memory (:id %)) %) books) (first books))]
    {:books books :picker (:picker selection)
     :without (filterv #(and (:manage? %) (not (:book %))) memories)
     :request (when id
                (cond-> (merge {:memory id :generation generation :view "statements"}
                               (select-keys selection [:from :through :as-of-tx :view :offset :account]))
                  room (assoc :room room)))}))

(defn history-scope [{:keys [directory editors]}]
  (let [{:keys [room rooms source memory cursor trail point slot card] :as selection} (:history editors)
        source (or source :calendar)
        overview? (and (= :calendar source) (nil? room))
        desk (when-not overview? (if room (some #(when (= room (:id %)) %) directory) (first directory)))
        visible (mapv :id directory)
        included (if rooms (filterv (set rooms) visible) visible)
        mount (if memory
                (some #(when (= memory [(:id %) (:generation %)]) %) (:memories desk))
                (first (filter :native? (:memories desk))))
        request (if overview?
                  (merge {:op :calendar-overview :rooms included} (select-keys cursor [:date :zone :level]))
                  (when desk
                    (case source
                      :calendar (cond-> (merge {:op :calendar :room (:id desk)} (select-keys cursor [:date :zone :level :after]))
                                  (:native? mount) (assoc :memory (:id mount) :generation (:generation mount)))
                      :messages (merge {:op :message-history :room (:id desk)} cursor)
                      :runs (when (:run-history? desk)
                              (if (:wiki? cursor)
                                (merge {:op :wiki-history :room (:id desk)} (select-keys cursor [:node]))
                                (merge {:op :run-history :room (:id desk)} cursor)))
                      (:timeline :revisions) (when mount
                                   (merge {:op :file-history :room (:id desk)
                                           :memory (:id mount) :generation (:generation mount)}
                                          (select-keys cursor [:page])))
                      nil)))]
    {:desk desk :overview? overview? :rooms rooms :included included :picker (:picker selection) :mount mount :source source :point point :slot slot :card card :cursor cursor :trail trail :request request}))

(defn- browser-request [q pane]
  (if-let [{:keys [id generation]} (panes/conversation-memory (:owned q) pane)]
    (when-not (panes/resource pane)
      (merge {:memory id :generation generation :conversations? true}
             (select-keys (get-in q [:editors pane]) [:query :thread :revision :preview])))
    (file-interest q pane)))

(defn interests [{:keys [layout enquiries]}]
  (let [base (panes/interests layout)
        activity (when (some #{:history} (panes/showing layout)) (:request (history-scope enquiries)))
        accounting (when (some #{:accounting} (panes/showing layout)) (:request (book-scope enquiries)))
        histories (into {} (for [pane (panes/showing layout)
                                 :let [room (panes/room pane)
                                       request (get-in enquiries [:editors pane :source-history])]
                                 :when (and (= :room (panes/kind pane)) (not (panes/resource pane))
                                            (get-in enquiries [:external room :managed?]) (seq request))]
                             [room (select-keys request [:page :query])]))
        basic (cond-> base
                (seq histories) (assoc :conversations histories)
                accounting (assoc :accounting accounting)
                activity (assoc :activity activity)
                (some #{:feed :inbox} (panes/showing layout))
                (assoc :briefing (select-keys (get-in enquiries [:editors :feed]) [:offset]))
                (some #{:issues} (panes/showing layout)) (assoc :issues {})
                (and (some #{:search} (panes/showing layout)) (get-in enquiries [:editors :search :query]))
                (assoc :search (get-in enquiries [:editors :search])))]
    (assoc basic
           :rail (rail-requests enquiries)
           :windows (into {} (for [pane (panes/showing layout)
                                   :let [window (window-for enquiries pane)] :when (seq window)]
                               [(panes/route pane) (assoc window :room (panes/room pane))]))
           :browsers (into {} (for [pane (panes/showing layout)
                                    :let [base (browser-request enquiries pane)] :when base]
                                [(panes/route pane) base])))))

(defn- proposal-target [q pane]
  (when-let [proposal (panes/proposal pane)]
    (merge proposal (select-keys (get-in q [:editors pane]) [:version]))))

(defn proposal-requests
  "What to read for each proposal that is showing, by pane, with the row that
   lists it. The row changes whenever the proposal or its Memory does, and then
   it is read again."
  [{:keys [layout status enquiries]}]
  (when (= :online status)
    (into {} (for [pane (panes/showing layout)
                   :let [{:keys [memory proposal] :as target} (proposal-target enquiries pane)] :when proposal]
               [pane (assoc target :row (some #(when (and (= proposal (:id %)) (= memory (:memory %))) %)
                                              (:proposals enquiries)))]))))

(defn room-proposals [{:keys [proposals]} room]
  (filterv #(= room (:room %)) proposals))

(defn workflow-command
  "Only the inspected file on the current draft can use this preview.
   Keep one command id through double clicks and command recovery."
  [{:keys [id room status tip shown manage-agents?]} path source-id
   {:keys [request command reply]}]
  (let [{:keys [digest review-basis workflow]} (:context reply)]
    (when (and manage-agents? (= :draft status (:status review-basis))
               tip (= tip (:oid shown) (:tip review-basis))
               (= [id room] ((juxt :review :room) request))
               source-id (= [path source-id] ((juxt :path :source-id) workflow))
               (= workflow (:workflow request)) command digest)
      (assoc request :op :ask-model :command command :context-digest digest))))

(defn checkable?
  "Whether there is code in a pending proposal that the checks of the server can read."
  [{:keys [changes] :as proposal}]
  (boolean (and (pending? proposal) (some #(re-find #"\.clj[cs]?$" (:path %)) changes))))

(defn thread-proposal
  "The proposal that people discuss in a thread, one that can still change if there is any."
  [{:keys [proposals]} room thread]
  (let [rows (filter #(and (= room (:room %)) (= thread (:thread %))) proposals)]
    (when thread (or (some #(when (pending? %) %) rows) (first rows)))))

(defn awaiting
  "Those that this person can decide now."
  [proposals]
  (filterv #(and (= :open (:status %)) (:decide? %)) proposals))

(defn- workspace-data [q pane]
  (let [kind (panes/kind pane)
        room (panes/room pane)
        path (panes/document pane)
        editor (editor-for q pane)
        window (window-for q pane)
        page (get-in q [:pages (panes/route pane)])
        result (get-in q [:browsers (panes/route pane)])]
    (cond-> (case (if (panes/memory-settings? pane) :memory-settings kind)
      :memory-settings
      (let [requested (file-interest q pane)
            previous (:request result)
            git (when (and requested (= (dissoc previous :path) (dissoc requested :path)))
                  (get-in result [:data :git]))]
        (assoc (select-keys q [:directory :owned :version :waiting :working? :issue :recovered])
               :git (if (and git (not= requested previous))
                      (assoc (dissoc git :detail) :loading? true)
                      git)
               :git-editor editor))
      :settings (assoc (select-keys q [:password-reply :account-reply :import-reply :mirror-reply :mail-reply :github-reply :access-token :waiting :working? :issue :recovered])
                       :personal (get-in q [:settings :personal])
                       :jump (:jump editor)
                       :mirror-rooms (filterv #(and (:manage-room? %) (not (:personal? %))) (:directory q)))
      :organization (assoc (select-keys q [:waiting :working? :issue :recovered :invitation :reset-reply])
                           :credit (get-in q [:settings :organization :credit])
                           :programs (get-in q [:settings :programs])
                           :room-memory (get-in q [:settings :organization :room-memory])
                           :program-memory (get-in q [:settings :organization :program-memory])
                           :routes (get-in q [:settings :organization :routes])
                           :room-model (get-in q [:settings :room-model]) :catalog (get-in q [:settings :catalog])
                           :erasures (get-in q [:settings :personal :erasures])
                           :people (get-in q [:settings :organization :people]) :me (get-in q [:settings :personal :id]))
      :system (assoc (select-keys q [:waiting :working? :issue :recovered]) :system (get-in q [:settings :system]))
      :issues (assoc (select-keys q [:issues :names :waiting :working? :issue :recovered]) :editor (get-in q [:editors :issues]))
      :proposals (select-keys q [:proposals :waiting :working? :issue :recovered])
      :proposal (let [{:keys [request data files effects findings]} (get-in q [:opened pane])]
                  (assoc (select-keys q [:proposals :directory :owned :waiting :working? :issue :recovered])
                         :editor editor
                         ;; While a new state of the same one loads, the last stays.
                         :proposal (when (= (proposal-target q pane) (dissoc request :row)) data)
                         :files files :effects effects :findings findings))
      :search (let [request (get-in q [:editors :search])]
                {:request request :perspectives panes/perspectives :result (when (= request (get-in q [:search :request]))
                                            (get-in q [:search :data]))})
      :accounting (let [{:keys [request] :as scope} (book-scope q)]
                    (merge scope (select-keys q [:waiting :working? :issue :recovered])
                           {:result (when (and request (= request (get-in q [:accounting :request])))
                                      (get-in q [:accounting :data]))}))
      :history (let [{:keys [request] :as scope} (history-scope q)]
                 (merge scope (select-keys q [:directory :proposals])
                        {:result (when (and request (= request (get-in q [:activity :request])))
                                   (get-in q [:activity :data]))}))
      (cond-> (assoc (select-keys q [:waiting :working? :issue :problem :recovered :upload :undo]) :actions (actions q pane))
        (= :room kind)
        (assoc :calendar-writers (filterv #(= :calendar-write (:permission %)) (get-in q [:settings :personal :external-accounts]))
               :calendar-copies (get-in q [:settings :personal :calendar-copies])
               :calendar-replies (get-in q [:calendar-replies room]))
        (and (= :room kind) (:settings (panes/resource pane)))
        (assoc :people (get-in q [:settings :people]) :programs (get-in q [:settings :programs]) :me (get-in q [:settings :personal :id])
               :admin? (some? (get-in q [:settings :organization]))
               :room-mirrors (get-in q [:settings :room-mirrors room])
               :room-mirror-reply (when (= room (get-in q [:room-mirror-reply :room])) (:room-mirror-reply q))
               :calendars (get-in q [:settings :calendars room])
               :connection (get-in q [:settings :connections room]) :connection-reply (get-in q [:connection-replies room]))
        (panes/room pane) (merge (select-keys q [:names :directory :owned :version :proposals])
                                 {:erasures (get-in q [:settings :personal :erasures])
                                  :drafts (when-not (= kind :room) (select-keys (:drafts q) [pane]))
                                  :window window
                                  :external (when (and (= :room kind) (not (panes/resource pane))
                                                       (= room (get-in q [:external room :room])))
                                              (get-in q [:external room]))
                                  :room-mail (when (and (= :room kind) (or (:conversations window) (:thread window))
                                                        (= (:request page) (assoc window :room room)))
                                               (get-in q [:room-mail (panes/route pane)]))
                                  :citation (citation-request q pane)
                                  :source-file (get-in q [:sources pane])
                                  :steps (get-in q [:steps pane])
                                  :link-cards (when (= :room kind) (get-in q [:link-cards room]))
                                  :playing (when (= pane (first (:playing q))) (:playing q))
                                  :editor editor
                                  :cell-runs (get-in q [:cell-runs pane])
                                  :files (let [wanted (file-interest q pane)
                                               prior (:request result)
                                               base #(dissoc % :editing-roles :reference-search)]
                                           (cond
                                             (= prior wanted) (:data result)
                                             ;; A property picker changes only its own options.
                                             ;; Retain the same admitted page while those arrive.
                                             (and (:entity editor) (= (base prior) (base wanted)))
                                             (assoc (:data result) :refreshing? true)))})
        (#{:feed :inbox} kind)
        (merge (select-keys q [:proposals :names])
               (let [request (select-keys (get-in q [:editors :feed]) [:offset])]
                 {:briefing (when (= request (get-in q [:briefing :request])) (get-in q [:briefing :data]))
                  :offset (:offset request 0)}))
        true (assoc :workspace (cond (= room "owned") {:memory (second path)}
                                                       path (get-in q [:documents path])
                                                       (seq window) (when (= (:request page) (assoc window :room room))
                                                                      (:data page))
                                                       :else
                                                       (get-in q [:loaded room]))))))))

(defn- pane-data [q pane]
  (if-let [memory (panes/conversation-memory (:owned q) pane)]
    (let [request (browser-request q pane)
          result (get-in q [:browsers (panes/route pane)])]
      {:conversation-memory memory :request request
       :review-status (get-in q [:editors pane :review])
       :reply-status (get-in q [:editors pane :reply-status])
       :send-outcome (some #(when (= (:memory request) (:selection %)) (get-in % [:delivery :outcome]))
                           (get-in q [:settings :personal :mail]))
       :destinations (when (:preview request)
                       (vec (for [room (:directory q)
                                  :when (and (:manage-room? room) (not (:personal? room)))]
                              (select-keys room [:id :title]))))
       :result (when (and request (= request (:request result))) (:data result))})
    (workspace-data q pane)))

(defn composer-slots
  "Keep the same signal while a room moves between columns. Reassign only
   slots whose previous tab left the visible set."
  [slots {:keys [layout status]}]
  (let [rooms (when (= :online status) (filterv #(= :room (panes/kind %)) (panes/showing layout)))
        retained (mapv (set rooms) slots)]
    (reduce (fn [out room]
              (assoc out (first (keep-indexed #(when (nil? %2) %1) out)) room))
            retained (remove (set retained) rooms))))

(defn typing? [old next]
  ;; Only skip the normal projection for a draft-only transition. Receipts,
  ;; disconnects, access changes and edits in other tools still project.
  (let [a (:enquiries old) b (:enquiries next)]
    (and (= :online (:status next))
         (not (identical? (:drafts a) (:drafts b)))
         (= (assoc old :enquiries b) next)
         (= (dissoc a :drafts) (dissoc b :drafts))
         (let [rooms (filter #(= :room (panes/kind %)) (panes/showing (:layout next)))]
           (= (apply dissoc (or (:drafts a) {}) rooms)
              (apply dissoc (or (:drafts b) {}) rooms))))))

(defn render-sidebar
  "Keep the previous keyed navigation item while only pane content changes.
   Drop it on disconnect. Never retain editor drafts or open document bodies."
  [previous {:keys [status enquiries] :as state}]
  (when (= status :online)
    (let [q (select-keys enquiries [:names :directory :owned :version :working? :issue :actions :trees])
          q (assoc q :waiting (some-> (:waiting enquiries) (select-keys [:op]))
                     :room-model (get-in enquiries [:settings :room-model])
                     :catalog (get-in enquiries [:settings :catalog])
                   :perspectives panes/perspectives
                   :management (panes/management-tabs (:settings enquiries))
                   :pending (count (awaiting (:proposals enquiries))))
          prior (:enquiries previous)
          rail (if (and prior (every? #(identical? (get prior %) (get q %)) [:names :directory :trees]))
                 (:rail prior)
                 (rail-requests q))
          item (assoc (select-keys state [:layout :status :actor :notice :updated? :menu? :filter :creating :related])
                      :enquiries (assoc q :rail rail :browsers (select-keys (:browsers enquiries) (keys rail))))]
      (if (= previous item) previous item))))

(defn render-items
  "Keyed Spindel items compare by identity. Keep only visible inputs from
   the preceding frame, never a history of closed or unauthorized panes."
  [previous {:keys [layout enquiries status]}]
  (when (= status :online)
    (let [prior (into {} (map (juxt :key identity)) previous)
          reuse (fn [item] (let [old (prior (:key item))] (if (= old item) old item)))]
      (into []
            (mapcat (fn [[i k]]
                      (let [data (pane-data enquiries k)
                          record (get-in data [:files :document :domain :record])]
                        (cond-> [(reuse {:key (panes/route k) :index i :layout layout
                                         :names (cond-> (:names enquiries)
                                                  record (assoc k (:title record)))
                                         :data (assoc data
                                                      :attention (when (zero? i) (feedback/attention (get-in enquiries [:settings :personal])))
                                                      :theme (:theme layout)
                                                      :height (get-in layout [:columns i :height])
                                                      :bottom? (contains? (:bottom layout) k)
                                                      :context? (contains? (:contexts layout) k))})]
                          (< i (count (:cuts layout)))
                          (conj (reuse {:key (str "divider-" i) :index i :cuts (:cuts layout)}))))))
            (map-indexed vector (panes/showing layout))))))

(defn may-ask?
  "Whether this person can start the agent: the owner of the room, or everyone
   if the owner allowed it for this agent."
  [workspace agent]
  (boolean (or (:manage-agents? workspace) (= "room" (:ask agent)))))

(defn takes
  "The one of these agents that answers a message which names nobody. If two would, neither does."
  [agents text]
  (let [taken (cond-> #{"decides"} (str/ends-with? (str/trim text) "?") (conj "questions"))
        [agent & more] (filter (comp taken :answers) agents)]
    (when-not more agent)))

(defn asks-in-thread?
  "Whether text in a thread can start an assistant: a mention can, and in a
   personal room so can plain text. A thread about a proposal needs the mention,
   because a request there makes a new version."
  [workspace text proposal]
  (boolean (or (re-find #"^\s*(?:/ask\s+)?@" (or text ""))
               (and (get-in workspace [:models :personal?]) (not proposal)))))

(defn only-answered?
  "Whether the thread of a message holds nothing but the answer that stands
   below it in the room."
  [chat {:keys [id discussion]}]
  (and (= 1 (:replies discussion))
       (boolean (some #(and (= id (:reply %)) (:model-run %) (not (:discussion-only? %))) chat))))

(defn lacks-assistant?
  "Whether this person could add an assistant to a room that has none."
  [{:keys [agents models manage-agents?]}]
  (boolean (and manage-agents? models (not-any? #(and (:active %) (= "contextual" (:policy %))) agents))))

(defn direct-assistant
  "The one assistant a message mentions, wherever it stands in the text, or
   plain text to the sole contextual assistant in a personal room. In a shared
   room a message that names nobody goes to the one agent that answers such
   messages, marked `:unaddressed?`. Explicit /ask may name other room
   members after the assistant. Ordinary mixed mentions stay room posts."
  [workspace draft replying]
  (when-not (or replying (:route draft) (:citation draft))
    (let [raw (str/trim (or (:text draft) ""))
          explicit (some-> (re-find #"^/ask\s+(@[A-Za-z][A-Za-z0-9-]*)(?:[\s,:]|$)" raw) second str/lower-case)
          text (str/replace raw #"^/ask\s+" "")
          mention #"(^|[\s(])(@[A-Za-z][A-Za-z0-9-]*)"
          handles (into #{} (map (comp str/lower-case peek)) (re-seq mention text))
          agents (filter #(and (:active %) (= "contextual" (:policy %))) (:agents workspace))]
      (cond
        (or (str/blank? text) (str/starts-with? text "/")) nil
        (and explicit (> (count handles) 1))
        (let [people (into #{} (keep #(when (:active %) (:handle %))) (:members workspace))]
          (when (and (every? people (disj handles explicit))
                     (re-find #"[^\s,:]" (str/replace text mention " ")))
            (some #(when (= explicit (:handle %)) %) agents)))
        (= 1 (count handles))
        (when (re-find #"[^\s,:]" (str/replace text mention " "))
          (some #(when (handles (:handle %)) %) agents))
        (not (str/includes? text "@"))
        (if (get-in workspace [:models :personal?])
          (when (= 1 (count agents)) (first agents))
          (some-> (takes (filter #(may-ask? workspace %) agents) text) (assoc :unaddressed? true)))))))

(defn- by-person? [message]
  (not (or (:assignment message) (= :automation (:author-kind message)) (:call message) (:shared message)
           (:transcript? message) (:deleted message))))

(defn refused
  "For the owner of a shared room: the newest message in which somebody else asked an assistant that only
   the owner may ask, as {:id :author :agent}. `elsewhere` has the assistant, by message, of those that were
   refused in a connected group."
  [{:keys [chat manage-agents? models agents thread] :as workspace} elsewhere]
  (when (and manage-agents? models (not (:personal? models)))
    (some (fn [{:keys [id author text reply own-post? may model-run] :as message}]
            (when (and (by-person? message) (not own-post?) (not (:edit may)) (not model-run)
                       (not-any? #(= id (:trigger %)) (:runs models)))
              (when-let [agent (or (when-let [refused (get elsewhere id)] (some #(when (= refused (:id %)) %) agents))
                                   (direct-assistant workspace {:text text}
                                                     (when-not (and thread (asks-in-thread? workspace text nil)) reply)))]
                (when-not (or (:unaddressed? agent) (= "room" (:ask agent)) (not (:active agent)))
                  {:id id :author author :agent agent}))))
          (rseq (vec chat)))))

(defn unanswered
  "The newest message to an assistant that has no model to answer with, as
   {:id :handle :reason}, unless it was answered before the model was turned
   off. Reason is :no-model, :off or :unavailable."
  [{:keys [models chat] :as workspace}]
  (when models
    (let [asked (fn [{:keys [text reply] :as message}]
                  (when (by-person? message)
                    (when-let [agent (direct-assistant workspace {:text text} reply)]
                      ;; One that decides for itself owes nobody an answer.
                      (when-not (and (:unaddressed? agent) (= "decides" (:answers agent)))
                        [message agent]))))
          [{:keys [id]} {:keys [handle route override]}] (some asked (rseq (vec chat)))
          reason (cond (= "off" override) :off
                       (nil? route) :no-model
                       (not (some #{route} (:routes models))) :unavailable)]
      (when (and id reason
                 (not-any? #(= id (:trigger %)) (:runs models))
                 (not-any? #(= id (:reply %)) chat))
        {:id id :handle handle :reason reason}))))

(defn measurement-summary [{:keys [phase score cases output batch job]}]
  (when phase
    (str (if-let [v (:version output)] (str "Draft v" v " · ") "Draft check · ")
         (when (:repeatable? job) (str (:done job) " seeds replayed · "))
         (case phase
           :waiting "waiting for the agent"
           :batch-ready "waiting for simulation"
           :batch-busy "waiting for simulation workers"
           :sampling (str (:done job) " of " (:repetitions batch) " seeds checked")
           :batch-stopped (if (:mismatch job) "replay mismatch, no score"
                              (str "simulation stopped after " (:done job) " seeds, no score"))
           :checking "checking"
           (:matched :mismatch) (str (:passed score) " of " cases " matched")
           :stale (if batch "draft or experiment changed, score discarded" "draft changed, score discarded")
           :incomplete "Run incomplete"
           :interrupted "check interrupted"
           :denied "access changed"
           :invalid-score "invalid score"
           :check-failed "check failed"
           "result unavailable"))))

(defn helper-summary
  "Count visible descendants separately from the parent and from tool steps."
  [{:keys [children limited?]}]
  (when (or (seq children) limited?)
    (let [rows (rest (tree-seq (comp seq :children) :children {:children children}))
          counts (frequencies (map :status rows))
          groups [[:failed "failed"] [:interrupted "interrupted"] [:cancelled "stopped"]
                  [:cancelling "stopping"] [:waiting "waiting"] [:running "working"] [:completed "finished"]]
          other (- (count rows) (reduce + 0 (map #(get counts (first %) 0) groups)))]
      (str (when limited? "Partial · ")
           (count rows) (if (= 1 (count rows)) " helper" " helpers")
           (apply str (for [[k label] groups :let [n (get counts k)] :when n]
                        (str " · " n " " label)))
           (when (pos? other) (str " · " other " other"))))))

(defn steerable? [{:keys [mine? status context]}]
  (and mine? (= :running status) (not (:workflow context))))

(defn thread-steering
  "Only an explicit addition in the active request's thread can steer it.
   Replying to a specific message or addressing someone else is separate."
  [{:keys [thread models]} draft recipient]
  (let [{:keys [trigger agent] :as current} (first (:runs models))]
    (when (and thread (steerable? current)
               (= thread (or (:request-thread current) trigger))
               (not (:reply draft))
               (or (nil? recipient) (= agent (:id recipient))))
      current)))
