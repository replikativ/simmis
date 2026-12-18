# Sandboxes, Memory and funding

Discussion draft. The [desktop contract](room-agents.md) describes what runs
today. No new grant or spending policy follows from this document.

## What the alpha did

| Concern | Mechanism | Lesson |
|---|---|---|
| Identity | [Agent parties](../src/is/simm/model/parties.clj#L340) carried preferences. [Assignments](../src/is/simm/agents/room_agents.clj#L3083) persisted local participation. Explicit edits reset contexts across rooms, while [inherited model changes](../src/is/simm/agents/room_agents.clj#L188) could activate in place. | Version the reusable template independently of the assignment. Distinguish changing a model from disclosing prior context to another provider. |
| Execution | [Join](../src/is/simm/agents/room_agents.clj#L2715) assembled prompts, skills and authorized tools, prepared a working context per room and actor, resolved its SCI interpreter in the current world, installed Simmis namespaces and joined a Dvergr LLM participant. | Preserve the participant boundary. Move product modules out of the join procedure. |
| Operator | [Room evaluation](../src/is/simm/uis/web/desktop/sandbox_remote.cljc#L167) recorded the authenticated author but [selected any joined agent](../src/is/simm/agents/room_agents.clj#L3061). | Keep the explicit personal or assignment target. Inspection need not confer execution rights. |
| Product Memories | [Discovery](../src/is/simm/agents/room_agents.clj#L390) filtered attached KBs at join. [Authorization](../src/is/simm/model/access.clj#L1134) combined room participation, grant and acting party rights. [Wiki reads](../src/is/simm/agents/room_agents.clj#L1374) rechecked access but dereferenced captured connections. [Writes](../src/is/simm/agents/room_agents.clj#L1080) resolved the active proposal branch on use. | Refresh discovery and use the same branch selector for reads and writes. Test reading your own proposed edit. |
| Source | A room repository suppressed the normal wiki and KB installation. [Source authorization](../src/is/simm/agents/room_agents.clj#L685) checked the room and repository grant. [Repository tools](../src/is/simm/agents/room_agents.clj#L538) routed edits through a private workspace and Muschel filesystem. | Let source and business Memories coexist. Preserve their distinct operations and rights. |
| Review | [Private and campaign overlays](../src/is/simm/agents/room_agents.clj#L418) grouped lazy database branches. The code workspace had its own fork mechanism. | Use one room fork for edits and simulations. Request review of an immutable cut on that fork. |
| Money | [Room setting](../src/is/simm/model/rooms.clj#L186) defaulted to USD 10. [Join](../src/is/simm/agents/room_agents.clj#L2854) passed that setting to the LLM agent without a turn cap. [Usage](../src/is/simm/agents/room_agents.clj#L2529) rolled up in the room store. | Recover flexible execution. Passing a common limit to participants alone does not prove conservation under concurrent spending. |

## Proposed boundary

A room owns the conversation, execution world and attachment catalog. An
assignment identifies a participant in that room, with a template revision,
overrides, attention policy and private working state. A Run identifies one
attempt to do work, potentially across multiple calls. It references the
assignment revision, initiating principal or schedule, approved provider,
selected evidence, delegation and payer. Switching providers preserves the
assignment. Reusing evidence requires permission for that destination.

Dvergr owns interpreter lifecycle, execution, cancellation, provider calls,
resource reservations and physical joins. Simmis owns organization membership,
Memory mounts, delegation, classification, review and projections. The UI,
MCP and SCI use the same domain operations. An agent receives opaque references,
never an owner's connection or an unfiltered registry.

1. Discover visible mounts for the acting assignment. Start from
   [Memory paths and admission](../runtime/src/is/simm/memory.clj#L42).
   The [demo scope](../runtime/resident/is/simm/desktop/directory.clj#L62)
   currently projects human access. Derive an agent scope separately.
2. Intersect the mount ceiling, agent rights, current membership and Run
   delegation. Record the selected Memory, branch, generation, grant revision
   and immutable data basis. Resolve the default once. Recheck before use
   and publication. A missing branch or revoked mount fails closed.
3. Expose tree, file, wiki, schema and bounded Datalog reads as views of that
   basis. Resolve inherited paths in the current world. With partial access,
   query an authorized projection. A full snapshot can reveal unrelated data.
   Permission to read locally does not authorize sending data to a provider.
4. Route SCI and optional Muschel changes into the same fork. Show the
   read basis, proposed changes, requested external effects and costs together.
   Separate proposing, applying, changing schema and exporting. On acceptance
   recheck authority and heads. Retain rejected evidence under access control.
5. Each fork records a manifest of branched, pinned read-only and excluded
   mounts. Fund it independently. Never merge interpreter heaps automatically.
   On adoption the operator can retain, reload or reset the parent session.

Example: Mira gets read access to the procedures wiki and fork editing rights on
a campaign notebook. She can query a pinned procedure and edit the notebook
in a branch. She can see that draft on her next read. A linked client file
outside the grant stays unavailable. Approval of the notebook does not send
a campaign or authorize forwarding the procedure to another provider.

### Starter repository and installation

At inspection, Simmis packaged `replikativ/dvergr-sandbox` at `23cbd7d`.
The only newer commit, `8f7d691`, adds workflow documentation. Its
Babashka tests use stubs. The starter contains no direct Spindel runtime
dependency. Simmis [imports the reviewed source](../runtime/resident/is/simm/desktop/bootstrap.clj)
into Geschichte and does not auto-load `user.clj`.

Keep portable code and examples upstream. The host selects the exact
source revision, entry points and granted libraries, then records activation
separately from import. Check the installed vocabulary against the real
SCI interpreter before advertising capabilities. In particular, a visible
source tree does not imply an agent can execute it or write to the workspace.
The [first local file input](room-agents.md#one-pinned-input-in-an-assignment)
is a bounded disclosure from an operator to an assignment. It does not
install a long-lived Memory reader.

## One fork, many reasons to review

Use the existing [simulation binding](../runtime/src/is/simm/simulation/room.clj)
and Dvergr's isolated `:ctx` fork. Editing a page, testing a program and
resampling an organization differ in policy and scope. All share ancestry,
resource transfers, evidence, review and settlement. A room created under
another room for navigation remains a separate operation.

A **proposal** in the UI is a request to review a particular fork revision.
Its durable identity comes from the fork and archived cut. It creates no
second workspace, branch hierarchy, overlay registry or wallet. An approval
to execute code is a separate decision about an effect. The existing
`propose_sci` and checklist commands do not perform fork merges.

The [executable example](../runtime/test/is/simm/simulation/room_test.clj#L64)
uses these operations under the host's quiescence fence. Here `parent` is
a bound room and `archive` is outside the candidate world.

```clojure
(require '[is.simm.simulation.room :as room]
         '[is.simm.simulation.history :as history]
         '[dvergr.discourse :as discourse])

(let [base (history/capture! archive (:room parent) {} (room/export parent))
      child (room/fork! parent)]
  (try
    (room/observe! child :tests (random-uuid))
    (let [cut (history/capture! archive (:room child)
                                {:fork (:id base)} (room/export child))]
      (history/record! archive cut :reject
                       {:kind :agent :actor :critic :reason "Missing evidence"}))
    (finally (discourse/discard (:room child)))))
```

The example assumes the fixture's root and `:tests` component. The host
authenticates the reviewer. A subsequent edit creates a new cut linked by
`:revision`. A nested fork links to its immediate parent's cut. Rejection
can release the live child while retaining history. Approval alone never
performs a merge. Revalidate the cut, parent, grants, outstanding work and
activation choices under the merge fence. Record native settlement and
activation separately. A changed basis needs a fresh review.

### Memory publication and world bindings

The [host mount](../runtime/resident/is/simm/desktop/memory_mount.clj) and
[publication policy](../runtime/resident/is/simm/desktop/adoption.clj)
are exercised by the [world and recovery tests](../runtime/test/is/simm/desktop/adoption_test.clj).
The [desktop draft operation](room-agents.md#draft-one-note-with-a-named-assignment)
binds these functions to one note and one evaluation. It supplies an explicit
checkpoint to a temporary Memory system outside the shell workspace. The
operator reviews the archived child cut after the live room is released.
Standing assignment rights and provider disclosure remain separate.

A Memory uses the existing Dvergr world and Spindel settlement protocol.
Register it once in the root, after selecting a separate code workspace.
The host supplies the same lookup as `files/with-stores`, holds the store
lease for the lifetime of the world and its children, and keeps the policy
installed until settlement. Detachment changes the catalog and invalidates
grants. It must leave the physical store and policy available for cleanup.
Only the trusted Simmis writers may mutate a Memory. Do not expose a generic
repository handle, arbitrary Datahike transactions or raw file tools for it.

The following is a host example. `current` supplies a fresh catalog and
principal-bound scope under the same lock used for grant changes. The host
computes the effective rights, including delegation and assignment limits.
It advances the grant revision on withdrawal and regrant. `decision` looks
up an authenticated approval by child workspace, returning nil or a map
with the exact reviewed `:cut`, a stable `:command` UUID string and the
reviewer's retained `:decide` grant. The host authorizes every changed path,
including separate schema installation authority where applicable.

```clojure
(let [target ["studio" :main]
      mounted (mount/register! world lookup
                               {:room "desk" :target target :fence fence
                                :current current :decision decision})
      ops (mount/operations mounted world
                            {:read (memory/admit catalog scope "desk" target :read)
                             :propose (memory/admit catalog scope "desk" target :propose)})]
  ;; The owner forks after registration and supplies the child and command.
  (fn [child command]
    (sp/with-world (:world child)
      (let [{:keys [path revision text]} ((:read ops) "Method.md")]
        ((:save! ops) {:command command :basis revision :path path
                       :text (str text "\nCheck sample size.\n")})))
    (get (ygg/diff child) (:sid mounted))))
```

Read resolves the active world on every call. An unopened branch reads its
exact Datahike checkpoint through Geschichte without allocating a writer.
Saving requires an existing child world. A function owned by that child
cannot select its parent or siblings. Keep these operations host-side until
the interpreter binding also checks assignment identity at use.

The returned cut records parent and child workspace identities, base and
source revisions, checkpoint, path changes and a digest of the changed
graph. The room archive must retain any child evidence needed after release.
The receipt alone does not pin history. Settlement uses the registered
`:merge` policy even on a forced merge. A successful adoption produces one
new parent Geschichte revision. Its ref, graph cut, typed facts and parent
receipt publish in one Datahike transaction. The parent rebuilds graph rows,
compares their digest with the reviewed projection inside that transaction
and keeps child command receipts private. Retry the same command on a lost
acknowledgement. A changed parent or child requires fresh review.

The generic Geschichte fast-forward alone omits the application facts.
Never run it as a second settlement step. Classic forms referring to a
schema revision available only in the child are refused. Review compares
tree metadata and reads changed content. Managed schema or row changes
also validate the complete proposed CRM graph. Large-store latency and
allocation remain to be measured. Atomicity covers one Memory. The room
owner must still recover partial settlement across multiple systems.

### Desktop integration order

1. Keep the Clojure operations authoritative. MCP tools and Spindel controls
   expose authorized commands and observations of the same state. A desktop
   reload must never fork, approve, spend or activate by itself.
2. Register the desktop's external Memory and source stores with the world
   or explicitly pin them read-only. Current desktop stores are reached by
   host lookup. A child must never inherit that lookup as a writable shortcut
   to the parent's store. Require read-your-own-edits and parent isolation
   before offering fork writes. Measure fork latency and allocation at scale.
3. Reuse the archive graph and cut IDs for the history view. Show which
   stores, code, agent sessions and budgets the review covers. Present a
   file diff first for a note edit and experiment evidence first for a
   simulation. Both open the same fork detail.
4. Conformance tests should exercise the same command through Clojure, MCP
   and the desktop. Include a rejected nested trial, a changed grant after
   review, a stale head, and recovery after settlement before activation.

## Conversation and Memory contract

A model request is a temporary projection of a room assignment and its
authorized evidence. The model provider has no role in restoring a session.
The durable Run journal records selected exchanges and source proofs.
The [context projection](../runtime/resident/is/simm/desktop/model_context.clj)
feeds a read-only message snapshot to Dvergr's turn capacity calculation.
The same projection drives preview, admission and the final disclosure check.
The [API example](room-agents.md#iicd--governed-runs-and-contextual-attention)
shows how to pin it. A preview is advisory until the command presents its
digest. The server always repeats permission checks.

| Layer | Current owner and boundary |
|---|---|
| Identity | The room assignment selects a template and local guidance. |
| Conversation | The actor and assignment select a chain of completed published Runs. Direct conversation also has a session ID. Ambient posts are excluded. |
| Interpreter | Dvergr owns the live assignment heap. Its contents never enter a prompt implicitly. |
| Private knowledge | A personal room can own a Memory. Durable agent-specific notes and explicit sharing across assignments are future work. |
| Shared knowledge | A delegated local read and authorization to disclose a revision to a provider are separate operations. A mounted store alone confers neither. |
| Room activity | A Run records its trigger, attention, history selection and settlement. No model receives a copy of the room database. |

### Remaining integration gates

1. Retain Dvergr's exact summary coverage when adding compaction. Authorize
   and settle the summary as a separate call, preserve obligations and tool
   groups, and propagate every covered source proof to derived context.
2. Give an assignment a bounded discovery catalog of authorized Memories,
   domain types and query capabilities. Avoid enumerating every wiki title.
   Exposing even a catalog to a provider requires a disclosure decision.
3. Route every autonomous shared mutation through a working fork. A named
   operator's privileged REPL is not a suitable endpoint for an autonomous
   tool loop. Remove parent write capabilities before enabling that loop.
4. Keep the fork across turns, allow collaborators to join under delegated
   rights, and submit an immutable revision for review. Retain rejected
   evidence according to room policy. The single-note draft currently covers
   one evaluation.

## Funding choices to refine

The [desktop allowance](../runtime/resident/is/simm/desktop/allowance.clj)
issues ten initial dispatches per enabled room. A Run gets one dispatch, plus
up to USD 1 in funded mode. A top-up is possible. The [history window](../runtime/resident/is/simm/desktop/model_context.clj)
is independent of spend. Dvergr 0.2.397 derives model scope from the original
dispatch allocation and consumes an admission on each attempt. Removing the
unit alone could disable that enforcement.

- Shared room pool by default. Reserve for each call, account for retries,
  settle actuals and return unused funds. Keep ambiguous spend reserved.
- Optional assignment envelope for delegation or fairness. Transfer from the
  room or parent into that envelope. Subdivide for child Runs. A limit cannot
  create a second balance. Decide whether unused funds return on completion
  or stay assigned until revoked.
- For subscriptions, choose an explicit quota unit or notional rate. For
  unpriced calls without such a policy, pause. Keep provider bills, estimates
  and local resource limits distinct.
- Keep cancellation, loop detection and time limits independent of money.
  Pause for a top-up or review at a durable checkpoint. Avoid replaying
  external effects on resume. Keep context trimming and compaction separate.

Before replacing the demo cap, test concurrent reservations, interrupted
settlement, exhaustion and top-up, nested grants, retries, cancellation,
and a priced Run exceeding ten calls. Before granting autonomous Memory
access, test detach and reattach, cross-room denial, provider switching,
fork isolation and stale fork approval through all three entry points.
