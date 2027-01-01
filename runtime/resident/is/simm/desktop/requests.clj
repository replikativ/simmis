(ns is.simm.desktop.requests
  "Actions that agents ask for. An agent of a room never runs one itself. What
   it asks for appears under its answer, in the words of the action and with its
   button, and happens when somebody who may edit the Memory presses it. The
   owner of the room can allow a Memory action there without being asked.
   Calendar suggestions always need the person who asked. The room journal
   keeps who asked, who answered and what is allowed."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [hasch.core :as hasch]
            [is.simm.decision :as decision]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.actions :as actions]
            [is.simm.desktop.arrange :as arrange]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.period :as period]
            [is.simm.desktop.memory-tools :as memory-tools]
            [is.simm.rooms.journal :as journal]
            [jsonista.core :as json]))

(def ^:private max-requests "For one answer." 16)

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

;; What live Runs have asked for so far. It counts once the Run has answered.

(defonce ^:private asked (atom {}))

(defn open! [run] (swap! asked assoc run []))
(defn forget! [run] (swap! asked dissoc run))
(defn of-run [run] (get @asked run))

(defn- ask! [run {:keys [id] :as request}]
  (let [add (fn [rows] (cond (some #(= id (:id %)) rows) rows
                             (< (count rows) max-requests) (conj rows request)
                             :else rows))
        rows (get (swap! asked #(cond-> % (contains? % run) (update run add))) run)]
    (boolean (some #(= id (:id %)) rows))))

(def tool
  {:name "simmis_action"
   :description (str "Actions change the typed records of an attached Memory, such as lending a tool. With memory alone, list "
                     "the actions there. Add action, the path of one, to also see the pages its inputs can link to. Add inputs to "
                     "ask for it: a value for each input by its id, the path of a page for links, dates as YYYY-MM-DD, decimals as \"12.50\". "
                     "People see the sentence of the action under your answer and decide with its button, unless they allowed "
                     "it before. Prefer an action to editing the files of records. Returns EDN.")
   :effect :reads
   :parameters {:type "object"
                :properties {:memory {:type "string" :description "Memory id from the room's catalog."}
                             :action {:type "string"} :inputs {:type "object"}}
                :required ["memory"]}
   :authorize memory-tools/authorize
   :execute
   (fn [input {:keys [run-id] :as ctx}]
     (try
       (let [{:keys [memory action inputs]} (walk/keywordize-keys input)
             read (memory-tools/reader ctx)]
         (if-not inputs
           {:type :success :content (pr-str (read :action {:memory memory :action action}))}
           (let [_ (check (and (string? action) (map? inputs)) :invalid)
                 request {:memory memory :action action}
                 {:keys [says text allowed?] :as found} (read :action (assoc request :command (str run-id) :text (json/write-value-as-string inputs)))
                 request (assoc request :id (str (hasch/uuid [::request run-id memory action (json/read-value text)])))
                 again? (some #(= (:id request) (:id %)) (of-run run-id))]
             (check (ask! run-id (merge request (dissoc found :allowed?))) :limit)
             ;; Not every provider shows a model what it has called before.
             {:type :success
              :content (pr-str {:asked says :inputs inputs
                                :next (str (when again? "You have asked for this before in this answer, and once is enough. ")
                                           (if allowed? "People here allowed this. It is done as soon as you answer."
                                               "People see this sentence with a button under your answer. It has not happened yet, so don't say that it has.")
                                           " Ask for what else is needed, or write your answer now.")})})))
       (catch clojure.lang.ExceptionInfo e
         (let [{:keys [problem reason]} (ex-data e)]
           {:type :error :error (or problem (str "Action refused: " (name (or reason :invalid))))}))))})

(defn- event-text [{:keys [title from until people]}]
  (str title " · " from " – " until (when people (str " · " people))))

(def event-tool
  {:name "simmis_suggest_event"
   :description (str "When asked to schedule, offer a timed event for review on this room's own calendar. "
                     "Everyone in the room can see the details. Only the requester can edit and add it. "
                     "No time is reserved, no invitations are sent and no connected calendars are changed. "
                     "Use simmis_calendar_gaps separately to check availability. Include explicit offsets.")
   :effect :reads
   :parameters contract/calendar-entry
   :authorize memory-tools/authorize
   :execute
   (fn [input {:keys [run-id] :as ctx}]
     (try
       (let [event (walk/keywordize-keys input)]
         ((memory-tools/reader ctx) :suggest-event event)
         (check (ask! run-id {:id (str (hasch/uuid [::event run-id event]))
                              :event event :says (event-text event)}) :limit)
         {:type :success :content "Suggested for review below your answer. Nothing has been booked or sent."})
       (catch clojure.lang.ExceptionInfo _
         {:type :error :error "Event refused. Use a title and two times with explicit offsets, up to 24 hours apart."})))})

;; The journal

(defn admit
  "Keep what a Run asked for, with its answer."
  [s run requests]
  (reduce (fn [s {:keys [id] :as request}]
            (-> s (assoc-in [:requests id] (assoc request :run run :status :open))
                (update-in [:turns run :requests] (fnil conj []) id)))
          s requests))

(defn- index-event [s id {:keys [event status]}]
  (let [{:keys [from] :as entry} (period/appointment event)
        k [from id]]
    (if (= :done status)
      (update s :appointments (fnil assoc (sorted-map)) k (assoc entry :id id :uid id))
      (update s :appointments dissoc k))))

(defn project [s {:keys [op request outcome offer allow memory action]}]
  (case op
    :request-changed (update-in s [:requests request] merge offer)
    :answer-request (let [{:keys [memory action] :as row} (get-in s [:requests request])]
                      (cond-> (assoc-in s [:requests request] (merge row outcome))
                        (:event row) (index-event request (merge row outcome))
                        (:pending-answers s) (update :pending-answers dissoc request)
                        allow (assoc-in [:allowed [memory action]] allow)))
    :withdraw-permission (update s :allowed dissoc [memory action])))

(defn- current-permission? [desk {:keys [by ownership]}]
  (and (= by (access/owner desk)) (= ownership (access/ownership desk))))

(defn allowed?
  "Whether an action needs no answer in this room. That ends when its file
   changes, or when somebody else owns the room."
  [{:keys [state] :as desk} {:keys [memory action rules]}]
  (let [permission (get-in @state [:allowed [memory action]])]
    (boolean (and memory action permission (= rules (:rules permission)) (current-permission? desk permission)))))

(defn waiting
  "What an answered Run asked for and nobody has decided yet."
  [{:keys [state]} run]
  (let [s @state {:keys [requests published?]} (get-in s [:turns run])]
    (when published? (filter #(= :open (:status %)) (map (:requests s) requests)))))

(defn- agent-of [s {:keys [run]}] (get-in s [:turns run]))

(defn- run-action!
  "Do what was shown, once. The room keeps a changed offer and asks again."
  [{:keys [state allowed?] :as host} fold conn actor {:keys [id digest] :as row} today]
  (let [{:keys [handle agent]} (agent-of @state row)
        name (str/replace (or handle "agent") #"^@" "")
        cmd (cond-> (assoc (select-keys row [:memory :action :text :today]) :op :run-action :command id)
              today (assoc :today today)
              allowed? (with-meta {::files/author (str name " <" agent "@agents.simmis.invalid>")}))]
    ;; An answer that was interrupted has already done it.
    (or (actions/done conn id)
        (try
          (let [{:keys [said receipt]} (actions/run! conn actor cmd {:agreed digest :asked-by (str "@" name)})]
            {:said said :revision (:revision receipt)})
          (catch clojure.lang.ExceptionInfo e
            (when-let [offer (:offer (ex-data e))]
              (journal/record! host fold {:op :request-changed :request id :offer offer})
              (throw (ex-info "changed" {:reason :action-refused
                                         :problem "Something about this is different now. Look at it again, then press the button once more."})))
            (throw e))))))

(defn- answer-event!
  [{:keys [state notify! allowed?] :as host} fold {:keys [actor request answer event] :as intent} row]
  (let [turn (agent-of @state row)]
    (check (and (not allowed?) (:published? turn) (= actor (:actor turn))) :denied)
    (check (and (#{"do" "no" "undo"} answer) (= (= "do" answer) (some? event))) :invalid)
    (when event (period/appointment event))
    (let [outcome (cond-> {:by actor :at (System/currentTimeMillis)
                           :status (case answer "do" :done "no" :declined "undo" :undone)}
                    event (assoc :event event :says (event-text event)))]
      (journal/record! host fold (assoc intent :outcome outcome))
      (notify!)
      {:receipt intent})))

(defn answer!
  "Do it, decline it, take it back, or do it and allow it here from now on.
   `edit-memory` returns the Memory if this person may edit it."
  [{:keys [state edit-memory notify!] automatic? :allowed? :as host} fold actor {:keys [command request answer today event]}]
  (let [s @state
        prior (get-in s [:receipts command])
        {:keys [status memory generation revision rules title] :as row} (get-in s [:requests request])
        intent (cond-> {:op :answer-request :command command :actor actor :request request :answer answer}
                 event (assoc :event event))]
    (if prior
      (do (check (= intent (select-keys prior [:op :command :actor :request :answer :event])) :conflict)
          (journal/acknowledge-duplicate! host)
          {:receipt intent})
      (let [_ (check row :missing)
            ;; A worker may have waited outside admission after the Run ended.
            _ (when automatic?
                (check (and (= actor (access/owner host))
                            (= (:room-ownership (agent-of s row)) (access/ownership host))
                            (allowed? host row)) :denied))
            _ (if (= "undo" answer)
                (check (= :done status) :decided)
                ;; Whose yes this is, `edit-memory` checks below.
                (when-let [reason (decision/refusal {:status status :agrees? true})] (check false reason)))]
        (if (:event row)
          (answer-event! host fold intent row)
          (let [_ (when (= "always" answer) (check (access/can? host actor :admin) :denied))
                _ (check (nil? event) :invalid)
                conn (edit-memory memory generation)]
            (try
              (let [outcome (case answer
                              "no" {:status :declined}
                              "undo" (do (arrange/write! conn actor {:op :arrange-files :kind "undo" :revision revision :basis revision
                                                                     :command (str (hasch/uuid [::undo request]))})
                                         {:status :undone})
                              ("do" "always") (assoc (run-action! host fold conn actor row today) :status :done))
                    at (System/currentTimeMillis)]
                (journal/record! host fold (cond-> (assoc intent :outcome (cond-> (assoc outcome :by actor :at at) automatic? (assoc :allowed? true)))
                                             (= "always" answer) (assoc :allow {:rules rules :title title :by actor :at at
                                                                               :ownership (access/ownership host)})))
                {:receipt intent})
              (finally (notify!)))))))))

(defn withdraw!
  "Ask again before this action from now on."
  [{:keys [state notify!] :as host} fold actor {:keys [command memory action]}]
  (let [intent {:op :withdraw-permission :command command :actor actor :memory memory :action action}
        prior (get-in @state [:receipts command])]
    (if prior
      (check (= intent (dissoc prior :position)) :conflict)
      (do (check (get-in @state [:allowed [memory action]]) :missing)
          (journal/record! host fold intent)
          (notify!)))
    {:receipt intent}))

;; Showing them

(defn view
  "What a Run asked for, as the room sees it."
  [{:keys [people]} s run actor]
  (when-let [ids (seq (get-in s [:turns run :requests]))]
    (mapv (fn [id]
            (let [{:keys [by] :as row} (get-in s [:requests id])]
              (cond-> (select-keys row [:id :memory :generation :action :title :button :says :said :status :at :allowed?])
                (:event row) (assoc :event (:event row) :mine? (= actor (:actor (agent-of s row))))
                by (assoc :by (get people by "Somebody")))))
          ids)))

(defn permissions
  "The actions that agents here need not ask for."
  [{:keys [state] :as desk}]
  (vec (for [[[memory action] {:keys [title] :as grant}] (sort-by key (:allowed @state))
             :when (current-permission? desk grant)]
         {:memory memory :action action :title title})))

(defn note
  "What became of the requests of an earlier answer, for the agent."
  [s run]
  (when-let [rows (seq (map (:requests s) (get-in s [:turns run :requests])))]
    (str "\n\n[Actions asked for with this answer: "
         (str/join "; " (for [{:keys [says status]} rows]
                          (str (pr-str says) " " (case status :open "is not decided yet" :done "was done" :declined "was declined" :undone "was done and then undone"))))
         "]")))
