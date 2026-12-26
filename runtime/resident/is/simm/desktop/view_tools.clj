(ns is.simm.desktop.view-tools
  "Experiment. How a room agent tries a view that it writes. The server runs the
   same program as a browser would, on the files of the Run, drafts included,
   and does what a person would do. Nothing is saved or sent."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [dvergr.tools :as tools]
            [is.simm.desktop.worlds :as worlds]
            [is.simm.view.parts :as parts]
            [is.simm.view.program :as program]
            [is.simm.view.records :as records]
            [jsonista.core :as json]
            [muschel.fs :as mfs]))

(def tool-key :simmis-view)
(def ^:private limit-ms "What a browser allows for one answer." 2000)

(def ^:private guide (delay (slurp (io/resource "is/simm/desktop/views.md"))))

(defn- check [ok message] (when-not ok (throw (ex-info message {::invalid true}))))

(defn- resolved [{:keys [filesystem cwd]} path]
  (mfs/resolve filesystem (if (str/starts-with? path "/") path (str (str/replace (or cwd "/") #"/$" "") "/" path))))

(defn- text-of [{:keys [filesystem] :as ctx} path]
  (when (tools/workspace-file? ctx path) (mfs/read-file filesystem (resolved ctx path))))

(defn- notes-of [{:keys [filesystem] :as ctx} folder]
  (let [dir (resolved ctx folder)]
    (when (mfs/exists? filesystem dir)
      (vec (for [name (take 100 (sort (filter #(str/ends-with? % ".md") (map #(str (or (:name %) %)) (mfs/list-dir filesystem dir)))))
                 :let [path (str folder "/" name)]]
             (records/parse path (text-of ctx path)))))))

(defn- data
  "JSON as the browser gives it to a view. Names of key figures stay text."
  [x]
  (cond (map? x) (into {} (map (fn [[k v]] [(keyword k) (if (= k "metrics") v (data v))])) x)
        (coll? x) (mapv data x)
        :else x))

(defn- bounded
  "`load!` and the rest with a limit of time, checked wherever a function starts."
  []
  (let [until (volatile! Long/MAX_VALUE)]
    {:options {:interrupt-fn (fn [& _] (when (> (System/nanoTime) (long @until))
                                         (throw (ex-info (str "This took longer than " limit-ms " ms") {}))))}
     :within (fn [f & args] (vreset! until (+ (System/nanoTime) (* limit-ms 1000000)))
               (try (apply f args) (finally (vreset! until Long/MAX_VALUE))))}))

(defn- nodes [tree] (filter vector? (tree-seq vector? #(nth % 2 nil) tree)))
(defn- words-in [node] (str/join " " (remove vector? (tree-seq vector? #(nth % 2 nil) node))))

(defn- problems
  "What a view gets wrong without failing."
  [tree]
  (distinct
    (concat
      (when (nil? tree) ["The view shows nothing."])
      (for [[tag attrs] (nodes tree)
            :let [known (when (str/starts-with? tag "ui/") (get parts/parts (symbol (subs tag 3))))
                  text? (contains? parts/tags (symbol tag))]
            problem (concat
                      (for [k (keys attrs) :when (not (or (= k :key) (contains? known k) (and text? (= k :title))))]
                        (str tag " does not know " k (when known (str ", only " (str/join " " (sort known))))))
                      (when (and (contains? known :on-change) (not (get-in attrs [:on-change :handler]))) [(str tag " " (pr-str (:label attrs)) " has no :on-change")])
                      (when (and (contains? known :label) (str/blank? (str (:label attrs)))) [(str tag " has no :label")])
                      (when (= tag "ui/choice")
                        (let [options (map #(str (if (coll? %) (first %) %)) (:options attrs))]
                          (when-not (some #{(str (:value attrs))} options)
                            [(str "ui/choice " (pr-str (:label attrs)) " has the value " (pr-str (:value attrs)) ", which is none of its options")])))
                      (when (= tag "ui/chart")
                        (for [{:keys [label values]} (:series attrs) :when (and (:x attrs) (not= (count values) (count (:x attrs))))]
                          (str "ui/chart " (pr-str (:title attrs)) ": " (pr-str label) " has " (count values) " values for " (count (:x attrs)) " places on :x"))))]
        problem))))

(defn- outline
  "The tree as a person would read it: parts, their labels and values."
  [node]
  (if-not (vector? node) node
    (let [[tag attrs children] node
          attrs (into {} (remove (fn [[k v]] (or (= k :key) (nil? v) (:handler v)))) attrs)
          attrs (cond-> attrs (:rows attrs) (update :rows #(let [ks (map (fn [c] (keyword (if (coll? c) (first c) c))) (:columns attrs))]
                                                             (mapv (fn [row] (mapv row ks)) %))))]
      (into (cond-> [(symbol tag)] (seq attrs) (conj attrs)) (map outline) children))))

(defn- target
  "The handler and value that an action of a person means."
  [tree {:keys [click enter value]}]
  (let [found (fn [tag? text? k] (some (fn [[tag attrs :as node]] (when (and (tag? tag) (text? node attrs)) (or (get-in attrs [k :handler]) ::none))) (nodes tree)))
        names (fn [f] (str/join ", " (distinct (keep f (nodes tree)))))]
    (if click
      (let [button (some (fn [[tag _ :as node]] (when (and (= tag "ui/button") (= click (words-in node))) node)) (nodes tree))
            [row handler] (some (fn [[tag attrs]]
                                  (when (= tag "ui/records")
                                    (let [k (some-> (first (:columns attrs)) (#(keyword (if (coll? %) (first %) %))))]
                                      (some (fn [[i row]] (when (= click (str (get row k))) [i (get-in attrs [:on-open :handler])])) (map-indexed vector (:rows attrs))))))
                                (nodes tree))]
        (cond button (do (check (not (get-in button [1 :disabled])) (str "The button " (pr-str click) " is disabled"))
                         [(get-in button [1 :on-click :handler]) nil])
              handler [handler row]
              :else (check false (str "There is no button or row " (pr-str click) ". There are: " (names #(when (= "ui/button" (first %)) (words-in %)))))))
      (let [handler (found #(str/starts-with? % "ui/") (fn [_ attrs] (and enter (= enter (:label attrs)))) :on-change)]
        (check (and handler (not= handler ::none)) (str "There is nothing to enter " (pr-str enter) ". There are: " (names #(when (get-in % [1 :on-change]) (:label (second %))))))
        [handler value]))))

(defn- kept
  "The input after what was asked for, as if it had been saved."
  [input sources asked]
  (reduce (fn [input {:keys [op source record]}]
            (if (= op "save!")
              (let [k (keyword source) saved (update-vals record #(if (keyword? %) (name %) %))
                    file (or (:file saved) (str (get sources k) "/" (records/file-name saved)))
                    note (records/parse file (records/write saved))]
                (update input k (fn [notes] (if (some #(= file (:file %)) notes) (mapv #(if (= file (:file %)) note %) notes) (conj (vec notes) note)))))
              input))
          input asked))

(defn- wrong-asks [sources asked]
  (for [{:keys [op source record]} asked
        problem (when (= op "save!")
                  (let [folder (get sources (keyword source))]
                    (cond (or (nil? folder) (str/ends-with? folder ".clj")) [(str "save! names " (pr-str source) ", which is no folder in sources")]
                          (not (map? record)) ["save! needs a map"]
                          :else (for [[k v] (dissoc record :file :body) :when (coll? v)] (str "save! cannot keep " k ", because it is no plain value")))))]
    problem))

(defn try-view
  "Run the view `code` with `world-of`, from a path and inputs to what the rules
   give, and `notes-of`, from a folder to records. `actions` are what a person
   does then."
  [code {:keys [actions world-of notes-of]}]
  (let [{:keys [options within]} (bounded) phase (volatile! "loading") did (volatile! [])
        person {:me "Agent" :today (str (java.time.LocalDate/now))}
        world? #(str/ends-with? % ".world.clj")]
    (try
      (let [program (within program/load! code options) sources (:sources program)
            inputs (fn [sent] (reduce-kv (fn [m k source]
                                           (if (world? source)
                                             (let [{:keys [state past failure]} (world-of source sent)]
                                               (when failure (vswap! did conj {:world source :failure failure}))
                                               (assoc m k state :past past))
                                             (assoc m k (notes-of source))))
                                         person sources))
            _ (vreset! phase "showing the view before its data has arrived")
            early (within program/show (assoc program :input person))
            _ (vreset! phase "showing the view")
            begun (System/nanoTime)
            first-shown (within program/show (update early :input merge (inputs nil)))
            took (/ (- (System/nanoTime) begun) 1e6)
            [last-shown sent]
            (reduce (fn [[program sent] action]
                      (vreset! phase (str "doing " (pr-str action)))
                      (let [[handler value] (target (:tree program) action)
                            [next asked] (within program/hear program {:round (:round program) :handler handler :value value :n 1})
                            sent (into sent (keep #(when (= "send!" (:op %)) (:value %))) asked)]
                        (vswap! did conj (cond-> {:did action} (seq asked) (assoc :asked-for (mapv #(update % :op (fn [op] (symbol "app" op))) asked))
                                                 (seq (wrong-asks sources asked)) (assoc :problems (vec (wrong-asks sources asked)))))
                        [(within program/show (update next :input kept sources asked)) sent]))
                    [first-shown []] actions)
            _ (vreset! phase "showing the view after the inputs to the world")
            last-shown (if (seq sent) (within program/show (update last-shown :input merge (select-keys (inputs sent) (conj (keep (fn [[k s]] (when (world? s) k)) sources) :past)))) last-shown)]
        (cond-> {:shows (outline (:tree last-shown)) :ms (/ (Math/round (* 100.0 took)) 100.0)
                 :sources (into {} (for [[k source] sources :let [v (get (:input last-shown) k)]]
                                     [source (cond (world? source) (if v "running" "nothing") :else (str (count v) " notes"))]))}
          (seq @did) (assoc :actions @did)
          (seq (problems (:tree last-shown))) (assoc :problems (vec (problems (:tree last-shown))))))
      (catch clojure.lang.ExceptionInfo e
        {:failure {:while @phase :message (program/words e)} :actions @did})
      (catch Throwable e {:failure {:while @phase :message (or (ex-message e) (.getSimpleName (class e)))} :actions @did}))))

(defn- shortened [text]
  (if (> (count text) 16000) (str (subs text 0 16000) " … cut off here") text))

(defn- attempt! [{:keys [path seconds actions]} ctx]
  (if (nil? path)
    {:type :success :content @guide}
    (let [_ (check (str/ends-with? path ".view.clj") "path must end in .view.clj")
          code (text-of ctx path)
          _ (check code (str "There is no file " path))
          shape "actions must be JSON such as [{\"enter\": \"Title\", \"value\": \"Boat\"}, {\"click\": \"Save\"}], at most 50"
          actions (when-not (str/blank? actions)
                    (try (json/read-value actions (json/object-mapper {:decode-key-fn keyword})) (catch Exception _ (check false shape))))
          _ (check (or (nil? actions) (and (vector? actions) (<= (count actions) 50) (every? #(and (map? %) (or (string? (:click %)) (string? (:enter %)))) actions))) shape)
          _ (check (or (nil? seconds) (<= 1 seconds 600)) "seconds must be from 1 to 600")
          folder (str/replace path #"[^/]*$" "")
          world-of (fn [source sent]
                     (if-let [rules (text-of ctx (str folder source))]
                       (let [{:keys [frames metrics failure]} (worlds/trial rules {:seconds (or seconds 20) :inputs (for [value sent] {:at 1 :value value})})]
                         {:state (some-> (peek frames) (json/read-value) (get "state") data)
                          :past (mapv #(hash-map :second (:second %) :metrics (dissoc % :second)) metrics) :failure failure})
                       {:failure (str "There is no file " folder source)}))]
      {:type :success
       :content (shortened (binding [*print-length* 60]
                             (pr-str (try-view code {:actions (map walk/keywordize-keys actions) :world-of world-of :notes-of #(notes-of ctx (str folder %))}))))})))

(def tool
  {:name "simmis_view"
   :description (str "Try a page of Simmis that you write as one file of a Memory, NAME.view.clj: a form, dashboard, work list or the controls of a simulation, in Clojure. "
                     "Call it without path first to read how to write one. With path it runs your draft on the files as you see them and returns what it shows, "
                     "problems, and errors with their line. With actions it then does what a person would do and says what the view asked for. Nothing is saved or sent. Returns EDN.")
   :effect (constantly :reads)
   :parameters {:type "object"
                :properties {:path {:type "string" :description "The .view.clj file, as for read_file."}
                             :actions {:type "string" :maxLength 20000
                                       :description "What a person does, in order, as JSON: click a button or the first cell of a table row by its text, or enter a value where the label says so. Example: [{\"enter\": \"Title\", \"value\": \"Boat\"}, {\"click\": \"Save\"}]"}
                             :seconds {:type "number" :description "For a view with a world: simulated seconds before the view is shown, 20 when omitted."}}}
   :execute (fn [input ctx]
              (try (attempt! (walk/keywordize-keys input) ctx)
                   (catch clojure.lang.ExceptionInfo e
                     (if (::invalid (ex-data e)) {:type :error :error (ex-message e)} (throw e)))))})

(defn register! [] (tools/register! tool))
