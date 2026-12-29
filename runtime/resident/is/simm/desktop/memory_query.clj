(ns is.simm.desktop.memory-query
  "Room and published Memory databases as native Datahike query inputs. The interpreter
   retains identifiers only. Resolve the live Run on every source use."
  (:require [is.simm.desktop.office-api :as office-api]
            [is.simm.desktop.art :as art]
            [is.simm.desktop.kondo :as kondo]
            [datahike.api :as d]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.sandbox.ns.datahike :as sdh]
            [dvergr.sandbox.workspace :as workspace]
            [muschel.fs :as mfs]
            [is.simm.desktop.files :as files]
            [geschichte.repo :as repo]
            [is.simm.desktop.memory-fs :as fs]
            [is.simm.desktop.memory-tools :as tools]
            [is.simm.memory-query :as memory-query]
            [is.simm.room-query :as room-query]
            [is.simm.schema.managed :as managed]
            [org.replikativ.spindel.core :as sp]
            [sci.core :as sci]))

(defn- snapshot-at [db commit]
  (let [snapshot (if (= commit (d/commit-id db)) db (d/commit-as-db db commit))]
    (when-not (and commit snapshot (= commit (d/commit-id snapshot)))
      (throw (ex-info "Snapshot unavailable" {:reason :stale})))
    snapshot))

(defn published [conn op {:keys [memory grant commit]}]
  (let [db (locking conn @conn)
        current (d/commit-id db)]
    (case op
      :query-view (snapshot-at db commit)
      :query-description
      (let [snapshot (atom db)
            head (files/head snapshot)
            ;; Publication writes the cut in its final transaction. For a
            ;; later auxiliary transaction or interrupted stage, verify the
            ;; worktree before handing out a whole-database source.
            cut (first (d/datoms db :avet :kg/cut head))
            _ (when-not (or (and cut (= (:tx cut) (:max-tx db)))
                            (:clean? (repo/status snapshot)))
                (throw (ex-info "Unpublished workspace" {:reason :stale})))
            {:keys [ids schema] :as definition} (managed/read-definition snapshot head)]
        (when-not current
          (throw (ex-info "Snapshot unavailable" {:reason :stale})))
        {:memory memory :revision head :commit current :grant grant
         :fields (if definition (:bindings (managed/compile-definition definition)) {})
         :types (select-keys ids (:objects schema))}))))

(defn- current-run []
  (when-let [world (sp/current-world)] (fs/run-of world)))

(defn- resolve! [run op input]
  (when-not (and run (= run (current-run)))
    (throw (ex-info "Open database sources in the current Run" {:reason :denied})))
  (try
    (tools/read-run run op input)
    (catch Exception e
      (if (= :stale (:reason (ex-data e)))
        (throw (ex-info "Snapshot unavailable. Reopen the source." {:reason :stale}))
        (throw (ex-info "Database unavailable to this Run" {:reason :denied}))))))

(defn- with-sources
  "Call f with trusted Memory IDs added to require's search path in order, after private code. Use :reload after edits."
  [ids f]
  (when-not (and (vector? ids) (seq ids) (every? string? ids) (fn? f))
    (throw (ex-info "Expected a vector of Memory IDs and a zero-argument function" {:reason :invalid})))
  ;; Resolve in the calling world, including a helper's fork. Keep SystemFS
  ;; for every lookup so its usual live read check also covers dependencies.
  (let [world (sp/current-world)
        run (current-run)
        mounted (when run (mounts/mounts world (select-keys run [:room-id])))
        roots (mapv (fn [id]
                      (let [source (get mounted (str "/memories/" id))]
                        (when-not (and source (mfs/stat source "/"))
                          (throw (ex-info "Memory unavailable to this Run" {:reason :denied})))
                        {:world world :id id :root "/" :fs source}))
                    ids)]
    (binding [workspace/*workspace-roots* roots]
      (f))))

(defn- open-source
  "Open a read-only snapshot of a published Memory for this Run."
  [memory]
  (when-not (string? memory) (throw (ex-info "Expected a Memory ID" {:reason :invalid})))
  (let [run (current-run)
        info (resolve! run :query-description {:memory memory})
        selector (select-keys info [:memory :commit :grant])]
    (assoc (sdh/seal (select-keys info [:revision :fields :types]))
           :db (sdh/query-source #(resolve! run :query-view selector)))))

(defn- ask [question]
  (fn [memory name]
    (when-not (and (string? memory) (string? name)) (throw (ex-info "Expected a Memory ID and a name" {:reason :invalid})))
    (resolve! (current-run) :code {:memory memory :name name :question question})))

(defn- large-bytes
  "Read all or a range of a large file at a published revision."
  ([memory revision path] (large-bytes memory revision path 0 nil))
  ([memory revision path offset length]
   (when-not (and (every? string? [memory revision path]) (int? offset) (or (nil? length) (int? length)))
     (throw (ex-info "Expected Memory ID, revision, path and optional byte offset and length" {:reason :invalid})))
   (try
     (tools/read-run (or (current-run) (throw (ex-info "No Run" {:reason :denied})))
                     :large-bytes {:memory memory :revision revision :path path :offset offset :length length})
     (catch Exception e
       (throw (case (:reason (ex-data e))
                :limit (ex-info "Read at most 128 MiB at once. Supply offset and length." {:reason :limit})
                :invalid (ex-info "Invalid file path or byte range" {:reason :invalid})
                (ex-info "Large file unavailable to this Run" {:reason :denied})))))))

(defn- room-db []
  ;; Keep only the Run identity and commit in the forkable interpreter.
  ;; The host selects the control room again on every use.
  (let [run (current-run)
        commit (d/commit-id (resolve! run :room-db {}))]
    (when-not commit (throw (ex-info "Room snapshot unavailable" {:reason :stale})))
    (sdh/query-source #(snapshot-at (resolve! run :room-db {}) commit))))

(defn- exposed [v]
  ;; Dvergr uses the function metadata for sandbox/doc and sandbox/namespaces.
  (with-meta @v (select-keys (meta v) [:arglists :doc])))

(defn- query [question]
  (with-meta (ask question) {:arglists '([memory name])}))

(defn inject! [ctx _]
  (sci/merge-opts ctx {:namespaces {'simmis.memory {'open (exposed #'open-source)
                                                    'with-sources (exposed #'with-sources)
                                                    'large-bytes (exposed #'large-bytes)
                                                    'lint (exposed #'kondo/lint)
                                                    'definitions (query "definitions")
                                                    'uses (query "uses")
                                                    'impact (query "impact")
                                                    'history (query "history")}
                                    'simmis.office (update-vals office-api/functions exposed)
                                    'simmis.art (update-vals art/functions exposed)
                                    'is.simm.memory-query {'rules memory-query/rules}
                                    'is.simm.room-query {'rules room-query/rules
                                                         'db room-db}}}))

(defn guidance [catalog]
  (when-let [memory (some-> catalog :memories first :id)]
    (str " In clojure_eval use (require '[simmis.memory :as mem] '[datahike.api :as d])."
         " For signatures use (sandbox/doc 'simmis.memory), (sandbox/doc 'simmis.office) or (sandbox/doc 'simmis.art). Prefer d/q for structured reads. Define functions, never retain handles in vars, closures or signals."
         " On each authorized event or Run open each Memory once and reuse its fixed snapshot for related queries."
         " Example: (defn pages [id] (let [db (:db (mem/open id))] (d/q {:query '[:find ?path :where [_ :kg/page ?path]] :limit 10 :args [db]}))) (pages " (pr-str memory) ")."
         " For a Git LFS pointer use (mem/large-bytes id (:revision (mem/open id)) path offset length) with a Memory-relative path. Omit both numbers for the whole file up to 128 MiB. Use babashka.fs/write-bytes under /scratch/ and return a summary."
         " mem/open is not a subscription. In Spindel react to supplied events, don't poll. Carry IDs and derived data between events."
         " Use d/schema and d/commit-id on :db. :revision identifies published files, :fields maps logical fields to attributes, :types maps roles to UUIDs."
         " Join independent snapshots via :in $a $b with [$a ...] and [$b ...]. Use stable IDs or IRIs, never cross-DB entity numbers."
         " For full-text joins (require '[dvergr.search.secondary :as ft]) then pass (ft/search db :finder/fulltext text) to d/q as :in $ [[?e ?score]]. Ranked candidates are limited before joining."
         " (require '[is.simm.memory-query :as wiki]) and use :in $ % with db wiki/rules. Pass :fields as ?fields for (property ?row ?fields :party/name ?name) or (claim-evidence ?claim ?fields ?source ?locator ?revision). Inspect wiki/rules for page, outline and link joins. bound-target matches stored UUID links only."
         " Before changing something others may rely on, ask what breaks: (mem/impact id \"app.model.Task.run\") lists what uses it with :distance 1, what uses that with 2, and so on. Also (mem/uses id name), (mem/definitions id name) and (mem/history id name). Names are \"namespace/name\" in Clojure, \"doc/guide.md#use\" for a section, \"budget.xlsx#Costs!B3\" for a cell, or a path. Cite the :revision or :citation of the answer. No uses found is a hint and no proof."
         " That is about main."
         " For project code, follow existing conventions or use SPEC.md and test/. Keep a short spec of behavior and edge cases. Link important rules to clojure.test tests. Cover changes, errors and regressions. For trusted project code use (mem/with-sources [id] #(require '[shop.core :as shop] :reload)) before calling shop functions. Reload changed dependencies first. For tests run (clojure.test/run-tests 'example-test) with the actual namespace. Check :test, :pass, :fail and :error. Report what ran and any gaps."
         " Use (mem/lint {\"src/shop.clj\" (slurp \"src/shop.clj\")}) to lint trusted and untrusted source without evaluating it. Include related files in the map for cross-file checks."
         " Code that you change yourself is in your files, where `code` reads it: (require '[code]) (code/affected {:tests? true}) lists the tests to run for what you changed, and (code/check) problems that your changes to Clojure code brought. Do both before you finish, (sandbox/doc 'code) has the rest."
         " To join code with documents and history use wiki/rules in d/q: (defined ?name ?path ?form), (used ?name ?path ?form) and (changed ?name ?commit), with :code.form/text and :code.form/kind of a form and :geschichte.commit/author, /message and /time of a commit. Cells and sections are forms, too."
         " (require '[simmis.office :as office] '[babashka.fs :as fs]). Use fs/read-all-bytes on the mounted path, then (office/edit bytes [{:sheet \"Budget\" :cell \"B1\" :number 0.21}]) to change XLSX cells or (office/replace-text bytes old new) for one exact DOCX text run. Save returned bytes with fs/write-bytes to the same path for review. Never print bytes. The edits are done in order, all or none. Each names a :sheet and one change. Cells: :cell \"B2\" or a range \"D2:D20\" with :number, :text, :logical, :formula \"=B2*C2\" (relative references follow in a range) or :clear true, and/or :style {:bold true :italic true :underline true :size 14 :ink \"#1f4e79\" :fill \"#dbe6fd\" :align \"center\" :valign \"top\" :wrap true :format \"0.0%\" :top true :bottom true :left true :right true}, where false or \"\" takes it away. Rows and columns: :insert \"3:4\" or \"B:C\", :delete \"3:3\", :size \"A:A\" with :pixels 180 (0 hides). Others: :merge \"A1:C1\", :unmerge, :freeze \"A2\" (what is above and left of the cell stays in view), :filter \"A1:D20\" with :column \"B\" and :values [\"Open\"], :unfilter true, :sort \"A2:D20\" with :by \"B\" and :descending true, :chart \"column\" (or bar, line, area, pie, scatter) with :data \"A1:B7\", :title and :at \"F2\", :remove-chart 0. Sheets: :add true, :rename \"Plan\", :remove true, :position 0. Formulas, charts and names follow inserted, deleted and renamed parts, and results are recalculated. Start a new workbook with (office/create [\"Budget\"]) and edit it. Make new sheets easy to read: bold headings, number formats such as \"#,##0.00\" or \"0%\", and columns wide enough for their text. (office/grid bytes) describes a workbook with its cells, formats, charts and rules. For repeated scenarios open an immutable (office/workbook bytes) once as wb. Use (office/analyze wb {:ranges [\"Budget!B1:B5\"] :inputs {\"Budget!B1\" 0.21}}) for Rechentafel calculations, input references, dependents and what-if changes without saving. Omit :inputs for current values. Limit 256 cells. Check errors before relying on results."
         " When numbers of a plan are guesses, (office/simulate bytes {:uncertain [{:sheet \"Assumptions\" :cell \"B1\" :low 1 :high 3}] :results [{:sheet \"Plan\" :cell \"B11\"}]}) recalculates the workbook 5000 times and gives for each result :tenth :middle :ninetieth :below-zero and :depends-on. Uncertain cells hold typed numbers, not formulas, and the plan's value counts as most likely. Say where each range comes from and mark your own guesses as such. (office/with-simulation bytes options) returns the file with the ranges and results in the sheet Simulation."
         " For XLSX DOCX PPTX ODT ODP ODS use (office/inspect path bytes offset) to page 100 entries and list package parts. For documents and slides inspect (take 10 (office/runs bytes)), then (office/correct bytes selected-run new-text). For tables, formulas or structural edits use (office/xml bytes part-name) and (office/with-xml bytes part-name updated-tree), retaining tags, namespace attributes and relationships. Inspect the edited bytes before writing. Only XLSX supports analyze. ODS numeric edits must update attributes as well as display text."
         " Files from Windows: (office/macros bytes) gives the macros of XLSM, DOCM, PPTM, XLS, DOC and PPT as [{:name :text}]. Nothing here runs them. (office/text bytes) gives {:text :encoding} of text that is not UTF-8, such as older VBS, BAT, PS1 and CSV files, or nil. Windows-1252 is a guess."
         " Edits that nobody accepted yet are files only.")))
