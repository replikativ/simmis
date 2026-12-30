(ns is.simm.desktop.actions
  "What people can do with the records of a Memory, written as files of it.

   `lend.action.clj` defines `action`, which says what it is called, which inputs
   it takes and on which pages it is offered, and two functions that only
   compute:

     (problem context inputs) => a sentence that says why not, or nil
     (changes context inputs) => [[:create :loan {:tool tool}] [:set loan {:returned today}]]

   `context` has `:today`, and `:rows` and `:row` to read typed pages. A change
   names types and properties as the schema does. The host makes the files from
   it, checks them against the types and commits all of them or none. So a rule
   can propose nonsense, but not write it."
  (:refer-clojure :exclude [run!])
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [datahike.api :as d]
            [hasch.core :as hasch]
            [is.simm.presentation :as ui]
            [is.simm.desktop.collections :as coll]
            [is.simm.desktop.files :as files]
            [is.simm.schema.crm :as crm]
            [is.simm.schema.managed :as m]
            [is.simm.schema.value :as value]
            [geschichte.repo :as repo]
            [jsonista.core :as json]
            [sci.core :as sci])
  (:import [java.time LocalDate ZoneOffset]
           [java.time.format DateTimeFormatter]
           [java.util Locale]))

(def ^:private max-ms "Longer rules are stopped." 1000)
(def ^:private max-changes 64)
(def ^:private max-rows 10000)
(def ^:private max-options "Pages to choose from for one input." 100)

(defn- shorten [s n] (if (<= (count s) n) s (str (subs s 0 (dec n)) "…")))

(defn- refuse
  "Stop with a sentence that people can read."
  [& text]
  (throw (ex-info (str/join text) {:reason :action-refused :problem (shorten (str/join text) 300)})))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason})))
  ok)

(defn action-path? [path]
  (boolean (and (string? path) (re-find #"(?:^|/)[^/]+\.action\.clj$" path))))

;; Rules are read and called in an interpreter that reaches nothing else.

(defn- within
  "Call `f` on a thread of its own, for at most `max-ms`."
  [f]
  (let [result (promise)
        thread (Thread. ^Runnable (fn [] (deliver result (try {:value (f)} (catch Throwable e {:error e})))))]
    (doto thread (.setDaemon true) (.setName "action") (.start))
    (let [{:keys [value error]} (deref result (* 2 max-ms) {:error (ex-info "Stuck" {:type ::slow})})
          ;; The interpreter wraps what a function of the host throws.
          known (some #(when (or (:reason (ex-data %)) (= ::slow (:type (ex-data %)))) %)
                      (take-while some? (iterate ex-cause error)))]
      (cond (nil? error) value
            (:reason (ex-data known)) (throw known)
            known (let [problem "The rules of this action take too long."]
                    (.interrupt thread)
                    ;; The next time they may not.
                    (throw (ex-info problem {:reason :action-refused :problem problem :slow? true})))
            :else (refuse "The rules of this action failed: " (or (ex-message error) (str (class error))))))))

(def ^:private endless
  "Sequences that would never end get an end."
  (let [cut (partial take 100000)]
    {'range (fn [& args] (cut (apply range args)))
     'repeat (fn ([x] (cut (repeat x))) ([n x] (cut (repeat n x))))
     'cycle (comp cut cycle) 'iterate (comp cut iterate)
     'repeatedly (fn ([f] (cut (repeatedly f))) ([n f] (cut (repeatedly n f))))}))

(defn- input
  "One input as the form shows it. `:type` names what it links to."
  [types [id kind & [option :as options]]]
  (when-not (and (simple-keyword? id) (<= (count options) 1) (contains? #{nil :optional} option)
                 (or (vector? kind) (keyword? kind)))
    (refuse "An input is written as [:name :kind], with :optional after it if it can be left out."))
  (let [label (str/capitalize (str/replace (name id) "-" " "))
        field #(ui/field (name id) label % (not= :optional option))]
    (cond
      (vector? kind) (if (value/choices? kind)
                       (assoc (field "choice") :choices kind)
                       (refuse "The choices of " id " are not a list of texts."))
      (value/by-kind (name kind)) (field (name kind))
      (types kind) (assoc (field "ref") :target (name kind))
      :else (refuse "There is no type or kind of value called " (name kind) "."))))

(defn- complete
  "A map with nothing left to compute in it."
  [x]
  (if (map? x) (update-vals x #(if (and (coll? %) (not (map? %))) (into [] (take 65) %) %)) x))

(defn- compiled
  "The rules in a file, for a schema with these `types`."
  [text types]
  (let [until (volatile! 0)
        guard (fn [& _] (when (< (long @until) (System/nanoTime)) (throw (ex-info "Too slow" {:type ::slow}))))
        timed (fn [f] (within #(do (vreset! until (+ (System/nanoTime) (* (long max-ms) 1000000))) (f))))
        ctx (sci/init {:interrupt-fn guard :deny '[rand rand-int rand-nth random-sample random-uuid shuffle]
                       :namespaces {'clojure.core endless}})
        [{:keys [title button on inputs says said way] :as action} problem changes]
        (timed (fn []
                 (sci/eval-string* ctx text)
                 (let [space (or (second (re-find #"\(ns\s+([^\s()]+)" text)) (sci/eval-string* ctx "(ns-name *ns*)"))]
                   (mapv #(sci/eval-string* ctx (str "(some-> (resolve '" space "/" % ") deref)")) ["action" "problem" "changes"]))))
        text? #(and (string? %) (not (str/blank? %)) (<= (count %) 300))
        on (if (keyword? on) [on] on)]
    (when-not (and (map? action) (every? #{:title :button :on :inputs :says :said :way} (keys action)) (text? title) (text? says)
                   (or (nil? said) (text? said)) (or (nil? button) (text? button)))
      (refuse "An action needs a :title and a sentence, :says, and can have a :button, :on, :inputs, :said and :way."))
    (when-not (and (sequential? on) (seq on) (every? keyword? on))
      (refuse ":on names the types on whose pages the action is offered."))
    (when-let [missing (first (remove types on))] (refuse "There is no type called " (name missing) "."))
    (when-not (contains? #{nil :done} way) (refuse "This kind of action, " way ", cannot run yet."))
    (when-not (and (or (nil? inputs) (and (vector? inputs) (<= (count inputs) 24) (every? vector? inputs)))
                   (or (empty? inputs) (apply distinct? (map first inputs))))
      (refuse ":inputs is a list of different inputs."))
    (when-not (and (ifn? changes) (or (nil? problem) (ifn? problem))) (refuse "An action needs a function called changes."))
    {:title title :button (or button title) :on (set on) :inputs (mapv (partial input types) inputs) :says says :said (or said says)
     ;; What a function returns is complete before its time is up.
     :problem (fn [context values]
                (when problem (timed #(when-let [p (problem context values)] (shorten (str p) 300)))))
     :changes (fn [context values]
                (timed #(let [found (changes context values)]
                          (into [] (comp (take (inc max-changes)) (map (fn [change] (if (sequential? change) (mapv complete (take 4 change)) change))))
                                (if (or (nil? found) (sequential? found)) found [found])))))}))

(def ^:private cache "Rules by their text and the types they can name." (atom {}))

(defn- load-action [text types]
  (let [k [text types]
        found (or (get @cache k)
                  (let [made (try {:action (compiled text types)}
                                  (catch clojure.lang.ExceptionInfo e
                                    (if-let [problem (:problem (ex-data e))] {:problem problem} (throw e))))]
                    (swap! cache #(assoc (if (< (count %) 128) % {}) k made))
                    made))]
    (if-let [problem (:problem found)] (refuse problem) (:action found))))

;; What rules can read

(defn- short-names
  "The fields of some types by their whole name, and by its last part where that
   says which one is meant."
  [fields]
  (let [by-name (group-by (comp keyword name :name) fields)]
    (into (into {} (keep (fn [[k found]] (when (= 1 (count found)) [k (first found)]))) by-name)
          (map (juxt :name identity)) fields)))

(defn- world
  "Everything about one state of a Memory that an action needs."
  [conn today]
  (let [snapshot (atom @conn)
        basis (files/head snapshot)
        definition (check (m/read-definition snapshot basis) :no-schema)
        plan (m/compile-definition definition)
        aliases (into {} (map (fn [[k id]] [id k])) (:ids definition))
        utc (LocalDate/now ZoneOffset/UTC)
        day (if today (try (LocalDate/parse today) (catch java.time.DateTimeException _ (check false :invalid))) utc)]
    ;; The day depends on where somebody is, but not more than that.
    (check (<= -1 (.between java.time.temporal.ChronoUnit/DAYS utc day) 1) :invalid)
    {:snapshot snapshot :db @snapshot :basis basis :definition definition :plan plan :aliases aliases :today (str day)
     :types (set (get-in definition [:schema :objects]))}))

(defn- row-map [{:keys [db plan aliases]} entity]
  (let [asserted (set (keep aliases (:simmis.row/type entity)))
        fields (when (seq asserted) (:fields (crm/describe plan asserted)))]
    (into {:id (:simmis.row/id entity) :title (:title (coll/summary entity plan db))}
          (for [[k {:keys [name codom cardinality]}] (short-names fields)
                :let [v (get entity ((:bindings plan) name)) plain (if (value/kinds codom) identity :simmis.row/id)] :when (some? v)]
            [k (if (= :many cardinality) (into #{} (map plain) v) (plain v))]))))

(defn- context [{:keys [db definition types today] :as world}]
  (let [read-row #(row-map world %)]
    {:today today
     :row (fn [id] (when-let [e (and (uuid? id) (d/entity db [:simmis.row/id id]))] (read-row e)))
     :rows (fn rows
             ([type] (rows type {}))
             ([type where]
              (when-not (types type) (refuse "There is no type called " type "."))
              (let [found (into [] (comp (map read-row) (filter (fn [row] (every? (fn [[k v]] (= v (get row k))) where)))
                                         (take (inc max-rows)))
                                (coll/members db (get-in definition [:ids type])))]
                (when (< max-rows (count found)) (refuse "This action reads too many pages."))
                found)))}))

;; Running them

(defn- parsed
  "The values of the inputs. A link has to lead to a page of its type."
  [{:keys [db definition]} inputs raw]
  (check (and (map? raw) (every? (set (map :id inputs)) (keys raw))) :invalid)
  (into {}
        (for [{:keys [id label kind target required choices]} inputs
              :let [x (get raw id) blank? (or (nil? x) (= "" x))]
              :when (or (not blank?) required)]
          [(keyword id)
           (cond
             blank? (refuse label " is missing.")
             (= "ref" kind)
             (let [id (when (string? x) (parse-uuid x)) entity (when id (d/entity db [:simmis.row/id id]))]
               (if (contains? (:simmis.row/type entity) (get-in definition [:ids (keyword target)])) id
                   (refuse label " is not a page of the type " target ".")))
             :else (let [codom (if (= "choice" kind) :String (value/by-kind kind)) v (value/parse codom (str x))]
                     (if (and (some? v) (value/valid? {:codom codom :choices choices} v)) v
                         (refuse label " is not a valid " (if (= "choice" kind) "choice" kind) "."))))])))

(defn- day-text [today s]
  (let [day (LocalDate/parse s)]
    (.format day (DateTimeFormatter/ofPattern (if (= (subs today 0 4) (subs s 0 4)) "d MMMM" "d MMMM yyyy") Locale/ENGLISH))))

(defn- sentence [{:keys [db plan today]} inputs values template]
  (let [by-id (into {} (map (juxt :id identity)) inputs)]
    (str/replace template #"\{([^{}\s]+)\}"
                 (fn [[whole id]]
                   (if-let [{:keys [kind]} (by-id id)]
                     (let [v (get values (keyword id))]
                       (cond (nil? v) "—"
                             (= "ref" kind) (:title (coll/summary (d/entity db [:simmis.row/id v]) plan db))
                             (= "date" kind) (day-text today v)
                             (= "boolean" kind) (if v "yes" "no")
                             :else (value/text v)))
                     whole)))))

(defn- stored
  "The value of a property as a record holds it."
  [{:keys [name codom cardinality]} v]
  (let [one (fn [x]
              (cond (and (= :Decimal codom) (integer? x)) (bigdec x)
                    (and (= :Long codom) (integer? x)) (long x)
                    (and (not (value/kinds codom)) (string? x)) (or (parse-uuid x) x)
                    :else x))
        fits? #(if (value/kinds codom) (value/valid? {:codom codom} %) (uuid? %))
        xs (if (= :many cardinality) (if (or (sequential? v) (set? v)) (vec (distinct (map one (take 65 v)))) [::bad]) [(one v)])]
    (when-not (and (every? fits? xs) (<= (count xs) 64)) (refuse "The action gives " (subs (str name) 1) " a value it cannot have."))
    (if (= :many cardinality) xs (first xs))))

(defn- with-values [{:keys [definition plan]} {:keys [roles values] :as record} changed]
  (let [by-id (into {} (map (fn [[k id]] [id k])) (:ids definition))
        fields (short-names (:fields (crm/describe plan (set (map by-id roles)))))]
    (when-not (map? changed) (refuse "A change needs a map of properties."))
    (assoc record :values
           (reduce (fn [values [k v]]
                     (let [{:keys [name] :as field} (or (fields k) (refuse "There is no property called " k " here."))
                           id (get-in definition [:ids name])]
                       (if (or (nil? v) (and (coll? v) (empty? v))) (dissoc values id) (assoc values id (stored field v)))))
                   values changed))))

(defn- edits
  "The new text of every file that `changes` touch."
  [{:keys [snapshot db basis definition types] :as world} command changes]
  (when (< max-changes (count changes)) (refuse "This action changes too much at once."))
  (let [records
        (reduce (fn [records [i [op what data :as change]]]
                  (case op
                    :create
                    (let [id (hasch/uuid [::created command i])]
                      (when-not (types what) (refuse "There is no type called " what "."))
                      (assoc records id {:path (m/record-path id)
                                         :record (with-values world {:roles #{(get-in definition [:ids what])} :values {} :body ""} data)}))
                    :set
                    (let [path (when (and (uuid? what) (d/entity db [:simmis.row/id what])) (m/path-of db what))
                          prior (when path (files/source snapshot path basis))
                          {:keys [record]} (or (records what) (when prior {:record (second (m/page-record definition path prior))})
                                               (refuse "The action changes a page that is not there."))]
                      (assoc records what {:path path :prior prior :record (with-values world record data)}))
                    (refuse "A change is written as [:create type properties] or [:set page properties], not " (shorten (binding [*print-length* 5 *print-level* 3] (pr-str change)) 80))))
                {} (map-indexed vector changes))
        texts (into {} (for [[id {:keys [path prior record]}] records
                             :let [text (m/page-text definition path prior id record)] :when (not= text prior)]
                         [path text]))]
    (when (empty? texts) (refuse "There is nothing to change."))
    texts))

(defn- source [{:keys [snapshot basis]} path]
  (check (action-path? path) :invalid)
  (check (files/source snapshot path basis) :missing))

(defn- explained
  "Call `f`, and say in words why the types refuse what an action writes."
  [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (case (:reason (ex-data e))
           :required (refuse "The action leaves out " (subs (str (:at (ex-data e))) 1) ", which is required.")
           (:invalid-value :orphaned-value) (refuse "What the action would write does not fit its types.")
           (throw e)))))

(defn- prepared
  "What an action does on this state of the Memory: the new files, the sentences
   about it, and a digest of all that somebody agrees to."
  [{:keys [types today] :as world} rules {:keys [command text]}]
  (let [{:keys [title button inputs says said problem changes]} (load-action rules types)
        values (parsed world inputs (coll/parse-json text))
        context (context world)
        _ (when-let [why (problem context values)] (refuse why))
        changes (changes context values)
        docs (edits world command changes)
        ;; A date that the rules take from the day it is done may be a later one.
        does (str (hasch/uuid (walk/postwalk #(if (= today %) ::today %) (mapv #(vec (take 3 %)) changes))))
        says (sentence world inputs values says)]
    {:title title :button button :says says :said (sentence world inputs values said) :docs docs :values values
     :rules (str (hasch/uuid rules)) :does does :digest (str (hasch/uuid [rules says does]))}))

(defn- page-named
  "The ID of the page of a type that `s` names, by its path or a title that no
   other page of the type has."
  [{:keys [snapshot db basis definition plan]} target s]
  (or (when-let [text (files/source snapshot s basis)] (some-> (m/page-record definition s text) first str))
      (let [found (for [entity (coll/members db (get-in definition [:ids (keyword target)]))
                        :let [{:keys [id title]} (coll/summary entity plan db)] :when (= s title)] id)]
        (when (= 1 (count (take 2 found))) (first found)))))

(defn prepare
  "What an action would do now, in a sentence. Nothing is written. An agent
   knows pages by path or title. The request keeps their IDs."
  [conn {:keys [action today text] :as cmd}]
  (let [{:keys [types] :as world} (world conn today)
        rules (source world action)
        {:keys [inputs]} (load-action rules types)
        raw (coll/parse-json text)
        _ (check (map? raw) :invalid)
        text (json/write-value-as-string
              (reduce (fn [raw {:keys [id target]}]
                        (let [x (get raw id)]
                          (if (and target (string? x) (not (str/blank? x)) (nil? (parse-uuid x)))
                            (assoc raw id (or (page-named world target x) x)) raw)))
                      raw inputs))
        {:keys [docs] :as found} (prepared world rules (assoc cmd :text text))]
    (explained #(vec (m/changes (:db world) docs)))
    (assoc (select-keys found [:title :button :says :rules :digest]) :today (:today world) :text text)))

(defn done
  "What a command has done, whoever gave it, or nil."
  [conn command]
  (when-let [{:file-save/keys [revision]} (d/entity @conn [:file-save/id (parse-uuid command)])]
    {:revision (str revision)
     :said (first (str/split-lines (:geschichte.commit/message (repo/commit-by-id conn revision))))}))

(defn run!
  "Do it now. The rules see the Memory as it is, and the commit is refused if
   what they return does not fit the types. `:basis` is the revision that the
   person saw: if the rules are different since, nothing happens. With `agreed`,
   the digest of what they saw, nothing happens if anything is different.
   `asked-by` names the agent that asked for it. What it did is the `::step` of
   the result's metadata, for `again`."
  ([conn actor cmd] (run! conn actor cmd nil))
  ([conn actor {:keys [command basis action text today] :as cmd} {:keys [agreed asked-by]}]
   (locking conn
     (if-let [{:keys [said]} (done conn command)]
       ;; Asked again. The digest of the receipt decides whether it is the same request.
       (assoc (files/publish-batch! conn actor cmd (constantly nil)) :said said)
       (let [{:keys [snapshot] :as world} (world conn today)
             rules (source world action)
             _ (when-not agreed
                 (check (= rules (when-not (= "empty" basis) (files/source snapshot action basis))) :stale))
             {:keys [says said docs values digest does] :as found} (prepared world rules cmd)
             _ (when-not (or (nil? agreed) (= agreed digest))
                 (throw (ex-info "changed" {:reason :changed :offer (assoc (select-keys found [:title :button :says :rules :digest])
                                                                          :today (:today world))})))
             message (str said
                          ;; Later the same step can be taken again elsewhere.
                          "\n\nAction: " action "\nInputs: " (binding [*print-length* nil *print-level* nil *print-namespace-maps* false]
                                                               (pr-str (into (sorted-map) values)))
                          (when asked-by (str "\nAsked by: " asked-by)))]
         (-> (explained #(files/publish-batch! conn actor (assoc cmd :basis (or basis (:basis world)))
                                               (constantly [docs]) :message message :onto (:basis world)))
             (assoc :said said)
             (with-meta {::step {:action action :text text :today (:today world) :says says :does does}})))))))

(defn again
  "Why a step that `run!` took elsewhere would not be taken the same way on the
   Memory as it is at `conn`, as a `:problem` in words, or nil. Nothing is written."
  [conn {:keys [action text today does]}]
  (try
    (let [utc (LocalDate/now ZoneOffset/UTC)
          ;; Its own day, until it is over everywhere.
          day (if (<= -1 (.between java.time.temporal.ChronoUnit/DAYS utc (LocalDate/parse today)) 1) today (str utc))
          world (world conn day)
          found (prepared world (source world action) {:command (str (random-uuid)) :text text})]
      (explained #(vec (m/changes (:db world) (:docs found))))
      (when-not (= does (:does found)) {:problem "It would do something else now."}))
    (catch clojure.lang.ExceptionInfo e
      (let [{:keys [reason problem slow?]} (ex-data e)]
        (when-not reason (throw e))
        (cond-> {:problem (or problem (if (= :missing reason) "This action is not there any more." "It cannot be done any more."))}
          slow? (assoc :slow? true))))))

;; Offering them

(defn- paths [snapshot basis]
  (when-not (= "empty" basis)
    (take 100 (sort (filter action-path? (keys (repo/tree-at snapshot (parse-uuid basis))))))))

(defn- options
  "The pages of a type that an input can link to, by title."
  [{:keys [db definition plan]} target]
  (->> (coll/members db (get-in definition [:ids (keyword target)]))
       (map #(coll/summary % plan db)) (take 1000)
       (sort-by (comp str/lower-case :title)) (take max-options) vec))

(defn offered
  "The actions for the typed page `id`, with what each input can link to. An
   action that cannot be read is told about at its own file."
  [conn id]
  (when-let [found (when id (seq (paths conn (files/head conn))))]
    (let [{:keys [snapshot db basis definition plan types] :as world} (world conn nil)
          entity (d/entity db [:simmis.row/id id])
          mine (into #{} (keep (into {} (map (fn [[k id]] [id k])) (:ids definition))) (:simmis.row/type entity))
          options (memoize (partial options world))]
      (vec (for [path found
                 :let [{:keys [title button on inputs]}
                       (try (load-action (files/source snapshot path basis) types)
                            (catch clojure.lang.ExceptionInfo e (when-not (:problem (ex-data e)) (throw e))))]
                 :when (and on (some on mine))
                 :let [here (first (filter #(and (:target %) (mine (keyword (:target %)))) inputs))]]
             {:path path :title title :button button
              :inputs (mapv (fn [{:keys [target] :as input}]
                              (cond-> input
                                target (assoc :targets (mapv #(select-keys % [:id :title]) (options target)))
                                (= input here) (assoc :value (str id)
                                                      :targets [(select-keys (coll/summary entity plan db) [:id :title])])))
                            inputs)})))))

(defn catalog
  "What an agent can ask for: every action of the Memory, or one of them with
   the pages that its inputs can link to."
  [conn action]
  (let [{:keys [snapshot basis types today] :as world} (world conn nil)]
    {:today today
     :actions (vec (for [path (if action [action] (paths snapshot basis))]
                     (try (let [{:keys [title on inputs says]} (load-action (source world path) types)]
                            {:action path :title title :on (vec (sort (map name on))) :says says
                             :inputs (mapv (fn [{:keys [target] :as input}]
                                             (cond-> input (and action target) (assoc :pages (mapv #(select-keys % [:title :path]) (options world target)))))
                                           inputs)})
                          (catch clojure.lang.ExceptionInfo e
                            (if-let [problem (:problem (ex-data e))] {:action path :problem problem} (throw e))))))}))

(defn described
  "What the file of an action says to people, or why it does not work."
  [conn text]
  (try
    (let [{:keys [title on inputs says]} (load-action text (:types (world conn nil)))]
      {:title title :on (sort (map name on)) :inputs (mapv :label inputs) :says says})
    (catch clojure.lang.ExceptionInfo e
      (case (:reason (ex-data e))
        :action-refused {:problem (:problem (ex-data e))}
        :no-schema {:problem "This Memory has no types yet."}
        (throw e)))))

(defn offer
  "Add to what a person reads which actions the page has, or what an action does."
  [conn {{:keys [path text typed domain]} :document :as result}]
  (let [id (or (get-in typed [:record :id]) (get-in domain [:record :id]))
        found (when id (seq (offered conn (parse-uuid id))))]
    (cond-> result
      found (assoc-in [:document :actions] (vec found))
      (and text (action-path? path)) (assoc-in [:document :action] (described conn text)))))
