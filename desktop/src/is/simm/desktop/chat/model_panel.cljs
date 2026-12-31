(ns is.simm.desktop.chat.model-panel
  "Active room work, messages to a working agent and recorded Run evidence."
  (:require [clojure.string :as str]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.sync.session :as session]
            [is.simm.desktop.review.reviews :as reviews]
            [org.replikativ.spindel.dom.elements :as el]))

(defn unsubmitted
  "The Run changed files that did not become a proposal."
  [{:keys [review-unavailable]}]
  (when review-unavailable
    (el/p {:class "run-unsubmitted" :role "alert"}
      (if (= :limit review-unavailable)
        "These changes are too large for one proposal, so nothing was submitted. The agent keeps them until Simmis restarts. Ask it to split them."
        "No proposal was prepared. The agent keeps the changes until Simmis restarts."))))

(defn running? [run] (#{:running :stopping} (:status run)))

(defn usd
  "A microdollar amount as dollars for display."
  [microdollars]
  (str "$" (.toFixed (/ (or microdollars 0) 1000000) 4)))

(defn unfunded
  "Why no agent can start in this room."
  [reason]
  (case reason
    :room-spent "This room has used its monthly limit for agents. Its owner can raise it in Room settings."
    "The owner of this room has no credit left for agents."))

(defn- summary [{:keys [status handle model context charged settled? silent? usage usage-incomplete? accounting execution-status failure]}]
  (str handle " · " (if-let [workflow (:workflow context)] (str "Workflow " (:path workflow)) model) " · " (name status)
       (when (and (= :interrupted status) (= :completed execution-status))
         " · execution completed, answer unavailable")
       (when (pos? (:refused accounting 0))
         (if (= failure :room-limit) " · reservation exceeded the room’s limit" " · insufficient credit for a reservation"))
       (when (pos? (:forfeited accounting 0)) " · reservation forfeited")
       (if-some [total (:family-charged accounting)]
         (str " · " (usd total) " including helpers · " (usd charged) " for the coordinator")
         (when (some? charged) (str " · " (usd charged) " charged")))
       (when silent? " · chose silence")
       (when settled? " · wallet closed")
       (when-let [{:keys [input output cache-read]} (when (some number? (vals (:tokens usage))) (:tokens usage))]
         (str " · " (or input "?") " in / " (or output "?") " out"
              (when (pos? (or cache-read 0)) (str " · " cache-read " cache read"))))
       (when usage-incomplete? " · usage unknown")))

(defn stream [{:keys [workspace]} message]
  (let [{:keys [handle source] :as latest}
        (some #(when (= message (:trigger %)) %) (get-in workspace [:models :runs]))]
    (when (running? latest)
      (el/div {:class "room-source" :aria-live "polite"}
        (el/element :small {} (str handle (when source (str " · Read " (:path source) " at " (:revision source)))))
        (when-let [text (not-empty (:preview latest))]
          (el/div {:style {:white-space "pre-wrap"} :aria-label "Draft response"} text))
        (el/div {} (if (:waiting-for-helpers? latest) "Waiting for helpers…" "Working…"))))))

(defn silence
  "Say under a question why nobody answers it, and where to change that."
  [{:keys [workspace pane]} dispatch! {:keys [handle reason]}]
  (el/div {:class "file-toolbar" :role "status"}
    (el/element :small {}
      (str handle (case reason
                    :no-model " cannot answer. This room has no model yet."
                    :off " does not answer. Its direct replies are off."
                    :unavailable " cannot answer. Its model is no longer available.")
           (if (:manage-agents? workspace)
             " Change that, then ask again."
             " The owner of the room can change that.")))
    (when (:manage-agents? workspace)
      (el/button {:class "thread-action" :on-click #(dispatch! [:layout :open (layout/settings-tab pane)])}
        "Choose a model"))))

(defn for-everyone [handle]
  (str "Let everyone in this room start " handle "? You pay for it, like for your own requests.\n\n"
       "They use the model and instructions you chose. The agent can read what this room can read."))

(defn allow
  "Tell the owner under a question that its author could not ask, and let them change that here."
  [{:keys [workspace waiting pane]} dispatch! {:keys [author agent]}]
  (let [{:keys [id handle policy]} agent]
    (el/div {:class "file-toolbar" :role "status"}
      (el/element :small {} (str author " wanted to ask " handle ", but only you can."))
      (el/button {:class "thread-action" :disabled (boolean waiting)
                  :on-click #(when (js/confirm (for-everyone handle))
                               (dispatch! [:act {:op :set-agent :room (layout/room pane) :basis (:agent-version workspace)
                                                 :agent id :policy policy :ask "room"} pane]))}
        "Allow everyone in the room"))))

(defn- current [{:keys [workspace]}]
  (first (filter running? (take 1 (get-in workspace [:models :runs])))))

(defn active-run [state]
  (when-let [{:keys [status handle waiting-for-helpers? family]} (current state)]
    (el/span {:class "active-speaker" :role "status"}
      (str handle (cond (= :stopping status) " stopping…"
                        waiting-for-helpers? " waiting for helpers…"
                        :else " working…")
           (when-let [label (session/helper-summary family)] (str " · " label))))))

(defn stop [{:keys [workspace pane waiting] :as state} dispatch!]
  (when-let [{:keys [status run handle mine?]} (current state)]
    (when (or mine? (:manage-agents? workspace))
      (el/button {:class "thread-action" :disabled (boolean (or waiting (= :stopping status)))
                  :on-click #(dispatch! [:act {:op :stop-model :room (layout/room pane) :run run}])}
        (str "Stop " handle)))))

(defn additions
  "What the person told an agent while it worked, and whether it read that."
  [{:keys [workspace pane waiting] :as state} dispatch! {:keys [run additions]}]
  (when (seq additions)
    (let [{:keys [agent mine?] :as latest} (first (get-in workspace [:models :runs]))
          latest? (= run (:run latest))
          working? (and latest? (running? latest))
          recipient (some #(when (= agent (:id %)) %) (:agents workspace))]
      (el/div {:class "run-additions"}
        (mapv (fn [{:keys [id text read?]}]
                (el/div {:key id :class (str "run-addition" (when-not read? " unread"))}
                  (el/p {} text)
                  (el/element :small {}
                    (cond read? "Added while it worked"
                          working? "Added · not read yet"
                          :else "Finished before reading this"))
                  (when (and latest? mine? (not read?) (not working?) (:route recipient)
                             (not (:request-thread latest)) (not (get-in latest [:context :workflow])))
                    (el/button {:class "thread-action" :disabled (boolean waiting)
                                :on-click #(dispatch! [:act (cond-> {:op :ask-model :room (layout/room pane) :agent agent
                                                                     :route (:route recipient) :text text}
                                                              (:session recipient) (assoc :direct (:session recipient)))
                                                       pane])}
                      "Send now"))))
              additions)))))

(defn controls [{:keys [workspace] :as state}]
  (let [blocked? (get-in workspace [:models :blocked?])
        {:keys [trigger] :as active} (current state)
        elsewhere? (and active (not-any? #(= trigger (:id %)) (:chat workspace)))]
    (when (or blocked? elsewhere?)
      (el/div {:class "memory-links"}
        (when blocked? (el/p {:role "alert"} "Run interrupted. Restart Studio to reconcile before another request."))
        (when elsewhere? (stream state trigger))))))

(defn- owned-runs [rows]
  (mapv (fn [{:keys [run actor status settlement children failure-detail]}]
          (el/details {:key run :class "run-entry"}
            (el/summary {:class (when (= :failed status) "helper-failed")}
              (str (str/replace-first actor #"^:" "") " · " (name status) " · " (reviews/short-id run)))
            (when failure-detail (el/p {} failure-detail))
            (el/element :small {} (str run (when settlement (str " · Workspace " (name settlement)))))
            (owned-runs children)))
        rows))

(defn- family-tree [{:keys [children limited? unavailable?]}]
  (el/div {:class "run-family"}
    (cond unavailable? (el/p {} "Run family unavailable.")
          (empty? children) (el/p {} "No visible child Runs at inspection.")
          :else (owned-runs children))
    (when limited? (el/p {} "Showing a limited family snapshot."))))

(defn helpers
  "The same disclosure moves from the request to its reply with the steps."
  [{:keys [workspace]} {:keys [run trigger]} message]
  (when-let [entry (some #(when (= run (:run %)) %) (get-in workspace [:models :runs]))]
    (when (= message (or (:message entry) trigger))
      (let [label (session/helper-summary (:family entry))
            check (session/measurement-summary (:measurement entry))]
        (when (or label check)
          (el/div {:key (str "helpers-" run)}
            (when label
              (el/details {:class "run-helpers"}
                (el/summary {} label)
                (family-tree (:family entry))))
            (when check
              (el/element :small {} (str (get-in entry [:measurement :label]) " · " check)))))))))

(defn- inspect-family [{:keys [pane source-file]} dispatch! run]
  (let [{:keys [root]} (:family source-file)
        selected? (= root run)]
    (el/div {}
      (el/button {:disabled (= run (:run source-file)) :on-click #(dispatch! [:family pane run])}
        (if selected? "Refresh child Runs" "Inspect child Runs"))
      (when selected? (family-tree (:family source-file))))))

(defn history [{:keys [workspace pane proposals] :as state} dispatch!]
  (when-let [models (:models workspace)]
    (el/div {:class "room-source room-runs"}
      (when (empty? (:runs models)) (el/p {} "No model requests in this room yet."))
      (mapv (fn [{:keys [run usage handle status started ended trigger message] :as entry}]
              (el/details {:key run :class "run-entry"}
                (el/summary {}
                  (str handle " · " (if (and (= status :completed) (some :failure (:tool-events entry)))
                                      "replied with tool errors" (name status))
                       (when (and started ended)
                         (str " · " (.toFixed (/ (- ended started) 1000) 1) " s"))
                       (when (:reviews entry) " · proposal")
                       (when-let [label (session/measurement-summary (:measurement entry))]
                         (str " · " label))
                       (when-let [label (session/helper-summary (:family entry))]
                         (str " · " label))))
                (when-let [tree (:family entry)] (family-tree tree))
                (el/p {} (summary entry))
                (when-let [{:keys [source-id timeout-ms output]} (get-in entry [:context :workflow])]
                  (el/p {} (str (when output (str "Expected output " output " · "))
                                "Source " source-id " · " (/ timeout-ms 1000) " s limit · "
                                (usd (:budget-at-start entry)) " available at start")))
                (when-let [{:keys [label path]} (:measurement entry)]
                  (el/p {} (str label " · " path " · " (session/measurement-summary (:measurement entry)))))
                (when-let [{:keys [seed seconds repetitions]} (get-in entry [:measurement :batch])]
                  (let [{:keys [batch_id attempt means mean-se result-id]} (get-in entry [:measurement :job])]
                    (el/details {}
                      (el/summary {} (str "Simulation · seeds " seed "–" (+ seed repetitions -1)
                                          " · " seconds " s each · two replays"))
                      (when batch_id (el/p {} (str "Batch " batch_id " · attempt " attempt)))
                      (when result-id (el/p {} (str "Result " result-id)))
                      (when means
                        (el/div {}
                          (el/strong {} "Metric means across seeds")
                          (mapv (fn [[metric value]]
                                  (el/p {:key (str metric)}
                                    (str (name metric) " · " value
                                         (when-let [se (get mean-se metric)] (str " · standard error " se)))))
                                (sort-by key means)))))))
                (el/element :small {}
                  (str (cond (:published? entry) "Reply published"
                             (:silent? entry) "No reply requested"
                             :else "No published reply")
                       (when-let [s (:settlement-status entry)]
                         (str " · Workspace settlement " (name s)))))
                (when-let [{:keys [basis revision]} (:project entry)]
                  (el/p {} (str "Project base · " basis
                                (when (not= basis revision) (str " · fork " revision)))))
                (when-let [source (:handoff entry)]
                  (el/span {} (str "Quoted Run " source)))
                (mapv (fn [{:keys [step command text]}]
                        (el/p {:key command} (str (cond step (str "Queued into step " (inc step))
                                                       (running? entry) "Pending" :else "Unused") " · " text)))
                      (:guidance entry))
                (reviews/conversation-links pane dispatch! trigger message)
                (el/element :small {} (str "Run " run))
                (when-let [{:keys [provider model adapter]} (:model-spec entry)]
                  (el/p {} (str "Admitted model · " provider " · " model " · " adapter)))
                (when-not (:family entry) (inspect-family state dispatch! run))
                (mapv (fn [id]
                        ;; Without a row, the person cannot read it or it was decided long ago.
                        (when-let [row (some #(when (= id (:id %)) %) proposals)]
                          (reviews/card dispatch! row)))
                      (:reviews entry))
                (unsubmitted entry)
                (when-let [n (get-in entry [:harness :model-steps])]
                  (el/p {} (str n (if (= 1 n) " model step" " model steps"))))
                (when (seq (:recent-tools entry))
                  (el/element :ol {:class "run-tools" :aria-label "Recent tools"}
                    (mapv (fn [i group]
                            (el/element :li {:key i}
                              (let [{:keys [tool failure]} (first group)]
                                (str tool (when (next group) (str " × " (count group)))
                                     (case failure
                                       :domain " · domain not permitted"
                                       :web-helper " · web helper unavailable"
                                       :cancelled " · cancelled"
                                       :evaluation " · evaluation failed"
                                       nil)))))
                          (range) (partition-by identity (or (:tool-events entry)
                                                             (map #(hash-map :tool %) (:recent-tools entry)))))))
                (when-let [source (:source entry)]
                  (el/p {} (str "Read · " (:path source) " · " (:revision source))))
                (when-let [{:keys [estimated-input capacity output-reserve prior-sources tools compact?]}
                           (when-not (get-in entry [:context :workflow]) (:context entry))]
                  (el/p {} (str "First turn · ≈" estimated-input " of " capacity " input tokens"
                                (when (pos? output-reserve) (str " · " output-reserve " reserved for output"))
                                (when (pos? prior-sources)
                                  (str " · " prior-sources " earlier sources rechecked"))
                                (when (seq tools) (str " · " (count tools) " tools"))
                                (if compact? " · summaries allowed" " · summaries off"))))
                (when-let [ids (seq (get-in entry [:context :excerpt-ids]))]
                  (el/details {}
                    (el/summary {} "Room posts included in the request")
                    (mapv (fn [id]
                            (el/button {:key id :class "thread-action"
                                        :on-click #(dispatch! [:layout :open (layout/address pane {:anchor id})])}
                              (str "Message " (subs id 0 8)))) ids)))
                (when (or (seq (:history entry)) (:trimmed? entry))
                  (el/p {} (str (count (:history entry)) " previous exchanges"
                                (when (:trimmed? entry) " · older exchanges omitted")
                                (when (seq (:history entry)) (str " · " (str/join ", " (:history entry)))))))
                (when usage
                  (el/p {} (str (if (some? (:microdollars usage))
                                  (str (:microdollars usage) " µUSD at provider rates")
                                  "Price unavailable")
                                (when-let [n (:notional-microdollars usage)]
                                  (str " · " n " µUSD notional")))))))
            (:runs models)))))
