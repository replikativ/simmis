(ns is.simm.desktop.meaning
  "What the files of a Memory define and use: functions, sections, cells.

   Geschichte keeps an index of that in the same database as the files, for main
   and all of its history. Names are those by which others refer to something,
   `app.model.Task.run`, `doc/guide.md#use` or `budget.xlsx#Costs!B3`, see the
   documentation of lesart. They are found by reading, nothing is run, so a use
   that the source leaves open is missing."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [geschichte.code :as code]
            [geschichte.code.checks :as checks]
            [geschichte.code.project :as project]
            [geschichte.content :as content]
            [geschichte.repo :as repo]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.kondo :as kondo]
            [hasch.core :as hasch]
            [lesart.clojure :refer [clojure-file?]]
            [lesart.core :as lesart]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(def ^:private formats (into lesart/source lesart/documents))

(defn- versioned
  "Names depend on files like go.mod. When these say something else, the reader is
   another one, and the index reads its files again."
  [settings {:keys [name] :as reader}]
  (let [given (get settings name)]
    (cond-> reader
      (some seq (vals given)) (update :version str "-" (subs (str (hasch/uuid given)) 0 8)))))

(defn readers
  "The readers for the files of a commit, a `geschichte.repo/source-view`."
  [{:keys [db tree]}]
  (let [text (fn [path] (String. ^bytes (content/read-by-id (atom db) (:content (tree path))) "UTF-8"))
        settings (dissoc (lesart/settings (keys (filter (comp #{33188 33261} :mode val) tree)) text) :unreadable)]
    (into [code/clojure] (map #(versioned settings %)) (lesart/readers (assoc settings :formats formats)))))

(defn readers-at-head [conn]
  (if-let [id (:geschichte.commit/id (repo/head-commit conn))]
    (readers (repo/source-view conn id))
    (readers {:tree {}})))

(defn index!
  "Bring the index of main up to date, and return the readers it is made with.
   Reads nothing again unless something is missing."
  [conn]
  (let [{:geschichte.commit/keys [id]} (repo/head-commit conn)
        readers (readers-at-head conn)]
    (when id
      (let [{:code.ref/keys [commit] indexed :code.ref/readers} (d/entity @conn [:code.ref/name repo/default-branch])]
        (when-not (and (= id (:geschichte.commit/id commit))
                       (every? (set indexed) (map #(str (name (:name %)) "/" (:version %)) readers)))
          (code/index! conn {:readers readers})
          (hidden/forget-text! conn))))
    readers))

(defn- excerpt [text limit]
  (when text (if (< limit (count text)) (str (subs text 0 (dec limit)) "…") text)))

;; Questions

(def ^:private max-rows 200)

(defn- citation [{:keys [memory generation]} revision path]
  (when (and memory generation)
    (str "simmis:memory/" memory "/" generation "/" revision "/" (java.net.URLEncoder/encode ^String path "UTF-8"))))

(defn- asked [name]
  (if (re-matches #":[^\s:/]+/\S+" name) (keyword (subs name 1)) name))

(defn answer
  "Where main defines `:name`, what uses it, what a change of it may affect also
   through others, or which commits changed it, by the `:question`. Tells the `:revision` that the answer is about."
  [conn {:keys [name question] :as request}]
  (check (and (string? name) (not (str/blank? name)) (<= (count name) 512)) :invalid)
  (let [snapshot (atom @conn)
        revision (some-> (repo/head-commit snapshot) :geschichte.commit/id str)
        _ (check revision :missing)
        place (fn [limit] (fn [{:keys [path text] :as row}]
                            (cond-> (assoc (select-keys row [:path :line :kind :name]) :text (excerpt text limit))
                              (:memory request) (assoc :citation (citation request revision path)))))
        rows (case question
               "definitions" (map (place 8000) (code/definitions snapshot (asked name)))
               "uses" (map (place 400) (code/uses snapshot (asked name)))
               "impact" (map #(assoc ((place 400) %) :distance (:distance %)) (code/impact snapshot (asked name)))
               "history" (map (fn [{:keys [time] :as row}]
                                (-> (select-keys row [:commit :author :message :path :name :before :after])
                                    (update :before excerpt 2000) (update :after excerpt 2000)
                                    (assoc :time (inst-ms time))))
                              (rseq (code/history @snapshot name {:readers (readers (repo/source-view snapshot :head))})))
               (check false :invalid))]
    (cond-> {:name name :question question :revision revision :rows (vec (take max-rows rows))}
      (nth (seq rows) max-rows nil) (assoc :more? true))))

;; What a change means

(defn compare-files
  "What differs in each of `files`, `[path before after]` in bytes, nil for none:
   the functions, sections, cells and so on that were added, edited or removed,
   and what else in the same file uses them. Leaves out files that cannot be read
   that way."
  [readers files]
  (into (sorted-map)
        (keep (fn [[path before after]]
                (when-let [{:keys [changes affected errors]} (code/diff path before after {:readers readers})]
                  (when (or (seq changes) errors)
                    [path (cond-> {:changes changes :affected affected} errors (assoc :unreadable? true))]))))
        files))

(defn- whole?
  "Everybody who names a file or a namespace refers to these. That it reads
   differently at the top says nothing about them."
  [{:keys [kind]}]
  (contains? #{:ns :document :module :import :package} kind))

(def ^:private max-names 60)

(defn effects
  "What the changes of `compare-files` mean for the rest of the Memory: per file
   what `:changes`, and the `:uses` of that in what stays as it is, those of
   something that is `:gone` first. `:more?` if it changes too much to follow
   all of it."
  [conn compared]
  (let [snapshot (atom @conn)
        changes (for [[path {:keys [changes]}] compared change changes] (assoc change :path path))
        still (into #{} (comp (filter :after) (mapcat :defines)) changes)
        gone? (complement still)
        touched (into #{} (map (juxt :path :name)) changes)
        names (for [{:keys [before defines] :as change} changes :when before
                    name defines :when (or (gone? name) (not (whole? change)))]
                [name change])
        found (when (repo/head-commit snapshot)
                (for [[name change] (take max-names (sort-by (comp not gone? first) names))
                      use (code/uses snapshot name)
                      :when (not (touched ((juxt :path :name) use)))]
                  (assoc (select-keys use [:path :line :kind :name]) :of [name change])))
        uses (for [[use rows] (group-by #(dissoc % :of) found)
                   :let [of (map :of rows)]]
               (cond-> (assoc use :of (vec (distinct (map (fn [[_ {:keys [path name kind]}]] {:path path :name name :kind kind}) of))))
                 (some (comp gone? first) of) (assoc :gone? true)))]
    {:files (update-vals compared
                         (fn [{:keys [changes affected] :as file}]
                           (cond-> {:changes (mapv (fn [{:keys [before after was] :as change}]
                                                     (cond-> (assoc (select-keys change [:kind :name])
                                                                    :change (cond (nil? before) :added (nil? after) :removed :else :edited))
                                                       was (assoc :was was)))
                                                   (take max-rows changes))
                                    :affected (mapv #(select-keys % [:kind :name]) (take max-rows affected))}
                             (:unreadable? file) (assoc :unreadable? true))))
     :uses (vec (take max-rows (sort-by (juxt (comp not :gone?) :path #(or (:line %) 0) :name) uses)))
     :more? (or (some? (nth (seq names) max-names nil)) (some? (nth (seq uses) max-rows nil)))}))

;; What checks find in a change

(def ^:private longest-ms (* 120 1000))
(def ^:private max-findings 100)

(defonce ^{:private true :doc "The last ones by the files they are about, `[key found]`. One at a time, since that takes much memory."}
  found-in (atom []))

(defonce ^{:private true :doc "What `project` compares now, as `[before after]`."}
  compared (atom nil))

(defonce ^{:private true :doc "One for all, as it keeps the last two programs by what is in their files: most are compared with the same `main`."}
  project
  (delay (project/of-files {:files #(:files (second @compared))
                            :read #((:read (second @compared)) %)
                            :revision (fn [_] (first @compared))})))

(defn- code-of
  "Only the Clojure files of a version. Which checks there are is what `main` says,
   so nobody turns one off, or brings one that does not end, with what it is to find."
  [{:keys [files read]} main]
  (let [settings (get-in main [:files checks/settings-file])]
    {:files (cond-> (into {} (filter (comp clojure-file? key)) files)
              settings (assoc checks/settings-file settings))
     :read #(if (= checks/settings-file %) ((:read main) %) (read %))}))

(defn- find-new [before after]
  (let [end (+ (System/currentTimeMillis) longest-ms)
        limits {:cancel (reify clojure.lang.IDeref (deref [_] (< end (System/currentTimeMillis))))
                :most 60000000 :most-facts 5000000 :most-bytes 16000000}]
    (reset! compared [before after])
    (try
      (binding [checks/*limits* limits]
        (let [rows (project/check @project "main")
              {:keys [checks light? unread]} (meta rows)]
          (cond-> {:rows (mapv #(select-keys % [:check :path :line :code :from]) (take max-findings rows))
                   :about (into {} (map (fn [check] [check (get-in checks [check :about])])) (set (map :check rows)))}
            (< max-findings (count rows)) (assoc :more? true)
            light? (assoc :light? true)
            ;; What was not read there either is no news.
            (seq (remove :before? unread)) (assoc :unread (into [] (comp (remove :before?) (map #(select-keys % [:path :line])) (take max-findings)) unread)))))
      (catch clojure.lang.ExceptionInfo e
        (cond (:datahike/canceled (ex-data e)) {:refused :too-long}
              (= :too-much (:kind (ex-data e))) {:refused :too-much}
              (= :settings (:kind (ex-data e))) {:refused :settings :says (excerpt (ex-message e) 400)}
              :else (throw e)))
      (finally (reset! compared nil)))))

(defn findings
  "What checks find in the Clojure code of one version of files that they did not find
   in the one `before`, both `{:files {path id} :read f}`: `:rows` with the `:check`,
   `:path`, `:line` and `:code`, what each check is `:about`, and the places that are
   `:unread`. Or why there is no answer as `:refused`: the program is `:too-much`, the
   checks took `:too-long`, or the `:settings` in its lesart.edn are wrong. Test files count for :lint only."
  [[before after]]
  (let [[before after] [(code-of before before) (code-of after before)]
        key [(:files before) (:files after)]
        known (fn [] (some (fn [[k found]] (when (= key k) found)) @found-in))]
    (or (known)
        (when (= (:files before) (:files after)) {:rows [] :about {}})
        (locking found-in
          (or (known)
              (let [analysis (try (find-new before after)
                                  (catch InterruptedException e (throw e))
                                  (catch Exception _ {:refused :unavailable}))
                    lint (kondo/compare-versions before after)
                    found (cond-> analysis (or (:refused lint) (seq (:rows lint))) (assoc :lint lint))]
                ;; It can be done in time when there is less else to do.
                (when-not (some #{:too-long :unavailable} [(:refused analysis) (:refused lint)])
                  (swap! found-in #(vec (take 32 (cons [key found] %)))))
                found))))))
