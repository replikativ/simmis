(ns is.simm.desktop.arrange
  "Delete, move and bring back whole files. One command publishes one
   revision, so each can be undone, and nothing leaves the history."
  (:require [clojure.string :as str]
            [geschichte.repo :as repo]
            [is.simm.desktop.collections :as coll]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.large :as large]
            [is.simm.desktop.meaning :as meaning]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.schema.managed :as managed]
            [lesart.markdown.syntax :as md]))

(def ^:private max-files 500)

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason})))
  ok)

(defn- entries [snapshot revision]
  (if (= revision "empty") {} (hidden/tree-at snapshot (parse-uuid revision))))

(defn- content
  "The text of a file, or its bytes when they are none, whatever its name."
  [snapshot revision path]
  (or (files/source snapshot path revision)
      (hidden/read-at snapshot (parse-uuid revision) path)))

(defn- below
  "A file itself, or every file in a folder."
  [paths path]
  (check (and (string? path) (not (str/blank? path))) :invalid)
  (if (paths path)
    [path]
    (seq (check (seq (filter #(str/starts-with? % (str path "/")) (sort paths))) :missing))))

(defn- movable!
  "Records are named by their identity and cannot be called something else."
  [path]
  (check (not (managed/reserved? path)) :managed))

(defn- delete [snapshot basis paths]
  (let [tree (entries snapshot basis)
        gone (into #{} (mapcat #(below (set (keys tree)) %)) paths)]
    (check (<= 1 (count gone) max-files) :limit)
    (doseq [path gone] (check (not (coll/managed? path)) :managed))
    [(zipmap gone (repeat nil))]))

(defn- repair
  "Point the links of one page at files that moved, and keep the relative
   links of a page that moved itself."
  [db tree moves path text]
  (let [doc (md/parse text)
        at (get moves path path)
        edits (for [{:keys [from to] :as ref} (md/link-references doc)
                    :let [{:keys [href target]} (kg/local-link path ref)
                          target (some-> target str/trim)
                          found (when-not (str/blank? target)
                                  (or (kg/page-for db (cond-> {:kg/file path :kg/target target} href (assoc :kg/href href)))
                                      (when (contains? tree target) target)))
                          next-target (get moves found found)]
                    :when (and target (not (str/blank? target)))
                    edit (if href
                           (let [url (first (str/split href #"#" 2))
                                 start (- to (count href) 1)
                                 wanted (kg/relative-url at (or next-target target))]
                             (when (or (not= found next-target)
                                       (and (not= at path)
                                            (not= wanted (kg/relative-url path (or found target)))))
                               ;; Definitions and titles need a separate
                               ;; editing contract. Refuse a partial repair.
                               (check (and (#{:Link :Image} (:syntax ref))
                                           (str/ends-with? (subs text from to) (str "](" href ")"))) :links)
                               [{:from start :to (+ start (count url)) :text wanted}]))
                           (when (and (not= found next-target)
                                      ;; A short name still finds a page that keeps it.
                                      (or (= target found) (= target (str/replace found #"\.md$" ""))
                                          (not= (kg/basename found) (kg/basename next-target))))
                             (let [start (+ from (if (= :embed (:kind ref)) 3 2))
                                   end (+ start (count (:target ref)))]
                               (check (= (:target ref) (subs text start end)) :links)
                               [{:from start :to end :text next-target}])))]
                edit)]
    (if (seq edits) (:source (md/patch text (:revision doc) (vec edits))) text)))

(defn- rename-files
  "The text of a typed page, with files that moved under their new paths."
  [definition moves path text]
  (if-let [[id {:keys [values] :as record}] (managed/page-record definition path text)]
    (let [files (into #{} (comp (filter #(= :File (:codom %))) (map (comp (:ids definition) :name)))
                      (get-in definition [:schema :attrs]))
          next-values (into {} (for [[k v] values]
                                 [k (cond (not (files k)) v (vector? v) (mapv #(get moves % %) v) :else (get moves v v))]))]
      (if (= values next-values) text
          (managed/page-text definition path text id (assoc record :values next-values))))
    text))

(defn- move [snapshot basis pairs]
  (let [tree (entries snapshot basis)
        paths (set (keys tree))
        moves (into {} (for [{:keys [path destination]} pairs
                             :let [_ (check (and (string? destination) (not (str/blank? destination))) :invalid)
                                   found (below paths path)]
                             file found]
                         [file (str destination (subs file (count path)))]))
        db @snapshot]
    (check (<= 1 (count moves) max-files) :limit)
    (check (apply distinct? (vals moves)) :conflict)
    (doseq [[from to] moves]
      (run! movable! [from to])
      (check (and (not= from to) (not (paths to))) :conflict)
      (check (= (files/binary? from) (files/binary? to)) :invalid)
      (check (= (kg/markdown? from) (kg/markdown? to)) :invalid)
      (when (kg/markdown? to) (check (not (re-find #"[#|\[\]\\\r\n]" to)) :invalid))
      (when (kg/markdown? from) (kg/check-move! db from to)))
    (let [definition (managed/read-definition snapshot basis)
          linking (into #{} (mapcat #(concat (map :kg/file (kg/inbound db % nil)) (kg/mentions db %))) (keys moves))
          naming (when definition
                   (for [[id _ file] (managed/file-references db (managed/compile-definition definition)) :when (moves file)]
                     (managed/path-of db id)))
          touched (-> linking (into naming) (into (filter kg/markdown?) (keys moves)))
          texts (into {} (for [path touched
                               :let [text (files/source snapshot path basis)
                                     repaired (some->> text (repair db tree moves path) (rename-files definition moves path))]
                               :when (and text (or (moves path) (not= text repaired)))]
                           [path repaired]))]
      [(merge (zipmap (keys moves) (repeat nil))
              (into {} (for [[from to] moves] [to (or (texts from) (content snapshot basis from))]))
              (into {} (remove (comp moves key)) texts))])))

(defn- set-to
  "Give these paths the content they had at one revision."
  [snapshot revision paths]
  (let [was (entries snapshot revision)]
    (check (<= 1 (count paths) max-files) :limit)
    ;; The row of a record follows from its file, whichever version that is.
    (doseq [path paths] (check (or (managed/record-id path) (not (coll/managed? path))) :managed))
    [(into {} (for [path paths] [path (when (was path) (content snapshot revision path))]))]))

(defn- restore [snapshot basis revision path]
  (check (get (entries snapshot (files/revision! snapshot revision)) path) :missing)
  (check (not= (:content (get (entries snapshot basis) path))
               (:content (get (entries snapshot revision) path))) :unchanged)
  (set-to snapshot revision [path]))

(defn- undo
  "Take back everything one revision changed, unless someone changed it since."
  [snapshot basis revision]
  (let [parents (:geschichte.commit/parents (repo/commit-by-id snapshot (parse-uuid (files/revision! snapshot revision))))
        _ (check (<= (count parents) 1) :invalid)
        parent (or (some-> (first parents) :geschichte.commit/id str) "empty")
        [before after now] (map #(entries snapshot %) [parent revision basis])
        differ (fn [a b] (into #{} (filter #(not= (:content (a %)) (:content (b %)))) (concat (keys a) (keys b))))
        ;; The lines for large files follow from the files.
        attributes #(files/source snapshot large/attributes-path %)
        paths (let [all (differ before after)]
                (cond-> all (and (next all) (all large/attributes-path) (after large/attributes-path)
                                 (large/only-lines-differ? (attributes parent) (attributes revision)))
                  (disj large/attributes-path)))]
    (check (not-any? (differ after now) paths) :changed-since)
    (set-to snapshot parent paths)))

(defn- hide
  "Delete `paths`, as far as they are still there, and hide all their versions."
  [conn snapshot basis paths actor copies]
  (let [now (set (keys (entries snapshot basis)))
        within? (fn [path] (some #(or (= path %) (str/starts-with? path (str % "/"))) paths))
        present (vec (sort (filter within? now)))
        [changes] (when (seq present) (delete snapshot basis present))]
    (check (<= 1 (count paths) max-files) :limit)
    ;; A folder also had files that are gone by now.
    (let [plan (hidden/plan conn paths actor)]
      (check (<= (count (into #{} (comp (map :hidden/path) (filter within?)) (:facts plan))) max-files) :limit)
      (check (not-any? #(and (within? %) (coll/managed? %)) (map :hidden/path (:facts plan))) :managed)
      (reset! copies (:copies plan))
      [changes (:facts plan)])))

(defn- show [snapshot paths]
  [{} (concat (hidden/show-facts @snapshot paths) (hidden/recall-tx @snapshot))])

(defn- publish! [conn actor {:keys [kind basis files revision path] :as cmd} copies]
  (files/publish-batch!
   conn actor cmd
   (fn [snapshot]
     (case kind
       "delete" (delete snapshot basis (map :path files))
       "move" (move snapshot basis files)
       "restore" (restore snapshot basis revision path)
       "hide" (hide conn snapshot basis (map :path files) actor copies)
       "show" (show snapshot (map :path files))
       "undo" (undo snapshot (files/head snapshot) revision)))
   :message
   (case kind
     "delete" (str "Delete " (str/join ", " (take 5 (map :path files))))
     "move" (str "Move " (str/join ", " (take 5 (map #(str (:path %) " to " (:destination %)) files))))
     "restore" (str "Restore " path " from " (subs revision 0 (min 7 (count revision))))
     "hide" "Delete and hide files"
     "show" "Show hidden files"
     "undo" (str "Undo " (subs revision 0 (min 7 (count revision)))))
   ;; Undo compares every file itself, so other changes need not matter.
   :onto (when (= kind "undo") (files/head conn))))

(defn write!
  "`copies` in the receipt of \"hide\" are files with the same content that stay."
  [conn actor {:keys [kind revision] :as cmd}]
  (locking conn
    ;; Files of a commit that came from Git are there once somebody asks for them.
    (when (#{"undo" "restore"} kind)
      (let [{:geschichte.commit/keys [parents]} (repo/load-commit! conn (parse-uuid (files/revision! conn revision)))]
        (run! #(repo/load-commit! conn (:geschichte.commit/id %)) parents)))
    (let [copies (atom nil)
          result (publish! conn actor cmd copies)]
      (case kind
        "hide" (hidden/forget-text! conn)
        "show" (meaning/index! conn)
        nil)
      (cond-> result (seq @copies) (assoc-in [:receipt :copies] @copies)))))
