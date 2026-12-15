# Declaring a recoverable room

[Runtime API](../runtime/src/is/simm/simulation/room.clj) · [Nested example](../runtime/test/is/simm/simulation/room_test.clj) · [Review and ancestry](room-history.md)

See [simulating and revising a room](room-dynamics.md) for reactive speakers, logical schedules and Foerster forecasts.

A version-1 schema is EDN that a coding agent can propose and a host can inspect with `room/plan` before allocating a world. Each kind fixes a compatible set of operations. Changes to this declaration require a new review. The host supplies permissions, approved code, actual stores, context options and readers independently.

~~~clojure
(require '[is.simm.simulation.room :as room]
         '[is.simm.simulation.history :as history])

(def schema
  {:version 1
   :components [{:id :code :kind :workspace :libraries '[policy]}
                {:id :facts :kind :store :system "facts"}
                {:id :writer :kind :sci :workspace :code :agent :author}
                {:id :checker :kind :sci :workspace :code :agent :critic}
                {:id :tests :kind :evidence :scope #uuid "1840ff43-a715-4348-83a1-d0d96f222de3"}
                {:id :requests :kind :pending}]})
~~~

| Kind | At fork | At adoption | In history | After restart |
|---|---|---|---|---|
| Workspace | Native Geschichte branch | Native settlement | Ordered library names and source text | Compare against reopened workspace |
| Store | Native branch | Native settlement | Registered system's snapshot ID | Require exact reopened snapshot |
| SCI | Copy working context | Merger picks reload or reset per component | Agent and source reference | Fresh context from verified sources |
| Evidence | Forked signal | Join approved IDs | Scoped G-Set membership | Join into fresh signal |
| Network | Copy clock and cells, rebuild routes | Keep parent state | Clock, cells and checkpointed questions | Rebuild routes and reconcile |
| Pending | Ask host about that world | Block while work remains | Outstanding UUIDs | Require archived and current sets empty |

Every component needs a distinct keyword ID. Agent IDs, evidence scopes and store names are unique within the declaration. An SCI component names an existing workspace component. List libraries in dependency order. Coverage is explicit. Include each resource that matters to recovery. This layer does not limit the stores or participants that a Dvergr native fork can inherit or merge.

## Host lifecycle

1. Register stores in the Dvergr root. Bind the schema with `(room/bind! root schema host)`. Supply `:options` keyed by agent ID and `:readers` keyed by pending component ID. Each reader takes the actual room and returns a set of outstanding UUIDs. Readers must use the authoritative host ledger. Call `room/start!` once to activate approved sources in a new room.
2. Quiesce writers, capture `(room/export parent)` with `history/capture!` and keep the fence through `(room/fork! parent)`. Each binding contains the actual Dvergr room at `:room`. A child can fork again. Settle every branch, innermost first. Record each proposal before closing its world.
3. A reviewer selects a mode per SCI component ID. The same decision ID must be used through preflight and completion. Recheck current grants, parent basis, conflict policy and native guards. A recorded approval alone grants no execution authority.
4. After confirmed native settlement, run `room/finish!`. Keep admission closed until behavior checks pass. Record the returned receipt and the new parent cut, linking the previous parent and the adopted child. On error inspect which operations landed before retrying.

~~~clojure
;; Under host quiescence, with parent, child and a reviewed cut already in hand.
(def decision
  (history/record! archive cut :approve
                   {:kind :human :actor :owner :reason "Verified boundary behavior"
                    :modes {:writer :reload :checker :reset}}))
(room/review! archive parent child (:id decision))
;; The authorized native owner merges the child here.
(def receipt (room/finish! archive parent child (:id decision)))
~~~

On restart, reopen the stores and create a fresh binding with current host capabilities. Read the chosen, independently approved parent body with `history/read-cut`. Use `room/recover!` instead of `room/start!`. The runtime checks all declared components before modifying any working context. Missing exports, schema drift, source drift, changed store heads, incompatible evidence and unsettled work block recovery. Keep the exact archive body separate from audit receipts.

A fresh interpreter forgets scratch bindings and old closures. Reload may keep them. The network component covers declared subscriptions, logical schedules and simple question handlers. Arbitrary task continuations and native participant factories require separate recovery rules. Currently the host supplies the quiescence fence and owns failure recovery between activations. A namespace initializer can fail after a previous agent has loaded. No cross-system rollback is implied.

## Reproduce

From `runtime` with JDK 22 and Clojure CLI, use two processes and an empty scratch directory.

~~~bash
set -eu
root=$(mktemp -d)
export DVERGR_HOME="$root/home"
clojure -M:test -m is.simm.simulation.room-test write "$root/stores"
clojure -M:test -m is.simm.simulation.room-test reopen "$root/stores"
~~~

The first process rejects a nested experiment, merges the enclosing change to code and facts and records its parent cut. The second reopens the archive, repository and knowledge base, rebuilds the two contexts and checks the policy and exported state. This exercises a clean restart after settlement. It does not simulate a crash mid-merge.
