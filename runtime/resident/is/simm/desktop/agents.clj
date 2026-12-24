(ns is.simm.desktop.agents
  "Owner-defined local personas, room assignments and human-post attention."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.discourse.attention :as attention]
            [dvergr.room.continuation :as continuation]
            [dvergr.room.resident :as resident]
            [hasch.core :as hasch]
            [is.simm.desktop.speaker :as speaker]))

(def source (slurp (io/resource "is/simm/desktop/assistant.sci")))
(def program (continuation/source-id source))
(def policies ["contextual" "mention" "always" "manual"])
(def askers
  "Who may start a contextual agent. The room's owner pays either way."
  ["owner" "room"])
(def answering
  "Which messages reach a contextual agent: those that mention it, also
   questions to nobody in particular, or every one, to decide for itself."
  ["mentions" "questions" "decides"])
(def template-prompts
  {"secretary" "Organize the request into a concise follow-up. Never claim to have scheduled or sent anything."
   "researcher" "Help design a concise research plan. Distinguish assumptions from evidence."
   "reviewer" "Review the request critically. Flag missing evidence and suggest a next step."})

(def personas ["secretary" "researcher" "reviewer"])
(defn prompt [{:keys [persona instructions]}]
  (str (template-prompts persona) (when (seq instructions) (str "\n" instructions))))
(defn default-agent [actor]
  {:command (str (hasch/uuid [::var actor])) :basis 0 :handle "var" :name "Vár"
   :persona "secretary" :policy "contextual"})
(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn install! [conn]
  (when-not (dh/entity @conn [:db/ident :simmis.assignment/id])
    (dh/transact conn
      (mapv (fn [[k t]]
              (cond-> {:db/ident k :db/cardinality :db.cardinality/one :db/valueType t}
                (= k :simmis.assignment/id) (assoc :db/unique :db.unique/identity)))
            {:simmis.assignment/id :db.type/uuid :simmis.assignment/actor :db.type/keyword
             :simmis.assignment/agent :db.type/uuid :simmis.assignment/owner :db.type/string
             :simmis.assignment/handle :db.type/string :simmis.assignment/name :db.type/string
             :simmis.assignment/persona :db.type/string :simmis.assignment/program :db.type/uuid
             :simmis.assignment/policy :db.type/string :simmis.assignment/active :db.type/boolean
             :simmis.assignment/removed :db.type/boolean}))))

(defn prepare [{:keys [roster agent-version]} {:keys [op actor handle name persona agent basis] :as row}]
  (check (= basis agent-version) :stale)
  (case op
    :add-agent
    (let [handle (str/lower-case handle)]
      (check (and (re-matches #"[a-z][a-z0-9-]{0,30}" handle)
                  (not (#{"guide" "team" "everyone"} handle))
                  (not (re-find #"[\p{Cntrl}]" name))) :invalid)
      (check (< (count (remove :removed (vals roster))) 16) :invalid)
      (check (not-any? #(and (not (:removed %)) (= (:handle %) (str "@" handle))) (vals roster)) :conflict)
      (assoc row :program program :identity (hasch/uuid [::agent actor handle name persona])))
    :set-agent
    (do (check (and (get roster agent) (not (get-in roster [agent :removed]))) :invalid)
        row)))

(defn- endpoint [id] (keyword (str "agent-" id)))

(defn change [s {:keys [op actor command position agent policy route instructions proposals ask answers questions listen compact handle name persona identity program]}]
  (let [id (if (= op :add-agent) command agent)]
    (-> s
        (assoc :agent-version position)
        (update-in [:roster id]
                   (fn [prior]
                     (if prior
                       (cond-> (assoc prior :active (boolean (some #{policy} policies)))
                         (some? listen) (assoc :listen listen :session command)
                         (some? compact) (assoc :compact compact :session command)
                         ask (assoc :ask ask :ask-by actor)
                         answers (assoc :answers answers)
                         ;; Rows written before `answers`.
                         (some? questions) (assoc :answers (if questions "questions" "mentions") :session command)
                         (some? proposals) (assoc :proposals proposals :session command)
                         (some? instructions) (assoc :instructions instructions :session command)
                         ;; Pause changes participation, never the chosen provider or opt-out.
                         (or route (not= policy "contextual")) (assoc :session command)
                         route (assoc :route (when-not (= route "inherit") route))
                         (= policy "remove") (assoc :removed true)
                         (some #{policy} policies) (assoc :policy policy))
                       {:id id :actor (endpoint id) :identity identity :owner actor :program program
                        :handle (str "@" (str/lower-case handle)) :name name :persona persona
                        :active true :policy policy}))))))

(defn projection [s {:keys [op command agent]}]
  (when (#{:add-agent :set-agent} op)
    (let [id (or agent command)
          a (get-in s [:roster id])]
      [{:simmis.assignment/id (parse-uuid id) :simmis.assignment/agent (:identity a)
        :simmis.assignment/owner (:owner a) :simmis.assignment/program (:program a)
        :simmis.assignment/actor (:actor a) :simmis.assignment/name (:name a)
        :simmis.assignment/persona (:persona a) :simmis.assignment/handle (:handle a)
        :simmis.assignment/active (:active a) :simmis.assignment/removed (boolean (:removed a))
        :simmis.assignment/policy (:policy a)}])))

(defn effective
  "Resolve only contextual assignments. An inherited conversation belongs
   to both the room authorization and this specific assignment revision."
  [{:keys [room-route model-session]} {:keys [route policy id session] :as a}]
  (cond
    (not= policy "contextual") (dissoc a :route)
    (= route "off") (assoc a :override route :route nil)
    route (assoc a :override route)
    room-route (assoc a :route room-route
                        :session (str (hasch/uuid [::direct model-session id session])))
    :else a))

(defn sharing
  "Pin the exact set of listening assignments and their model sessions.
   Changing that set starts an empty shared window."
  [s]
  (let [listeners (->> (:roster s) vals (map #(effective s %))
                       (filter #(and (:active %) (:listen %) (= "contextual" (:policy %)) (:route %)))
                       (sort-by :id))]
    (when (seq listeners)
      {:scope (str (hasch/uuid [::listening (mapv (juxt :id :session :route) listeners)]))
       :handles (mapv :handle listeners)})))

(defn visible [s]
  (->> (:roster s) vals (remove :removed) (sort-by :handle)
       (mapv #(-> % (dissoc :owner :actor) (update :identity str) (update :program str)))))

(defn- relevant? [persona text]
  (and (re-find #"(?i)(?:\?|^\s*(?:please|can you|could you|help|review|compare|summarize|research)\b)" text)
       (case persona
         "secretary" true
         "researcher" (re-find #"(?i)\b(?:compare|research|evidence|hypotheses|hypothesis|study|sources?|experiment|measure|data)\b" text)
         "reviewer" (re-find #"(?i)\b(?:review|check|risk|audit|draft|critique)\b" text)
         false)))

(defn contextual-decision
  "A supervisor may replace this pure policy. Enqueue offers an invitation
   for human approval. Neither decision authorizes a model dispatch."
  [{:keys [mentions reply-author text]} {:keys [actor handle persona]}]
  (cond
    (mentions handle) (attention/enqueue :mentioned)
    (seq mentions) (attention/observe :other-addressee)
    (= actor reply-author) (attention/enqueue :follow-up)
    reply-author (attention/observe :other-thread)
    (relevant? persona text) (attention/enqueue :topic)
    :else (attention/observe :ambient)))

(defn attention
  ([s members text] (attention s members text nil contextual-decision))
  ([s members text reply-author decide]
     ;; Only standalone tokens. A manual assignment needs an explicit /ask.
     (let [mentions (into #{} (map (comp str/lower-case second))
                          (re-seq #"(?:^|\s)(@[A-Za-z][A-Za-z0-9-]*)(?=$|[\s,:!?])" text))
           ask (some-> (re-find #"(?i)^\s*/ask\s+(@[a-z][a-z0-9-]*)(?=$|[\s,:])" text) second str/lower-case)
           roster (remove :removed (vals (:roster s)))
           ;; A person who joined later may share a handle with an agent. The
           ;; handle then means the person.
           parties (into {} (map (juxt :handle identity))
                         (concat roster (filter :active members) [{:handle "@guide" :actor :guide}]))
           by-handle (into {} (for [{:keys [handle] :as a} roster :when (identical? a (parties handle))] [handle a]))]
       (check (every? parties mentions) :unknown-mention)
       (check (not-any? #(< 1 (val %)) (frequencies (filter mentions (map :handle members)))) :unknown-mention)
       (when (re-find #"(?i)^\s*/ask(?:\s|$)" text) (check (by-handle ask) :invalid))
       (doseq [handle mentions :let [a (by-handle handle)] :when a]
         (check (:active a) :paused))
       (let [event {:mentions mentions :reply-author reply-author :text text}
             selected (fn [{:keys [actor policy handle active] :as a}]
                        (when active
                          (if (= "contextual" policy)
                            (when (= :enqueue (:activation (attention/decision (decide event a))))
                              [:invite actor])
                            (when (or (= "always" policy) (= handle ask)
                                      (and (= "mention" policy) (mentions handle) (by-handle handle)))
                              [:deliver actor]))))
             endpoints (group-by first (keep selected roster))]
         {:mentions mentions
          :audience (into (set (map second (:invite endpoints)))
                          (map (comp keyword :actor parties)) mentions)
          :targets (set (map second (:deliver endpoints)))}))))

(defn respond! [control parent {:keys [actor program persona active]}]
  (let [id (hasch/uuid [::reply (:id control) (:id parent) actor])]
    (if-let [prior (speaker/lookup-message control id)]
      (check (= [actor :team (:id parent)] ((juxt :from :to :in-reply-to) prior)) :conflict)
      (do
        (check active :paused)
        (check (= program (continuation/source-id source)) :unavailable)
        (let [worker (resident/open! {:source source :timeout-ms 5000
                                      :grant {:room (:id control) :actor actor :operations {}}
                                      :validate-result! #(check (and (string? %) (<= 1 (count %) 1000)) :invalid)})]
          (try
            (let [answer (resident/step! worker {:id (:id parent) :content (:content parent) :persona persona})]
              (d/post! control (assoc (d/reply actor :team answer parent
                                               {:role :assistant :object {:kind ::local :id program}}) :id id)))
            (finally (resident/close! worker))))))))
