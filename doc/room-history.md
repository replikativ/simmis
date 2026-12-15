# Reviewing a room experiment

See the [declarative schema](room-schema.md) for multi-agent adoption and recovery.

The [engine-v2 history API](../runtime/src/is/simm/simulation/history.clj) is an opt-in archive for small experiments. It is separate from both the older workbench proposal listener and the candidate's own stores. This lets an owner close the live fork and still inspect a rejected experiment. The archive holds copies of the declared data. Its store IDs alone do not pin Geschichte or Datahike history.

## What a review means

A **cut** identifies one observation of a room at a specific point. Its header records the room, native fork ID where available, storage references, native storage token, export keys and predecessor links. Its token binds that header to the exact archived EDN. Two captures have different identities even if their contents agree. The host owns capture, attribution, visibility, retention policy and serialization with live changes. Use a dedicated trusted archive per visibility boundary.

1. Install the schema once with `history/install!` on a host-owned Datahike connection. Keep it outside the systems registered in the fork.
2. Pause writers, export the declared components, capture the base, then fork with Dvergr's `:isolation :ctx`. Keep this boundary quiescent through fork creation. A default conversational fork shares state.
3. Capture each candidate before settlement. Use the exact base cut ID for `:fork`, then the previous cut ID for `:revision`. The archive checks room IDs and revision fork identity. The host must attest to the chosen base, workflow and resampling provenance.
4. Review `changes`, the live Dvergr diff and unresolved obligations. Call `record!` for each assessment. A rejection alone leaves both the archive and live fork untouched. A zero-offspring decision is local to one population and round. It says nothing about general correctness.
5. For adoption, check the current parent, permissions, child storage and fresh export under a fence. `assert-current!` compares the child against its archive. Keep native merge guards and recovery. Record `:merged-from` on a new parent revision only after confirmed settlement. Decide separately how to install a reviewed program and rehydrate declared state.
6. Close each live fork through its owner. Release archived bodies only under a separate retention policy. Release retracts the current payload and records a durable event together. Headers, comments, links and independent descendant bodies survive. History, backups and storage GC have their own lifecycles.

~~~clojure
(require '[is.simm.simulation.history :as history])

;; archive is installed. base is a prior cut. export-room is supplied by the host.
(def proposal (history/capture! archive child {:fork (:id base)}
                                (export-room child)))
(history/record! archive proposal :reject
                 {:kind :agent :actor :reviewer :reason "Boundary case failed"})
(history/changes archive (:id base) (:id proposal))
(history/ancestry (history/graph archive) (:id proposal))
~~~

The graph has chronological nodes, forward edges and attributed events. Use the full graph to see siblings, including retained losers. Filter ancestry to structural relations `#{:fork :revision :merged-from}` or particle genealogy `#{:resampled-from}`. The `:within` relation captures nesting independently. Use the same graph value when rendering multiple views. This prototype scans the archive and stores small EDN bodies inline. Keep confidential content out of diagnostic logs and review metadata. Datahike may log failed transaction arguments.

## Recovery boundary

The [tests](../runtime/test/is/simm/simulation/history_test.clj) copy a working SCI interpreter at fork time. The portable example exports one Geschichte file, a set of Datahike facts and an SCI threshold. A fresh interpreter can evaluate the known fixture with those bindings. Treat archived source as data until independently approved. Live heaps, closures, foreign resources, running tasks, permissions, uncommitted files outside the export and arbitrary continuations have no automatic restoration here. See the [savepoint contract](savepoint-contract.md).

Run from `runtime` with JDK 22 and Clojure CLI. Use fresh scratch space for both JVMs.

~~~bash
set -eu
root=$(mktemp -d)
export DVERGR_HOME="$root/home"
clojure -M:test -m is.simm.simulation.history-test write "$root/archive"
clojure -M:test -m is.simm.simulation.history-test reopen "$root/archive"
~~~

The two phases exercise nested rejection and recovery. Run the namespace as a normal Clojure test suite for Foerster resampling and native store adoption as well. Expected refusals include unknown ancestry, a stale token and duplicate release.

## Merger choices for a working interpreter

The [adoption adapter](../runtime/src/is/simm/simulation/adoption.clj) implements one opt-in recipe for a quiescent agent, a Geschichte workspace and an evidence signal. The merger chooses the agent and mode in the approval. A native store merge on its own leaves the parent's REPL running with its existing definitions.

- Choose `:reload` to run SCI `require` with `:reload` for the ordered list of approved workspace namespaces in the parent. Scratch definitions survive. Saved functions, removed vars and closures can still refer to older code.
- Choose `:reset` for a fresh working context. Dvergr retires this agent's cached projection and prepares another with host-supplied options. This also replaces transient context state outside SCI. Supply the approved libraries to start from merged code, or an empty vector for a blank REPL. Use this mode when dependent closures or initialization changes make reload unreliable.

The host creates the evidence signal before forking, exports components from the child and presents the source list and evidence to the reviewer. The following calls show the order for a host that owns both rooms. Hold admission closed across validation, settlement, activation and verification.

~~~clojure
(require '[is.simm.simulation.adoption :as adoption])
(defn export [r]
  {:sources (adoption/sources r '[policy])
   :evidence (adoption/export-evidence r evidence)})

(def cut (history/capture! archive child {:fork (:id base)} (export child)))
(def decision (history/record! archive cut :approve
                {:kind :human :actor :owner :reason "Checked policy and evidence"
                 :target :author :mode :reload}))
(history/assert-current! archive cut child (export child))
;; Host rechecks authority and parent basis and settles through native guards here.
;; Continue only after confirmed merge and any required recovery.
(def result (adoption/finish! archive parent child evidence (:id decision) context-options))
(history/capture! archive parent {:revision (:id prior-parent) :merged-from (:id cut)}
                  (merge (export parent) result))
~~~

The decision ID identifies a record. The host supplies current authorization and verifies it still applies. The adapter checks the recorded fork and native outcome, then compares each listed source in the target workspace before changing the context. The host must include affected dependencies and verify the running program afterward. A successful load is only a loading receipt. Keep the room fenced on failure. A load may execute initializers or leave some definitions changed. Inspect the state before retrying. These phases have no common atomic commit or automatic crash recovery.

### Automatic convergence

The example joins only `:evidence/gset-v1` values of the same scope. Create the handle with `(adoption/evidence parent scope-uuid)` and add immutable IDs with `adoption/observe!`. Each room resolves the signal using `sp/in-world`. A parent handle used directly would address the parent even inside a child world.

The Yggdrasil grow-only set lives in a Spindel signal. The archive exports a portable set of UUIDs. After confirmed merge and successful loading, the adapter reconstructs the reviewed peer and joins it into the current parent value. Duplicate delivery of evidence is harmless. Replaying activation can repeat effects. Version 0.4.64 lacks the G-Set snapshot overlay required for direct registration with this Spindel layer. This path uses its value join. Only evidence membership converges. Evidence contents, visibility, revocations, balances, effects and approvals have separate owners.
