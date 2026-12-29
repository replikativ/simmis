(ns is.simm.desktop.review.reviews
  "Proposals: branches that people pushed and that agents made. One card and one
   page, wherever they appear."
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.media :as media]
            [is.simm.desktop.memory.scene :as scene]
            [is.simm.desktop.memory.office :as office]
            [is.simm.desktop.review.comparison :as comparison]
            [is.simm.desktop.review.workflow :as workflow]
            [is.simm.desktop.sync.session :as session]
            [is.simm.desktop.ui.command-status :as command-status]
            [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.ui.icons :as icons]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.workspace.navigation :as navigation]
            [is.simm.desktop.workspace.preview :as preview]
            [org.replikativ.spindel.dom.elements :as el]))

(defn ancestry-link [dispatch! {:keys [room memory generation]}]
  (when (and room memory generation)
    (el/button {:on-click (fn [_]
                             (dispatch! [:editor :history {:room room :source :revisions
                                                           :memory [memory generation]}])
                             (dispatch! [:layout :open :history]))}
      "View ancestry")))

(defn open-thread!
  "Open a thread of a room beside `source`, by default the room."
  [dispatch! room-pane thread & [source]]
  (let [tab (layout/address room-pane {:thread thread})]
    (dispatch! (if (.-matches (js/matchMedia "(max-width: 850px)"))
                 [:layout :open tab]
                 [:layout :discuss tab (or source room-pane)]))))

(defn short-id [s] (if (= "empty" s) "empty" (subs s 0 7)))

(defn conversation-links [pane dispatch! trigger response]
  (el/div {:class "file-toolbar"}
    (mapv (fn [[label target]]
            (when target
              (let [tab (layout/address pane {:anchor target})]
                (el/button {:key label :on-click #(dispatch! [:layout :open tab])} label))))
          [["Show request" trigger] ["Show reply" response]])))

(defn- time-text [ms] (.toLocaleString (js/Date. ms)))

;; In lists

(defn destination [{:keys [memory id]}] (layout/proposal-tab memory id))

(defn status [{:keys [status decide?]}]
  (case status
    :accepted "Accepted" :rejected "Rejected" :withdrawn "Withdrawn" :draft "Draft" :discarded "Discarded"
    (if decide? "Needs review" "Open")))

(defn author [{:keys [agent author-name]}]
  (cond (and agent author-name) (str agent " for " author-name)
        :else (or agent author-name "Someone")))

(defn- files-text [paths]
  (when (seq paths) (str (first paths) (when (next paths) (str " +" (dec (count paths)))))))

(defn card [dispatch! {:keys [id title memory-title version paths parent] :as row} & [branch]]
  (let [tab (cond-> (destination row) branch (layout/proposal-files version (:path branch)))
        open? (= :open (:status row))]
    (el/a {:key id :class (str "proposal-link" (when open? " pending-review"))
           :href (layout/link tab)
           :on-click (fn [e]
                       (when-not (or (.-ctrlKey e) (.-metaKey e) (.-altKey e))
                         (.preventDefault e)
                         (some-> (.-currentTarget e) (.closest "details.proposal-menu") (aset "open" false))
                         (dispatch! [:layout (if (.-shiftKey e) :alongside :open) tab])))}
      (el/span {}
        (el/strong {} title)
        (el/element :small {}
          (str/join " · " (remove nil? [(author row) memory-title (if branch (or (:path branch) "Browse files") (files-text paths))
                                        (when (< 1 version) (str "Version " version))
                                        (when parent "Builds on another")]))))
      (el/span {:class (str "proposal-status" (when (and open? (:decide? row)) " awaiting"))} (status row)))))

(defn listing [rows dispatch! expanded? & [branch]]
  (let [{:keys [open draft decided]} (group-by #(get #{:open :draft} (:status %) :decided) rows)]
    (el/div {:class "proposal-list"}
      (if (seq open)
        (mapv #(card dispatch! % branch) open)
        (el/span {:class "team-note"} "No open proposals"))
      (when (seq draft)
        (el/details {:open true}
          (el/summary {} (str "Drafts · " (count draft)))
          (mapv #(card dispatch! % branch) draft)))
      (when (seq decided)
        (el/details {:open expanded?}
          (el/summary {} (str "Recent decisions · " (count decided)))
          (mapv #(card dispatch! % branch) decided))))))

(defn save-in-draft
  "Offer to save something in a new draft or in one of `rows`. `save!` gets the
   id of that one, or nil."
  [rows waiting save!]
  (let [button (fn [label id]
                 (el/button {:key (or id "new") :type "button" :disabled (boolean waiting)
                             :on-click (fn [e]
                                         (some-> (.-currentTarget e) (.closest "details") (aset "open" false))
                                         (save! id))} label))]
    (if (empty? rows)
      (button "Save in a draft" nil)
      (el/details {:class "proposal-menu"}
        (el/summary {} "Save in a draft")
        (el/div {:class "proposal-popover"}
          (button "New draft" nil)
          (mapv (fn [{:keys [id title paths]}]
                  (button (str title (when-let [n (seq paths)] (str " · " (files-text n)))) id)) rows))))))

(defn perspective [{:keys [proposals] :as state} dispatch!]
  (el/div {:class "team-view tasks-view"}
    (command-status/view state dispatch!)
    (el/div {:class "team-stack review-queue"}
      (el/h2 {} "Proposals")
      (listing proposals dispatch! true))))

(defn menu [rows dispatch!]
  (let [n (count (session/awaiting rows))]
    (preview/control :proposals "Room proposals"
                     (case n
                       0 "Nothing waits for your review. Browse recent decisions."
                       1 "One proposal waits for your review. Open it to compare the files."
                       (str n " proposals wait for your review. Select one to compare the files."))
                     nil (when (pos? n) n) (listing rows dispatch! false))))

(defn references
  "Buttons for the proposals, of those in `rows`, whose files a message cites."
  [rows text dispatch!]
  ;; A message can name a change, never authorize access to its contents.
  (when (and (seq rows) (string? text))
    (into []
          (keep (fn [[token id file]]
                  (when-let [{:keys [title] :as row} (some #(when (= id (:id %)) %) rows)]
                    (let [path (when-not (re-matches #"[0-7]" file)
                                 (try (js/decodeURIComponent file) (catch :default _ nil)))
                          tab (cond-> (destination row) path (layout/proposal-files (:version row) path))]
                      (el/button {:key token :class "thread-action"
                                  :on-click #(dispatch! [:layout :open tab])}
                        (str "Review · " (or path title)))))))
          (distinct (re-seq #"simmis:proposal/([a-f0-9-]{36})/([^\s)>\]]+)" text)))))

;; The page

(defn- needs [missing need] (some #(when (= need (:need %)) %) missing))

(defn- acceptable?
  "Whether only the yes of this person is missing."
  [missing]
  (and (seq missing) (every? :yours? missing)))

(defn- merge-state
  "What stands in the way first, or that nothing does."
  [{:keys [missing mine?] {:keys [explanation]} :merge :as proposal}]
  (when-let [{:keys [need title status]} (first (remove #(= :version (:need %)) missing))]
    (el/p {:class (when-not (#{:agreement :commits} need) "patch-warning") :role "status"}
      (case need
        :parent (if (= :open status)
                  (str "This builds on “" title "”. Accept that one first.")
                  (str "This builds on “" title "”, which was not accepted."))
        :agreement "This merges cleanly into the Memory as it is now."
        :commits "The Memory already has these commits."
        :proposal (str "Nobody is asked to decide yet. Only " (if mine? "you" (or (:author-name proposal) "its author"))
                       " and those who can change this Memory can read it.")
        explanation))))

(defn- wiki-impact [pages room dispatch!]
  (when (seq pages)
    (el/details {:class "review-source"}
      (el/summary {} (str "Wiki links and evidence · " (count (distinct (mapcat :sources pages))) " sources"))
      (mapv
       (fn [{:keys [path sources links related more-links? more-related?]}]
         (el/div {:key path :class "schedule-result"}
           (el/strong {} path)
           (when room
             (el/div {:class "file-toolbar"}
               (mapv (fn [id]
                       (el/button {:class "thread-action" :key id :title id
                                   :on-click #(dispatch! [:layout :open (layout/address (layout/pane :room room) {:anchor id})])}
                         (str "Source " (short-id id)))) sources)))
           (mapv (fn [{:keys [link status from to]}]
                   (el/div {:key link}
                     (str (case status :removed "Removed" :unresolved "Unresolved" :redirected "Redirected" "Linked")
                          " · " link (when from (str " · " (:path from))) (when to (str " → " (:path to))))))
                 links)
           (when more-links? (el/p {} "First 32 link changes shown. Inspect the full diff below."))
           (when (seq related)
             (el/p {} (str "Also referenced by " (str/join ", " related)
                           (when more-related? " and others")))))) pages))))

(defn- called [{:keys [name]}]
  ;; What has no name is the top of a file, with what it imports.
  (if name (str/replace name #"^property-" "") "the file"))

(defn- file-effects
  "What changes in a file, by name, and what else in it uses that."
  [{:keys [changes affected unreadable?]}]
  (let [names (fn [rows]
                (str (str/join ", " (take 12 (distinct (map called rows))))
                     (when (< 12 (count rows)) (str " and " (- (count rows) 12) " more"))))
        says (fn [label rows] (when (seq rows) (str label " " (names rows))))
        changed (fn [change] (filter #(= change (:change %)) changes))
        parts (remove nil? [(says "Edits" (changed :edited)) (says "Adds" (changed :added))
                            (says "Removes" (changed :removed)) (says "Also used here by" affected)
                            (when unreadable? "Not all of it could be read")])]
    (when (seq parts) (el/p {:class "file-effects"} (str/join " · " parts)))))

(defn- uses-elsewhere
  "What the rest of the Memory has that uses what this changes or removes."
  [{:keys [uses more?] :as effects} mount dispatch!]
  (when (seq uses)
    (let [broken (count (filter :gone? uses))]
      (el/details {:class "review-source effects" :open (pos? broken)}
        (el/summary {}
          (str "Used elsewhere · " (count uses) (if (= 1 (count uses)) " place" " places")
               (when (pos? broken) (str " · " broken " still " (if (= 1 broken) "uses" "use") " something removed"))))
        (mapv (fn [{:keys [path line of gone?] :as use}]
                (let [place (str path (when line (str ":" line)))
                      used (str/join ", " (distinct (map called of)))]
                 (el/div {:key (str place ":" (:name use)) :class "schedule-result"}
                  (if mount
                    (el/button {:class "thread-action"
                                :on-click #(dispatch! [:layout :open (layout/address (:pane mount) {:path path})])} place)
                    (el/element :code {} place))
                  (el/span {} (str " " (called use) " uses " used))
                  (when gone? (el/strong {:class "patch-warning"} " Removed here")))))
              uses)
        (el/p {:class "file-effects"}
          (str (when more? "Not all are shown. ") "Found by reading the files. A use that they leave open is missing."))))))

(defn- lint-findings [{:keys [refused rows more?]}]
  (cond
    refused (el/p {:class "file-effects"}
              (case refused
                :too-much "clj-kondo skipped this project (over 500 files or 2 MB of source)."
                :unreadable "clj-kondo could not read a source file."
                "clj-kondo could not finish."))
    (seq rows)
    (el/details {:class "review-source effects" :open true}
      (el/summary {} (str "clj-kondo · " (count rows) (when more? "+") " new"))
      (map-indexed (fn [i {:keys [path line level code]}]
                     (el/div {:key i :class "schedule-result"}
                       (el/element :code {} (str path ":" line))
                       (el/span {} (str (name level) " · " code)))) rows))))

(defn- found-in-code
  "What checks find in the code that they did not find before."
  [{:keys [rows about refused says unread more? light?] :as findings}]
  (cond
    (= :running findings) (el/p {:class "file-effects"} "Checking the code …")
    (= :too-much refused) (el/p {:class "file-effects"} "This is too much code for Lesart.")
    (= :too-long refused) (el/p {:class "file-effects"} "Lesart took too long. Open this again to repeat them.")
    refused (el/p {:class "file-effects"} (str "Lesart could not finish. " says))
    (map? findings)
    (el/div {:class "review-findings"}
      (if (seq rows)
        (el/details {:class "review-source effects" :open true}
          (el/summary {} (str "Checks · " (count rows) (when more? "+") " new" (if (= 1 (count rows)) " finding" " findings")))
          (mapv (fn [[check rows]]
                  (el/div {:key (name check) :class "review-finding"}
                    (el/p {} (get about check))
                    (mapv (fn [{:keys [path line code from]}]
                            (let [place (str path (when line (str ":" line)))]
                              (el/div {:key (str place code) :class "schedule-result"}
                                (el/element :code {} place)
                                (el/span {} (str " in " code))
                                ;; Where what it is about came in.
                                (when (and from (not= [path line] ((juxt :path :line) from)))
                                  (el/span {} (str ", from " (:path from) ":" (:line from)))))))
                          rows)))
                (sort-by key (group-by :check rows)))
          (el/p {:class "file-effects"} "Found by reading the code. Nothing was run."))
        (el/p {:class "file-effects"} "Lesart found nothing new in this code."))
      (when (seq unread)
        (el/p {:class "file-effects"} (str "Not all of it could be read: " (str/join ", " (map #(str (:path %) ":" (:line %)) (take 5 unread))))))
      (when light? (el/p {:class "file-effects"} "There is so much code that the checks were less exact.")))))

(defn- commits [{:keys [commits commit-count]}]
  (el/details {:class "review-source"}
    (el/summary {} (str commit-count (if (= 1 commit-count) " commit" " commits")))
    (mapv (fn [{:keys [oid title author-name time]}]
            (el/div {:key oid :class "schedule-result"}
              (el/element :code {:title oid} (short-id oid))
              (el/span {} (str " " title " "))
              (el/element :small {} (str author-name " · " (time-text time)))))
          commits)
    (when (< (count commits) commit-count)
      (el/p {} (str "The last " (count commits) " are shown.")))))

(defn- checkout [{:keys [git branch] :as proposal}]
  (when (and git (session/pending? proposal))
    (let [address (str js/location.origin git)]
      (el/details {:class "review-source"}
        (el/summary {} "Continue it on your computer")
        (el/pre {} (str "git fetch " address " " branch "\n"
                        "git switch -c " (peek (str/split branch #"/")) " FETCH_HEAD\n"
                        "# edit and commit\n"
                        "git push " address " HEAD:" branch))
        (el/p {:class "team-note"} "In a clone of this Memory, or in an empty repository made with git init. Your push becomes the next version.")))))

(defn- versions [{:keys [versions shown drafted]} {:keys [pane editor]} dispatch!]
  (when (next versions)
    (let [button (fn [{:keys [number by-name agent at oid]}]
                   (el/button {:key (str number) :type "button" :aria-pressed (str (= number (:number shown)))
                               :title (str (author {:agent agent :author-name by-name}) " · " (time-text at) " · " (short-id oid))
                               :on-click #(if-let [location (layout/resource pane)]
                                            (dispatch! [:layout :open (layout/proposal-files pane number (:path location))])
                                            (dispatch! [:editor pane (cond-> (select-keys editor [:feedback-sent])
                                                                       (not= number (:number (peek versions))) (assoc :version number))]))}
                     (str "Version " number)))
          ;; Those who review it need only what was proposed, and what came later.
          [steps proposed] (split-with #(< (:number %) (or drafted 1)) versions)]
      (el/div {:class "patch-controls"}
        (when (seq steps)
          (el/details {:open (boolean (some #(= (:number shown) (:number %)) steps))}
            (el/summary {} (str "Drafted in " drafted " steps"))
            (mapv button steps)))
        (mapv button proposed)))))

(defn- check-result [{:keys [id runner required status tests assertions report ms exit]}]
  (el/div {:class "review-checks" :key (name id)}
    (el/strong {} (str (name id) " · " (name runner) (if required " · required" " · advisory")))
    (el/p {:class (case status :passed "check-passed" :pending "team-note" "check-failed")}
      (str (case status
             :passed (str "Passed" (when tests (str " · " tests " tests · " assertions " assertions")))
             :failed "Failed"
             :pending "Pending"
             :unavailable "Machine unavailable"
             :timeout "Time limit reached"
             :invalid "Check settings need attention"
             "Check could not finish")
           (when (some? exit) (str " · exit " exit))
           (when (and ms (not (#{:pending :unavailable} status))) (str " · " ms " ms"))))
    (when (seq report) (el/pre {} report))))

(defn- check-history [{:keys [reports shown]}]
  (when (seq reports)
    (el/details {:class "review-source"}
      (el/summary {} (str "Check history for version " (:number shown)))
      (mapv (fn [{:keys [phase at basis results]}]
              (el/p {:key (str phase at)}
                (str (time-text at) " · " (if (= phase :trial) "Submitted" "Acceptance attempt")
                     " · main " (subs basis 0 (min 8 (count basis))) " · "
                     (str/join ", " (map (fn [{:keys [id status ms exit]}]
                                           (str (name id) " " (name status)
                                                (when (some? exit) (str " exit " exit))
                                                (when ms (str " (" ms " ms)")))) results)))))
            (reverse reports)))))

(defn- checks
  "What the agent ran on exactly these files."
  [{:keys [checks]}]
  (when (seq checks)
    (el/div {:class "review-checks"}
      (el/strong {} "Ran on this version")
      (el/ul {}
        (map-indexed (fn [i {:keys [command exit ms]}]
                       (el/li {:key (str i)}
                         (el/span {:class (if (zero? exit) "check-passed" "check-failed")}
                           (if (zero? exit) "✓ succeeded" (str "✗ failed (" exit ")")))
                         (el/element :code {} command)
                         (el/span {} (if (< ms 1000) (str ms " ms") (str (.toFixed (/ ms 1000) 1) " s")))))
                     checks)))))

(defn- file-index [pane version changes expanded? dispatch!]
  (let [review? (nil? (layout/resource pane))]
    (el/details {:class (if review? "review-index" "branch-index") :open expanded?}
      (el/summary {} (str (count changes) (if (= 1 (count changes)) " changed file" " changed files")))
      (mapv (fn [i {:keys [path change]}]
              (el/div {:key path :class "proposal-path"}
                (if (= :removed change)
                  (el/span {} (str path " · Deleted"))
                  (ui/jump dispatch! (layout/proposal-files pane version path) path))
                (when review?
                  (el/button {:on-click (fn [e]
                                          (let [root (.closest (.-currentTarget e) ".review-content")
                                                file (aget (.querySelectorAll root ".review-file") i)]
                                            (.focus file)
                                            (.scrollIntoView file #js {:block "start"})))}
                    "Compare"))))
            (range) changes))))

(defn- file-view [{:keys [pane editor files effects]} {:keys [id memory room base revision shown builds-on] :as proposal} mount {:keys [path change size] :as note} dispatch!]
  (let [loaded (get files path)
        note (if (map? loaded) loaded note)
        open! (fn [revision] #(dispatch! [:layout :open (layout/address (:pane mount) {:path path :revision revision})]))]
    (el/div {:key path :class "review-file" :tabindex -1}
      (el/div {:class "file-toolbar"}
        (el/h2 {} path)
        (when (not= :removed change)
          (ui/jump dispatch! (layout/proposal-files pane (:number shown) path)
                   (if (workflow/available? proposal path (:after note))
                     "Review workflow" "Open proposed file")))
        ;; What it builds on is in the Memory once that is accepted.
        (when (and mount base (not= :added change) (or (nil? builds-on) (= :accepted (:status builds-on))))
          (icons/tool :history "Open base" (open! base)))
        (when (and mount revision (= (:number shown) (:version proposal)) (not= :removed change))
          (icons/tool :memory "Open accepted revision" (open! revision)))
        (when room
          (icons/tool :thread "Discuss file"
            #(dispatch! [:cite (layout/pane :room room) (str "simmis:proposal/" id "/" (js/encodeURIComponent path))]))))
      (file-effects (get-in effects [:files path]))
      (cond
        (:office note)
        (el/div {}
          (office/review-layout {:memory memory :proposal id :version (:number shown)} note (get-in editor [:pages path])
                                #(dispatch! [:editor pane (update-in editor [:pages path] not)]) dispatch!)
          (office/review (:office note)))
        (contains? note :before)
        (comparison/view note {:conflict? (some #{path} (when (= :conflict (get-in proposal [:merge :state])) (get-in proposal [:merge :paths])))
                               :mode (get-in editor [:modes path])
                               :choose! #(dispatch! [:editor pane (assoc-in editor [:modes path] %)])})
        (= :loading loaded) (el/p {} "Loading comparison…")
        (and (contains? files path) (media/kind path))
        (media/review {:memory memory :proposal id :version (:number shown)} note dispatch!)
        (contains? files path) (el/p {} (str (case change :added "Added" :removed "Deleted" "Modified") " · No text to compare"
                                             (when size (str " · " size " bytes")) "."))
        :else (el/button {:class "thread-action" :on-click #(dispatch! [:proposal-file pane path])} "Show changes")))))

(defn- discussion [{:keys [pane waiting editor]} {:keys [id room discussion agents funded? agent manage-agents?] :as proposal} dispatch!]
  (let [base {:room room :review id}
        agents (sort-by #(vector (not= (:handle %) (str "@" agent)) (not (:usual? %))) agents)
        choice #(str (:id %) "/" (:route %))
        can-run? (and (seq agents) funded?)]
    (when room
      (el/div {:class "proposal-discussion"}
        (when (seq discussion)
          (el/div {:class "review-comments"}
            (mapv (fn [{:keys [id author text]}]
                    (el/p {:key id} (el/strong {} author) " " text)) discussion)))
        (when (session/pending? proposal)
          (el/form {:class "review-feedback" :key (str id (:tip proposal) (get-in proposal [:merge :attempts]) (:feedback-sent editor))
                    :on-submit
                    (fn [e]
                      (.preventDefault e)
                      (let [data (js/FormData. (.-currentTarget e))
                            text (.get data "feedback")
                            agent (some #(when (= (choice %) (.get data "assignment")) %) agents)
                            action (some-> e .-submitter .-value)
                            evaluation (not-empty (.get data "evaluation"))]
                        (when (and (not waiting) (not (str/blank? text)))
                          (if (= action "comment")
                            (dispatch! [:act (assoc base :op :post :text text) pane])
                            (when (and can-run? agent (#{"revise" "stack"} action))
                              (dispatch! [:act (cond-> (assoc base :op :ask-model :agent (:id agent) :route (:route agent)
                                                             :text text :stack (= action "stack"))
                                                 evaluation (assoc :evaluation evaluation)
                                                 (and (= action "revise") (.has data "repair")) (assoc :repair (get-in proposal [:merge :attempts]))) pane]))))))}
            (when (and can-run? (seq (:evaluations proposal)))
              (el/element :label {}
                "Check the next draft after Request changes "
                (el/element :select {:name "evaluation" :aria-label "Check the next draft"}
                  (el/element :option {:value ""} "No check")
                  (mapv (fn [{:keys [id label path]}]
                          (el/element :option {:key id :value id} (str path " · " label)))
                        (:evaluations proposal)))
                (el/element :small {} " Result in Activity → Runs. The draft stays open.")))
            (when-let [limit (and can-run? manage-agents? (not (seq (:evaluations proposal))) (get-in proposal [:merge :attempts]))]
              (el/element :label {}
                (el/element :input {:name "repair" :type "checkbox"})
                (str " Allow up to " limit " additional paid " (if (= 1 limit) "Run" "Runs")
                     " from the room budget if required checks still fail after Request changes.")))
            (el/element :textarea {:name "feedback" :rows 2 :required true :maxLength 4000
                                   :disabled (boolean waiting) :aria-label "Proposal feedback"
                                   :placeholder "Feedback visible in the room thread…"})
            (el/div {:class "file-toolbar"}
              (el/button {:type "submit" :value "comment" :disabled (boolean waiting)} "Comment")
              (when can-run?
                (el/element :select {:name "assignment" :aria-label "Revision agent"}
                  (mapv (fn [{:keys [handle route usual?] :as row}]
                          (el/element :option {:key (choice row) :value (choice row)}
                            (str handle " · " route (when-not usual? " (once)")))) agents)))
              (when can-run?
                (el/button {:type "submit" :value "revise" :disabled (boolean waiting)
                            :title "Use the room budget for the next version of this proposal"} "Request changes"))
              (when (and can-run? manage-agents? (= :open (:status proposal)))
                (el/button {:type "submit" :value "stack" :disabled (boolean waiting)
                            :title "Ask for a separate proposal on top of this one"} "Build on this"))
              ;; Others cannot ask an agent for changes.
              (when (and (some? funded?) (not can-run?) (or manage-agents? (seq agents)))
                (el/span {:class "team-note"}
                  (if funded? "Enable an agent model in room settings to request changes" "No credit left for agents"))))))))))

(defn- draft-decisions [{:keys [pane waiting]} {:keys [memory id tip title decide? mine? propose? shown]} dispatch!]
  (let [latest? (= tip (:oid shown))
        decide! (fn [decision more]
                  (dispatch! [:act (merge {:op :decide-proposal :memory memory :proposal id :tip tip :decision decision} more) pane]))]
    (when (and propose? (or mine? decide?))
      (el/form {:class "file-toolbar propose-draft" :key (str id title)
                :on-submit (fn [e]
                             (.preventDefault e)
                             (when-not waiting
                               (let [named (str/trim (.get (js/FormData. (.-currentTarget e)) "title"))]
                                 (decide! "proposed" (when-not (contains? #{"" title} named) {:title named})))))}
        (when-not latest? (el/span {} "This is an earlier version. Open the last one to propose it."))
        (el/input {:name "title" :aria-label "Title of the proposal" :maxlength 200 :disabled (boolean waiting)
                   :ref (fn [^js node] (when node (set! (.-defaultValue node) title)))})
        (el/button {:type "submit" :class "desk-action" :disabled (boolean (or waiting (not latest?)))} "Propose")
        (el/button {:type "button" :class "desk-action" :disabled (boolean (or waiting (not latest?)))
                    :on-click #(when (js/confirm "Discard this draft?\n\nIt can still be read, but not changed or proposed.")
                                 (decide! "discarded" nil))}
          "Discard")))))

(defn- decisions [{:keys [pane waiting]} {:keys [memory id tip missing decide? mine? shown] :as proposal} dispatch!]
  (when (= :open (:status proposal))
    (let [latest? (= tip (:oid shown))
          button (fn [label decision enabled? warning]
                   (el/button {:key decision :class "desk-action" :disabled (boolean (or waiting (not enabled?)))
                               :on-click #(when (or (nil? warning) (js/confirm warning))
                                            (dispatch! [:act {:op :decide-proposal :memory memory :proposal id
                                                              :tip tip :decision decision} pane]))}
                     label))]
      (el/div {:class "file-toolbar"}
        (when-not latest? (el/span {} "This is an earlier version. Open the last one to decide."))
        (when decide? (button "Accept" "accepted" (acceptable? missing) nil))
        (when decide? (button "Reject" "rejected" latest? nil))
        (when mine? (button "Withdraw" "withdrawn" latest? "Withdraw this proposal?\n\nThe branch stays. Pushing it again opens a new proposal."))
        (when-not (or decide? mine?)
          (el/span {:class "team-note"}
            (if-let [people (:people (needs missing :agreement))]
              (str "Waiting for " (str/join " or " people) ".")
              "People who can change this Memory decide.")))))))

(defn- playtest-target [mount id shown]
  (assoc (select-keys mount [:room :memory :generation])
         :playtest {:proposal id :version (:number shown) :tip (:oid shown)}))

(defn- playtests [{:keys [pane editor]} {:keys [id changes shown] :as proposal} mount dispatch!]
  (let [paths (into (sorted-set)
                    (comp (map :path) (filter scene/part?)
                          (map #(str/replace % #"\.model\.clj$" ".scene.js"))) changes)
        target (playtest-target mount id shown)
        playing (:playtest editor)]
    (when (and (session/pending? proposal) (:room mount) (seq paths))
      (el/div {:class "review-playtest"}
        (el/div {:class "file-toolbar"}
          (mapv (fn [path]
                  (let [active? (= playing path)]
                    (el/button {:key path :aria-pressed active?
                                :on-click #(dispatch! [:editor pane (if active?
                                                                     (dissoc editor :playtest)
                                                                     (assoc editor :playtest path :version (:number shown)))])}
                      (str (if active? "Leave playtest" "Playtest") " · " path))))
                paths))
        (when (contains? paths playing)
          (el/div {}
            (el/p {} (str "Version " (:number shown) " · Shared in this room. Starts separately from the published simulation."))
            (el/details {}
              (el/summary {} "Playtest reference")
              (el/element :code {:class "playtest-pin"} (pr-str (:playtest target))))
            (scene/view {:path playing} target dispatch!)))))))

(defn- proposal-tree [pane version tree dispatch!]
  (el/details {:class "branch-index"}
    (el/summary {} (str "All files · " (count tree)))
    (mapv (fn [path]
            (el/div {:key path :class "proposal-path"}
              (ui/jump dispatch! (layout/proposal-files pane version path) path))) tree)))

(defn- proposal-editor [{:keys [pane waiting editor]} {:keys [id memory shown version mine? decide? propose? status] :as proposal} dispatch!]
  (let [{:keys [path]} (layout/resource pane)
        {:keys [text] :as draft} (:draft editor)
        enabled? (and (not waiting) propose? (session/pending? proposal) (session/changed? draft))
        draft? (= :draft status)
        submit! (fn [mode]
                  (dispatch! [:act {:op :edit-proposal :memory memory :proposal id :version (:number shown)
                                    :tip (:oid shown) :path path :mode mode :text text} pane]))]
    (el/div {}
      (el/textarea {:class "branch-editor" :value text :spellcheck "false" :aria-label "Proposed text"
                    :maxlength 262144 :disabled (boolean waiting)
                    :on-input #(dispatch! [:editor pane (assoc-in editor [:draft :text] (.. % -target -value))])})
      (el/div {:class "file-toolbar"}
        (when (and (= version (:number shown)) (or mine? decide?))
          (el/button {:disabled (not enabled?) :on-click #(submit! "version")} (if draft? "Save in this draft" "Save new version")))
        (when-not draft?
          (el/button {:disabled (not enabled?) :on-click #(submit! "child")} "Build on this"))
        (el/button {:disabled (boolean waiting)
                    :on-click #(when (or (not (session/changed? draft)) (js/confirm "Discard your changes?"))
                                 (dispatch! [:editor pane {}]))} "Cancel"))
      (when-not draft?
        (el/p {:class "team-note"} "Build on this opens a separate proposal. The original keeps its version.")))))

(defn- branch-files [{:keys [pane editor source] :as state}
                     {:keys [title memory id changes shown] :as proposal} mount dispatch!]
  (let [{:keys [path version]} (layout/resource pane)
        target {:memory memory :proposal id :version version :path path :side "after"}
        entry (some #(when (= path (:path %)) %) changes)
        removed? (= :removed (:change entry))
        editable? (and (:propose? proposal) (session/pending? proposal) (string? source) (<= (count source) 262144))
        playable? (and (not (:draft editor)) (scene/scene? path) (string? source) (:room mount) (session/pending? proposal))
        playing? (and playable? (:playtest editor))
        program (:program editor)
        run (:run program)
        runnable? (and entry (not removed?) (:source-id state) (workflow/available? proposal path source))]
    (el/div {:class "review-content branch-files" :key (layout/route pane)}
      (el/h2 {} title)
      (el/div {:class "file-toolbar"}
        (el/strong {} (str "Version " version (when-not editable? " · Read only")))
        (ui/jump dispatch! (layout/base pane) (if (= :draft (:status proposal)) "Open draft" "Review proposal"))
        (when mount (ui/jump dispatch! (:pane mount) "Open main")))
      (versions proposal state dispatch!)
      (file-index pane version changes (or (nil? entry) removed? (= :unavailable source)) dispatch!)
      (proposal-tree pane version (:tree proposal) dispatch!)
      (when path
        (el/div {:class "review-file"}
          (el/div {:class "file-toolbar"}
            (el/h2 {} path)
            (when (and (nil? entry) (string? source))
              (el/span {:class "team-note"} "Unchanged in this proposal"))
            (when playable?
              (el/div {:class "page-mode" :role "group" :aria-label "Show"}
                (el/button {:aria-pressed (boolean (not playing?)) :on-click #(dispatch! [:editor pane {}])} "Source")
                (el/button {:aria-pressed (boolean playing?) :on-click #(dispatch! [:editor pane {:playtest path}])} "Playtest")))
            (when (and runnable? (not program) (not (:draft editor)))
              (el/button {:on-click #(dispatch! [:editor pane {:program {:path path}}])} "Review and run"))
            (when (and editable? (not playing?) (not (:draft editor)) (or run (not program)))
              (el/button {:on-click #(dispatch! [:editor pane {:draft {:text source :saved source}}])} "Edit file"))
            (when-not (or removed? (= source :unavailable))
              (icons/tool :download "Download file" #(dispatch! [:download target]))))
          (cond
            run
            (el/div {:class "workflow-review" :role "status"}
              (el/p {} (str "Run " (short-id run) " started. In the room, open Participants → Activity → Runs for helpers and checks."))
              (el/div {:class "file-toolbar"}
                (ui/jump dispatch! (layout/pane :room (:room proposal)) "Open room")
                (when (:thread proposal)
                  (el/button {:on-click #(open-thread! dispatch! (layout/pane :room (:room proposal)) (:thread proposal) pane)}
                    "Open room thread"))
                (ui/jump dispatch! (layout/proposal-files pane (:version proposal) nil) "Browse latest draft")))
            (and program runnable?) (workflow/panel state proposal path dispatch!)
            (and program (not= version (:version proposal)))
            (el/p {:role "alert"} "A newer version is available. "
              (ui/jump dispatch! (layout/proposal-files pane (:version proposal) path) "Review latest version")))
          (cond
            (:draft editor) (proposal-editor state proposal dispatch!)
            removed? (el/p {} "This file was deleted in this version.")
            playing? (scene/view {:path path} (playtest-target mount id shown) dispatch!)
            (media/kind path) (media/view target dispatch!)
            (= source :unavailable) (el/p {:role "status"} "This file is unavailable in this version. Choose another changed file.")
            (= source :binary) (el/p {} "Download this file to open it.")
            (string? source) (el/element :pre {:class "proposal-source"} source)
            :else (el/p {} "Loading file…")))))))

(defn page [{:keys [pane directory proposal waiting] :as state} dispatch!]
  (el/div {:class "team-view tasks-view"}
    (el/div {:class "workspace-comparison review-queue"}
      (el/div {:class "review-location"}
        (icons/tool :back "Back to proposals" #(dispatch! [:layout :open :proposals]))
        (el/strong {} "Proposals"))
      (command-status/view state dispatch!)
      (cond
        (nil? proposal) (el/p {} "Loading proposal…")
        (:error proposal) (el/p {:role "alert"} (if (#{:denied :missing} (:error proposal))
                                                  "This proposal does not exist, or you cannot read its Memory."
                                                  "The proposal could not be loaded. Reload the page to try again."))
        :else
        (let [{:keys [memory title text branch opened changes room thread decided decided-name builds-on] :as p} (:proposal proposal)
              mount (navigation/mount directory room memory)]
          (if (layout/resource pane)
            (branch-files state p mount dispatch!)
            (el/div {:class "review-content" :key (:id p)}
              (el/h2 {} title)
              (el/div {:class "review-meta"}
                (el/strong {} (status p))
                (el/span {} (str (author p) " · " (time-text opened)))
                (el/element :code {} branch)
                (when decided (el/span {} (str (status p) " by " (or decided-name "the branch") " · " (time-text decided))))
                (when builds-on
                  (el/span {} "Builds on " (ui/jump dispatch! (destination {:memory memory :id (:id builds-on)}) (:title builds-on)))))
              (el/div {:class "file-toolbar"}
                (when mount (el/button {:on-click #(dispatch! [:layout :open (:pane mount)])} "Open Memory"))
                (when mount (ancestry-link dispatch! mount))
                (when (and room thread)
                  (el/button {:on-click #(open-thread! dispatch! (layout/pane :room room) thread pane)} "Open room thread")))
              (when-not (str/blank? text) (el/p {:class "proposal-text"} text))
              (merge-state p)
              (when-let [results (seq (get-in p [:merge :results]))]
                (el/div {} (el/strong {} "Latest version merged with main") (mapv check-result results)))
              (check-history p)
              (versions p state dispatch!)
              (ui/jump dispatch! (layout/proposal-files pane (get-in p [:shown :number]) nil) "Browse proposed files")
              (playtests state p mount dispatch!)
              (checks p)
              (commits p)
              (checkout p)
              (lint-findings (get-in state [:findings :lint]))
              (found-in-code (:findings state))
              (uses-elsewhere (:effects state) mount dispatch!)
              (wiki-impact (:wiki-impact p) room dispatch!)
              (when (next changes) (file-index pane (get-in p [:shown :number]) changes false dispatch!))
              (when (empty? changes) (el/p {} "No file differs."))
              (mapv #(file-view state p mount % dispatch!) changes)
              (discussion state p dispatch!)
              (if (= :draft (:status p)) (draft-decisions state p dispatch!) (decisions state p dispatch!)))))))))
