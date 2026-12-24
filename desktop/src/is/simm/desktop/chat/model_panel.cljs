(ns is.simm.desktop.chat.model-panel
  "Active room work, steering and recorded Run evidence."
  (:require [clojure.string :as str]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.review.reviews :as reviews]
            [is.simm.desktop.memory.notebook :as notebook]
            [org.replikativ.spindel.dom.elements :as el]))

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

(defn- summary [{:keys [status handle model charged settled? silent? usage usage-incomplete? accounting execution-status room-limit?]}]
  (str handle " · " model " · " (name status)
       (when (and (= :interrupted status) (= :completed execution-status))
         " · execution completed, answer unavailable")
       (when (pos? (:refused accounting 0)) (if room-limit? " · stopped at the room's limit" " · stopped, no credit left"))
       (when (pos? (:forfeited accounting 0)) " · reservation forfeited")
       (when (some? charged) (str " · " (usd charged) " charged"))
       (when silent? " · chose silence")
       (when settled? " · wallet closed")
       (when-let [{:keys [input output cache-read]} (when (some number? (vals (:tokens usage))) (:tokens usage))]
         (str " · " (or input "?") " in / " (or output "?") " out"
              (when (pos? (or cache-read 0)) (str " · " cache-read " cache read"))))
       (when usage-incomplete? " · usage unknown")))

(defn review [{:keys [pane waiting]} dispatch! {:keys [proposal handle agent run published? review]}]
  (when (and proposal published?)
    (el/div {:class "room-source"}
      (el/strong {} (str handle " · SCI proposal"))
      (el/pre {} proposal)
      (if-let [row review]
        (if (= :rejected (:status row)) (el/span {} "Rejected") (notebook/output row))
        (el/div {:class "file-toolbar"}
          (el/element :small {} "Review before running. Changes the agent’s interpreter. Output stays private.")
          (mapv (fn [[decision label]]
                  (el/button {:key decision :disabled (boolean waiting)
                              :on-click #(dispatch! [:act {:op :repl :command run :room (layout/room pane)
                                                           :agent agent :decision decision :text proposal} pane])}
                    label))
                [[:approved "Approve and run"] [:rejected "Reject"]]))))))

(defn stream [{:keys [workspace] :as state} dispatch! message]
  (let [{:keys [handle source] :as latest}
        (some #(when (= message (:trigger %)) %) (get-in workspace [:models :runs]))]
    (if-not (running? latest)
      (review state dispatch! latest)
      (el/div {:class "room-source" :aria-live "polite"}
        (el/element :small {} (str handle (when source (str " · Read " (:path source) " at " (:revision source)))))
        (when-let [text (not-empty (:preview latest))]
          (el/div {:style {:white-space "pre-wrap"} :aria-label "Draft response"} text))
        (el/div {} "Working…")))))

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

(defn active-run [{:keys [workspace pane waiting]} dispatch!]
  (let [{:keys [status run handle mine?] :as current} (first (get-in workspace [:models :runs]))]
    (when (running? current)
      (el/div {:class "active-speaker" :role "status"}
        (el/span {} (str handle (if (= :stopping status) " stopping…" " working…")))
        (when (or mine? (:manage-agents? workspace))
          (el/button {:class "thread-action" :title "Stop Run" :aria-label "Stop Run"
                      :disabled (boolean (or waiting (= :stopping status)))
                      :on-click #(dispatch! [:act {:op :stop-model :room (layout/room pane) :run run}])}
            "■"))))))

(defn controls [{:keys [workspace pane waiting] :as state} dispatch!]
  (let [{:keys [runs blocked?]} (:models workspace)
        latest (first runs)
        active? (running? latest)]
    (when (or active? blocked?)
      (el/div {:class "memory-links"}
        (when blocked? (el/p {:role "alert"} "Run interrupted. Restart Studio to reconcile before another request."))
        (when (and (:mine? latest) (= :running (:status latest)))
          (if (and (seq (:guidance latest)) (nil? (:step (peek (:guidance latest)))))
            (el/element :small {} "Instruction queued for the next step, if needed.")
            (el/details {:key (:run latest)}
              (el/summary {} "Steer Run")
              (el/form {:class "file-toolbar"
                        :on-submit (fn [e]
                                     (.preventDefault e)
                                     (let [text (.get (js/FormData. (.-currentTarget e)) "guidance")]
                                       (dispatch! [:act {:op :steer-model :room (layout/room pane)
                                                         :run (:run latest) :text text}])))}
                (el/input {:name "guidance" :required true :maxlength 1000 :aria-label "Instruction for next step"})
                (el/button {:type "submit" :disabled (boolean waiting)} "Send at next step")))))
        (when (and active? (not-any? #(= (:trigger latest) (:id %)) (:chat workspace)))
          (stream state dispatch! (:trigger latest)))))))

(defn- owned-runs [rows]
  (mapv (fn [{:keys [run actor status settlement children]}]
          (el/details {:key run :class "run-entry"}
            (el/summary {} (str actor " · " (name status) " · " (reviews/short-id run)))
            (el/element :small {} (str run (when settlement (str " · " (name settlement)))))
            (owned-runs children)))
        rows))

(defn- family [{:keys [pane source-file]} dispatch! run]
  (let [{:keys [root children limited? unavailable?]} (:family source-file)
        selected? (= root run)]
    (el/div {}
      (el/button {:disabled (= run (:run source-file)) :on-click #(dispatch! [:family pane run])}
        (if selected? "Refresh child Runs" "Inspect child Runs"))
      (when selected?
        (el/div {:class "run-family"}
          (cond unavailable? (el/p {} "Run family unavailable.")
                (empty? children) (el/p {} "No visible child Runs at inspection.")
                :else (owned-runs children))
          (when limited? (el/p {} "Showing a limited family snapshot.")))))))

(defn history [{:keys [workspace pane] :as state} dispatch!]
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
                       (when (:workspace-review? entry) " · proposal")))
                (el/p {} (summary entry))
                (el/element :small {}
                  (str (cond (:published? entry) "Reply published"
                             (:silent? entry) "No reply requested"
                             :else "No published reply")
                       (when-let [s (:settlement-status entry)]
                         (str " · Settlement " (name s)))))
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
                (family state dispatch! run)
                (review state dispatch! entry)
                (mapv (fn [i key]
                        (el/button {:key key :on-click #(dispatch! [:layout :open (layout/address pane {:review key})])}
                          (str "Review workspace changes" (when (> (count (:reviews entry)) 1) (str " · " (inc i))))))
                      (range) (:reviews entry))
                (when (:review-unavailable entry)
                  (el/p {} "Changes remain private in the workspace. No review was prepared."))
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
                (when-let [{:keys [estimated-input capacity output-reserve prior-sources tools compact?]} (:context entry)]
                  (el/p {} (str "First turn · ≈" estimated-input " of " capacity " input tokens"
                                (when (pos? output-reserve) (str " · " output-reserve " reserved for output"))
                                (when (pos? prior-sources)
                                  (str " · " prior-sources " earlier sources rechecked"))
                                (when (seq tools) (str " · " (count tools) " tools"))
                                (when compact? " · automatic compaction enabled"))))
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
