(ns is.simm.desktop.memory-query
  "Room and published Memory databases as native Datahike query inputs. The interpreter
   retains identifiers only. Resolve the live Run on every source use."
  (:require [is.simm.desktop.office :as office]
            [is.simm.desktop.package :as package]
            [is.simm.desktop.sheet :as sheet]
            [datahike.api :as d]
            [dvergr.sandbox.ns.datahike :as sdh]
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

(defn- open-source [memory]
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

(defn- room-db []
  ;; Keep only the Run identity and commit in the forkable interpreter.
  ;; The host selects the control room again on every use.
  (let [run (current-run)
        commit (d/commit-id (resolve! run :room-db {}))]
    (when-not commit (throw (ex-info "Room snapshot unavailable" {:reason :stale})))
    (sdh/query-source #(snapshot-at (resolve! run :room-db {}) commit))))

(defn inject! [ctx _]
  (sci/merge-opts ctx {:namespaces {'simmis.memory {'open open-source
                                                    'definitions (ask "definitions")
                                                    'uses (ask "uses")
                                                    'impact (ask "impact")
                                                    'history (ask "history")}
                                    'simmis.office {'workbook sheet/workbook
                                                    'analyze sheet/analyze
                                                    'inspect office/inspect
                                                    'runs package/runs
                                                    'correct package/correct
                                                    'xml package/xml
                                                    'with-xml package/with-xml
                                                    'set-number office/set-number
                                                    'replace-text office/replace-text}
                                    'is.simm.memory-query {'rules memory-query/rules}
                                    'is.simm.room-query {'rules room-query/rules
                                                         'db room-db}}}))

(defn guidance [catalog]
  (when-let [memory (some-> catalog :memories first :id)]
    (str " In clojure_eval use (require '[simmis.memory :as mem] '[datahike.api :as d])."
         " Prefer d/q for structured reads. Define functions, never retain handles in vars, closures or signals."
         " On each authorized event or Run open each Memory once and reuse its fixed snapshot for related queries."
         " Example: (defn pages [id] (let [db (:db (mem/open id))] (d/q {:query '[:find ?path :where [_ :kg/page ?path]] :limit 10 :args [db]}))) (pages " (pr-str memory) ")."
         " mem/open is not a subscription. In Spindel react to supplied events, don't poll. Carry IDs and derived data between events."
         " Use d/schema and d/commit-id on :db. :revision identifies published files, :fields maps logical fields to attributes, :types maps roles to UUIDs."
         " Join independent snapshots via :in $a $b with [$a ...] and [$b ...]. Use stable IDs or IRIs, never cross-DB entity numbers."
         " For full-text joins (require '[dvergr.search.secondary :as ft]) then pass (ft/search db :finder/fulltext text) to d/q as :in $ [[?e ?score]]. Ranked candidates are limited before joining."
         " (require '[is.simm.memory-query :as wiki]) and use :in $ % with db wiki/rules. Pass :fields as ?fields for (property ?row ?fields :party/name ?name) or (claim-evidence ?claim ?fields ?source ?locator ?revision). Inspect wiki/rules for page, outline and link joins. bound-target matches stored UUID links only."
         " Before changing something others may rely on, ask what breaks: (mem/impact id \"app.model.Task.run\") lists what uses it with :distance 1, what uses that with 2, and so on. Also (mem/uses id name), (mem/definitions id name) and (mem/history id name). Names are \"namespace/name\" in Clojure, \"doc/guide.md#use\" for a section, \"budget.xlsx#Costs!B3\" for a cell, or a path. Cite the :revision or :citation of the answer. No uses found is a hint and no proof."
         " To join code with documents and history use wiki/rules in d/q: (defined ?name ?path ?form), (used ?name ?path ?form) and (changed ?name ?commit), with :code.form/text and :code.form/kind of a form and :geschichte.commit/author, /message and /time of a commit. Cells and sections are forms, too."
         " (require '[simmis.office :as office] '[babashka.fs :as fs]). Use fs/read-all-bytes on the mounted path, then (office/set-number bytes \"Budget\" \"B1\" 0.21) for an existing numeric XLSX cell or (office/replace-text bytes old new) for one exact DOCX text run. Save returned bytes with fs/write-bytes to the same path for review. Never print bytes. For repeated scenarios open an immutable (office/workbook bytes) once as wb. Use (office/analyze wb {:ranges [\"Budget!B1:B5\"] :inputs {\"Budget!B1\" 0.21}}) for Rechentafel calculations, input references, dependents and what-if changes without saving. Omit :inputs for current values. Limit 256 cells. Check errors before relying on results."
         " For XLSX DOCX PPTX ODT ODP ODS use (office/inspect path bytes offset) to page 100 entries and list package parts. For documents and slides inspect (take 10 (office/runs bytes)), then (office/correct bytes selected-run new-text). For tables, formulas or structural edits use (office/xml bytes part-name) and (office/with-xml bytes part-name updated-tree), retaining tags, namespace attributes and relationships. Inspect the edited bytes before writing. Only XLSX supports analyze. ODS numeric edits must update attributes as well as display text."
         " Unadopted edits are files only.")))
