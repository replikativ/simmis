(ns is.simm.desktop.steps
  "What an agent did between a question and its answer: the tool calls a Run
   recorded and what its model reported of its thinking. Dvergr records both
   the same way for every provider.

   Everyone in the room sees that a call was made and whether it worked. What
   went in and came out can quote a Memory, so only people who may read every
   Memory the Run could use see that."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [datahike.api :as dh]
            [is.simm.desktop.access :as access]))

(def ^:private shown 48)
(def ^:private text-limit 16000)

(defn- readable?
  ([host actor turn] (readable? (partial access/memory-can? host actor :read) turn))
  ([may-read? {{:keys [memories truncated?]} :memory-authority}]
   (and (not truncated?) (every? #(may-read? (:id %)) memories))))

(defn open-to?
  "Whether this person may read every Memory any Run of the room could use, and
   so all that the room's records and its agents' workspaces can quote. A
   Memory detached since then stays in both. The owner may always read what
   came of Runs while the room was theirs, but not those of an earlier owner."
  [{:keys [state] :as host} actor]
  (let [own? (if (= actor (access/owner host)) #(= actor (:room-owner %)) (constantly false))
        authorities (keep :memory-authority (remove own? (vals (:turns @state))))]
    (readable? host actor {:memory-authority {:truncated? (some :truncated? authorities)
                                              :memories (distinct (map #(select-keys % [:id]) (mapcat :memories authorities)))}})))

(defn- clip [^String s n]
  (if (> (.codePointCount s 0 (.length s)) n)
    (str (.substring s 0 (.offsetByCodePoints s 0 n)) "…")
    s))

(defn- line [text]
  (some-> (first (remove str/blank? (str/split-lines (or text "")))) str/trim (clip 96)))

(defn- read-value [s]
  (try (edn/read-string {:default (fn [_ v] v)} (or s "nil")) (catch Exception _ s)))

(defn- input-text
  "The arguments as a person would write them: a single text on its own,
   otherwise one per line or below its name."
  [s]
  (let [v (read-value s)]
    (cond
      (and (map? v) (= 1 (count v)) (string? (val (first v)))) (val (first v))
      (map? v) (str/join "\n" (for [[k x] v :let [x (if (string? x) x (pr-str x))]]
                                (str (if (keyword? k) (name k) k) (if (str/includes? x "\n") ":\n" ": ") x)))
      (string? v) v
      :else (pr-str v))))

(defn- result-text [s]
  (let [v (read-value s)
        v (if (map? v) (or (:error v) (:content v)) v)]
    (cond (nil? v) "" (string? v) v :else (pr-str v))))

(defn- status [turn call]
  (case (:tool-call/status call)
    :completed :ok
    ;; A call a stopped or interrupted Run left open never came back.
    :running (if (#{:running :stopping} (:status turn)) :running :failed)
    :failed))

(defn- entities [db attr run]
  (map #(dh/entity db (:e %)) (dh/datoms db :avet attr run)))

(defn- trace
  "The recorded steps of a Run, oldest first. A thought stands before the
   calls of the same model response, although it is recorded after them."
  [db turn]
  (let [run (parse-uuid (:run turn))
        calls (entities db :tool-call/run-id run)
        started (into {} (map (juxt :tool-call/tool-use-id :tool-call/started-at)) calls)
        thoughts (filter #(not (str/blank? (:message/reasoning %))) (entities db :message/run-id run))]
    (->> (concat
          (for [m thoughts
                :let [own (sort (keep #(started (:tool-use/id %)) (:message/tool-uses m)))]]
            [(or (first own) (:message/created-at m)) 0 {:id (:message/id m) :thought (:message/reasoning m)}])
          (for [c calls] [(:tool-call/started-at c) 1 {:id (:tool-call/id c) :call c}]))
         (sort-by (juxt first second (comp str :id peek)))
         (mapv peek))))

(defn- summary
  "One small entry per step for the room, the newest ones of a long Run."
  [db may-read? turn]
  (let [steps (trace db turn)
        readable (readable? may-read? turn)
        offered (set (get-in turn [:context :tools]))]
    (when (seq steps)
      (cond-> {:steps (mapv (fn [{:keys [id thought call]}]
                              (if thought
                                (cond-> {:id (str id) :kind :thought}
                                  readable (assoc :line (line thought)))
                                (cond-> {:id (str id) :kind :call :status (status turn call)
                                         :tool (if (or readable (offered (:tool-call/name call)))
                                                 (:tool-call/name call) "tool")}
                                  (:tool-call/duration-ms call) (assoc :ms (:tool-call/duration-ms call))
                                  readable (assoc :line (line (input-text (:tool-call/input call)))))))
                            (take-last shown steps))}
        (and readable (:tried turn)) (assoc :tried (:tried turn))
        (> (count steps) shown) (assoc :steps-omitted (- (count steps) shown))
        (not readable) (assoc :steps-private? true)))))

(defn summaries
  "One reader for this page only. All traces use the page's room value.
   Check each Memory once for this viewer at one organization value."
  [db organization-db actor]
  (partial summary db (memoize (partial access/memory-can-at? organization-db actor :read))))

(defn- bounded [s]
  {:text (clip s text-limit) :cut? (> (count s) text-limit)})

(defn trial
  "Find the exact card, subject to the same visibility as the answer."
  [{:keys [state] :as host} actor {:keys [run trial memory generation]}]
  (let [snapshot @state
        turn (get-in snapshot [:turns run])]
    (when (and (= :completed (:status turn)) (:published? turn)
               (not (get-in snapshot [:changed (str (:response turn)) :deleted?]))
               (readable? host actor turn))
      (let [cards (:tried turn)
            same-start (juxt :memory :generation :path :seconds
                             #(get-in % [:decision :revision]) #(get-in % [:decision :action]))]
        (when-let [chosen (some #(when (= [memory generation trial]
                                          [(:memory %) (:generation %) (get-in % [:decision :id])]) %) cards)]
          {:trial chosen
           :alternatives (filterv #(and (not= chosen %) (= (same-start chosen) (same-start %))) cards)})))))

(defn detail
  "One step in full, or nil when it is not this person's to read."
  [{:keys [state] :as host} actor {:keys [run step]}]
  (when-let [turn (get-in @state [:turns run])]
    (when (readable? host actor turn)
      (when-let [{:keys [thought call]} (some #(when (= step (str (:id %))) %) (trace @(:conn host) turn))]
        (if thought
          {:thought (bounded thought)}
          (cond-> {:status (status turn call)
                   :clojure? (= "clojure_eval" (:tool-call/name call))
                   :input (bounded (input-text (:tool-call/input call)))}
            (:tool-call/result call) (assoc :result (bounded (result-text (:tool-call/result call))))))))))

(defn failure
  "Why a Run gave no answer, as far as everyone in the room may know."
  [{:keys [status reason accounting room-limit?]}]
  (case status
    :interrupted :interrupted
    :cancelled :cancelled
    :failed (cond (or (= :budget-exhausted reason) (pos? (:refused accounting 0)))
                  (if room-limit? :room-limit :credit)
                  (= :invalid reason) :too-long
                  :else :error)
    nil))

(def ^:private markup
  ;; How models without native tool calls write them, and what some leak.
  #"<(?:\|tool_call|/?tool_use|/?tool_call|/?tool_result|/?function_calls|invoke[ >])")

(defn prose
  "A draft without the tool call it may be writing, or the start of one."
  [text]
  (let [m (re-matcher markup (or text ""))
        text (if (.find m) (subs text 0 (.start m)) (or text ""))]
    (str/trimr (str/replace text #"<[/|a-z_]{0,15}\z" ""))))
