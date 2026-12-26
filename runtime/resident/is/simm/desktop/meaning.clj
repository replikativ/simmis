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
            [geschichte.content :as content]
            [geschichte.repo :as repo]
            [is.simm.desktop.hidden :as hidden]
            [hasch.core :as hasch]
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

(defn index!
  "Bring the index of main up to date, and return the readers it is made with.
   Reads nothing again unless something is missing."
  [conn]
  (let [{:geschichte.commit/keys [id]} (repo/head-commit conn)
        readers (readers (if id (repo/source-view conn id) {:tree {}}))]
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
