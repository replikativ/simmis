(ns is.simm.simulation.adoption
  "Opt-in host operations under the merger's quiescence fence. Store settlement,
   evidence publication and working-context activation are separate steps."
  (:require [dvergr.agent.room-context :as rc]
            [dvergr.discourse :as d]
            [is.simm.simulation.history :as history]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.interpreters :as interpreters]
            [dvergr.sandbox.workspace :as workspace]
            [org.replikativ.spindel.core :as sp]
            [yggdrasil.convergent :as convergent]
            [yggdrasil.convergent.gset :as gset]))

(defn- check [ok error]
  (when-not ok (throw (ex-info (name error) {:type error}))))

;; Only immutable evidence IDs have grow-only semantics. Each handle must
;; be projected into the target world, even under sp/with-world.
(defn evidence [room scope]
  (check (uuid? scope) ::invalid-scope)
  {:scope scope :signal (sp/signal (:ctx room) (gset/gset (str scope)))})

(defn- local [room evidence]
  (sp/in-world (:ctx room) (:signal evidence)))

(defn observe! [room evidence id]
  (check (uuid? id) ::invalid-evidence)
  (swap! (local room evidence) gset/conj id)
  id)

(defn export-evidence [room evidence]
  {:type :evidence/gset-v1 :scope (:scope evidence)
   :ids (set (gset/elements @(local room evidence)))})

(defn validate-peer [evidence {:keys [type scope ids]}]
  (check (and (= :evidence/gset-v1 type) (= scope (:scope evidence))
              (set? ids) (every? uuid? ids)) ::incompatible-evidence))

(defn join-evidence!
  "Publish reviewed IDs. Rebuild a value from portable data so the candidate
   may already be closed. Repeating this operation has the same set result."
  [room evidence {:keys [scope ids] :as peer}]
  (validate-peer evidence peer)
  (let [peer (reduce gset/conj (gset/gset (str scope)) ids)]
    (swap! (local room evidence) convergent/join peer)
    (export-evidence room evidence)))

(defn sources
  "Export workspace sources in host-selected dependency order."
  [room libraries]
  (check (and (vector? libraries) (= libraries (vec (distinct libraries)))) ::invalid-libraries)
  (sp/with-world (:ctx room)
    (mapv (fn [lib]
            (check (and (simple-symbol? lib) (re-matches #"[A-Za-z_][A-Za-z0-9_.-]*" (str lib)))
                   ::invalid-library)
            (let [source (:source (workspace/load-fn {:namespace lib}))]
              (check (string? source) ::missing-source)
              [lib source]))
          libraries)))

(defn activate!
  "Run only after confirmed settlement and host approval. The caller fences
   edits and execution throughout, and supplies current context options.
   A load failure may leave partial definitions. Keep admission closed."
  [room agent-id opts mode reviewed-sources]
  (check (and (#{:reload :reset} mode) (vector? reviewed-sources)
              (or (= :reset mode) (seq reviewed-sources))) ::invalid-policy)
  (let [libs (mapv first reviewed-sources)]
    (check (= reviewed-sources (sources room libs)) ::source-drift)
    (when (= mode :reset) (rc/drop-ctx! room agent-id))
    (let [context (if (= mode :reset)
                    (rc/ensure-ctx! room agent-id opts)
                    (rc/lookup (:id room) agent-id))
          interpreter (when context (interpreters/own (:sci-component context) (:ctx room)))]
      (check interpreter ::missing-context)
      (doseq [lib libs]
        (let [result (sandbox/eval-code interpreter (str "(require '" lib " :reload)")
                                        :execution-context (:ctx room) :timeout-ms 30000)]
          (when-not (:success result)
            (throw (ex-info "Activation incomplete, keep the room fenced"
                            {:type ::incomplete :mode mode :library lib :error (:error result)})))))
      {:mode mode :agent agent-id :libraries libs :status :loaded})))

(defn approved-cut
  "Resolve a recorded decision against a native fork. The host
   remains responsible for current authorization and the pre-merge check."
  [archive parent child decision-id]
  (let [{:keys [events nodes]} (history/graph archive)
        decision (some #(when (= decision-id (:id %)) %) events)
        {:keys [cut token op]} decision
        proposal (some #(when (= cut (:id %)) %) nodes)]
    (check (and (= :approve op)
                (:retained? proposal) (= token (:token proposal))
                (:fork proposal) (= (:fork proposal) (:fork/id (d/fork-descriptor child)))
                (= (:room proposal) (:id child)) (= (:parent proposal) (:id parent)))
           ::unconfirmed)
    [proposal decision]))

(defn approved-merge [archive parent child decision-id]
  (check (= {:op :merged :parent (:id parent)} (d/settlement child)) ::unconfirmed)
  (second (approved-cut archive parent child decision-id)))

(defn finish!
  "Single-agent host recipe after a confirmed native merge. The caller
   supplies a currently authorized decision ID and holds the fence. Record
   the result on the new parent cut. Never retry activation blindly."
  [archive parent child evidence decision-id opts]
  (let [{:keys [cut target mode]} (approved-merge archive parent child decision-id)]
    (check (and (keyword? target) (#{:reset :reload} mode)) ::unconfirmed)
    (let [{:keys [sources] peer :evidence} (history/read-cut archive cut)]
      (validate-peer evidence peer)
      (let [activation (activate! parent target opts mode sources)]
        {:activation activation :decision decision-id
         :evidence (join-evidence! parent evidence peer)}))))
