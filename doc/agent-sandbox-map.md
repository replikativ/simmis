# Sandboxes, Memory and funding

Discussion draft. The [desktop contract](room-agents.md) describes what runs
today. No new grant or spending policy follows from this document.

## What the alpha did

| Concern | Mechanism | Lesson |
|---|---|---|
| Identity | [Agent parties](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/parties.clj#L340) carried preferences. [Assignments](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L3083) persisted local participation. Explicit edits reset contexts across rooms, while [inherited model changes](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L188) could activate in place. | Version the reusable template independently of the assignment. Distinguish changing a model from disclosing prior context to another provider. |
| Execution | [Join](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L2715) assembled prompts, skills and authorized tools, prepared a working context per room and actor, resolved its SCI interpreter in the current world, installed Simmis namespaces and joined a Dvergr LLM participant. | Preserve the participant boundary. Move product modules out of the join procedure. |
| Operator | [Room evaluation](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/sandbox_remote.cljc#L167) recorded the authenticated author but [selected any joined agent](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L3061). | Keep the explicit personal or assignment target. Inspection need not confer execution rights. |
| Product Memories | [Discovery](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L390) filtered attached KBs at join. [Authorization](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/access.clj#L1134) combined room participation, grant and acting party rights. [Wiki reads](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L1374) rechecked access but dereferenced captured connections. [Writes](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L1080) resolved the active proposal branch on use. | Refresh discovery and use the same branch selector for reads and writes. Test reading your own proposed edit. |
| Source | A room repository suppressed the normal wiki and KB installation. [Source authorization](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L685) checked the room and repository grant. [Repository tools](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L538) routed edits through a private workspace and Muschel filesystem. | Let source and business Memories coexist. Preserve their distinct operations and rights. |
| Review | [Private and campaign overlays](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L418) grouped lazy database branches. The code workspace had its own fork mechanism. | Use one room fork for edits and simulations. Request review of an immutable cut on that fork. |
| Money | [Room setting](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/rooms.clj#L186) defaulted to USD 10. [Join](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L2854) passed that setting to the LLM agent without a turn cap. [Usage](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L2529) rolled up in the room store. | Recover flexible execution. Passing a common limit to participants alone does not prove conservation under concurrent spending. |

## Query discovery checkpoint

The [old bindings](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L1306) exposed
`kb/attributes`, `kb/db` and `kb/conn` and selected an existing fork before
trunk. In the new stack an attached filesystem alone does not register a
Dvergr database. The two-Memory experiment found both mounts with an empty
room database catalog. Explicitly mapping published Memories to
[Datahike query sources](room-agents.md#querying-published-memories-from-an-assignment)
restores relational reads through the existing query evaluator. Simmis owns
the view and grant checks. Dvergr owns query validation and input resolution.
The host prompts from the live catalog so installed rooms need no seed update.

A future query over draft edits would need the same Markdown projection at
the fork's revision and visible provenance for that revision. Do not mix a
published graph with unindexed draft edits or hand out a writable connection.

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
   An attached Memory's read right also covers sending what is read to the
   agent's provider (see [Decisions](#decisions-for-autonomous-agents)).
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

The [installation contract](room-agents.md#room-source-and-agent-files)
uses the room's own Memory for shared code. A project is a role of the
native Memory. Choosing a different default Memory for browsing has no
effect on it. Simmis [imports the reviewed source](../runtime/resident/is/simm/desktop/bootstrap.clj)
into Geschichte and publishes the Datahike index at the same revision.
The host owns scratch instructions. A file imported as `AGENTS.md` is
project content, never a replacement for the host's rules. A two-agent
test runs a shared Clojure file through the real SCI tool in isolated
assignment forks. It does not certify every upstream intake library.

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

The policy distinguishes two kinds of merge. A merge between forks, such as a
Run settling into its workspace, moves the fork's branch without review.
Files written through the fork's filesystem are uncommitted, and a merge
carries commits only, so the policy first commits them; otherwise a Run's
edits would vanish when it settled. Only a merge into the Memory itself is
an adoption: it needs an approval for the exact reviewed cut, and it refuses
uncommitted edits instead of settling without them.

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
| Shared knowledge | Today an operator pins each file for one Run. Under the [agreed rule](#decisions-for-autonomous-agents) an attached Memory's read right also permits disclosure to the agent's provider. |
| Room activity | A Run records its trigger, attention, history selection and settlement. No model receives a copy of the room database. |

### Remaining integration gates

1. Retain Dvergr's exact summary coverage when adding compaction. Authorize
   and settle the summary as a separate call, preserve obligations and tool
   groups, and propagate every covered source proof to derived context.
2. Done: an assignment receives a bounded [discovery catalog](../runtime/resident/is/simm/desktop/discovery.clj)
   of attached Memories (see
   [the desktop contract](room-agents.md#iicd--governed-runs-and-contextual-attention)).
   Its scope intersects the owner's and requester's grants with
   `#{:read :propose}` and changes revision with the assignment version.
   The model sees ids, offered rights and counts until it can read; the
   operator sees names, folders, record types and collections. A pinned
   request depends on the catalog's authority basis, not its counts, and
   each Run records a separate digest of what was presented. The read
   operations are Dvergr read tools, authorized on every call from the live
   Run's owner and initiator. Model turns and evaluations do not install
   them yet: that needs every execution to be a Run
   ([Runs and workspaces](#runs-and-workspaces)).
3. Route every agent mutation of shared state through a fork the agent holds.
   A named operator's privileged REPL is not a suitable endpoint for an
   autonomous tool loop. Remove parent write capabilities before enabling it.

## Decisions for autonomous agents

Agreed on 2026-12-17. Each item replaces an open choice above.

**Memory disclosure.** Attaching a Memory to a room permits its agents to
read it and to send what they read to their selected provider. Rights are
granted per Memory: `:read`, and `:propose` for edits through a fork. Finer
rules belong in the Memory's own relation-based configuration later. The
per-citation operator pin remains for rooms that have not attached a Memory.

**Agents always propose.** An agent never writes shared Memory, schemas,
room programs or source directly. It edits inside a room fork and submits a
revision of that fork for review. Speaking in the room, spending from a
delegated budget and separately authorized external effects are not forked.
Rejection refunds neither spend nor external effects.

**An agent holds several forks.** The alpha allowed one active overlay per
agent and room, so an agent was stuck in one proposal until it filed. Here a
fork is a value. An agent may open, list, continue, join, submit and abandon
forks independently. A campaign is a fork with several members. Each Run
binds to one fork when it starts and keeps that binding to the end. The
alpha resolved its overlay on every write, so joining a campaign mid-turn
redirected writes already in progress. Submitting freezes an immutable cut.
The fork stays open for revisions. A moved parent requires fresh review.

```clojure
;; Illustrative agent vocabulary, not yet implemented.
(def f (fork/open! {:title "Acme assessment"}))
(fork/list)
(proposal/submit! f {:summary "Reconciled contacts and added findings."})
(fork/abandon! f)
```

**Interpreter lifecycle.** Forking is well defined. The fork receives a
copy-on-write copy of every interpreter in the room, and neither side sees
the other's later changes. Interpreter state is never merged. A definition
that should outlive the fork belongs in source, which the proposal carries.
Adoption resets the parent interpreters at their next idle boundary and
reloads the room's configured entry namespaces from the adopted revision,
as one restarts a JVM REPL after pulling new code. An agent may also reset
its own interpreter at any time. Open sibling forks keep their interpreters
and report that their base moved. The agent's instructions must state these
rules, because a reset discards unsaved atoms and definitions. The alpha did
not fork interpreters at all, so experimental definitions leaked into the
agent's only session immediately.

### Runs and workspaces

Agreed on 2026-12-18. Every execution by an agent is a Dvergr Run. Three
levels share one fork-and-settle shape:

```text
room world ──fork──► workspace (held by an agent) ──fork──► Run world
           ◄─adopt─  settles by review (proposal)   ◄──────  settles at Run end
```

| Concept | What it is | Settles into its parent by |
|---|---|---|
| Room | Shared history, root world, attached Memories, root wallet. | — |
| Assignment | An actor's identity and policy in a room: template, rights ceiling, model, optional wallet. Not a process. | — |
| Workspace | A fork of the room world held by the assignment, one of several. It holds the agent's interpreter (its REPL session) and branched Memories. A proposal reviews a cut of it. | Review, then adoption: a real merge. The room's interpreters reset afterwards. |
| Run | One bounded execution by the assignment, for an initiator, caused by a trigger, in exactly one workspace. It owns the wallet's draw chain, deadline, operation table, receipts and checkpoint. | Success fast-forwards the workspace to the Run world, interpreter included. Failure and cancellation discard the Run world. Budget exhaustion waits and resumes from the checkpoint. |
| Step | A model round, tool call or evaluation inside a Run. | — |

- A Run is a transaction on its workspace. A failed Run leaves no partial
  definitions or Memory writes behind. Successful Runs carry the REPL
  session forward.
- Memory settlement checks the exact fork origin before staging files.
  A Datahike checkpoint includes the index and worktree. If either had
  unpublished changes, settlement reports `:dirty-memory-origin` even if
  the parent is now clean. Resolve the parent work and start a fresh fork.
  A reviewed stack can still build on committed parent revisions.
- Interpreter heaps never merge. They move only by fast-forward, which
  Dvergr provides as a compare-and-swap that refuses when the workspace has
  moved (`sandbox.interpreters/replace!`; a store merge based on the
  workspace head is a fast-forward). Spindel's own reactive state in the
  Run world does not settle. One Run is active per workspace, so the
  fast-forward holds. Concurrency comes from holding several workspaces.
- An operation table is installed on the Run's own world and never
  inherited. A fork or a later Run derives a fresh table from the same
  policy (`room.capabilities/operations`). Nothing is installed on the room
  world. `room/perform` resolves the world at call time and refuses where no
  table is installed.
- An actor's first Run opens a default workspace.
- An operator's code in an agent's session is a Run of the assignment's
  actor with the operator as initiator. Its authority is owner ∩ operator.
  Inspecting a session stays read-only.
- A person's scratch evaluations stay outside the Run model for now. Later
  they become the person's own workspace.

Dvergr provides this as `dvergr.agent.workspace` (Dvergr #498), with
these limits:

- Workspaces do not survive a restart. The registry lives in process
  memory, like the interpreters it holds. A daemon restart ends every
  workspace, and boot cleans up its fork, including Memory edits that were
  never adopted.
- A workspace has no REPL session until its first completed Run. That
  Run's session becomes the workspace's.
- Funded Runs work in a workspace. The Run is recorded and paid for in the
  room. Only its world forks the workspace.
- A Run waiting for review holds its workspace until it is settled.

| Today | Becomes |
|---|---|
| Model turn: an `:llm` hire in the assignment's default workspace, with Dvergr's tool loop (done, below). A Run out of budget is cancelled. | Budget exhaustion is `:waiting`, parked for review. |
| Operator evaluation in an agent session: no Run, the assignment's participant session in the room world, separate from its workspace session | A Run of the assignment in its workspace. Moves with drafts, which read the same session. |
| Draft edit: a fork per draft, no Run | A Run in a workspace. |
| Simulations: room forks, no Run | Dvergr experiments. |
| Room programs: dedicated worlds with grant tables | Runs wherever they spend or have external effects. |

### Agents work in their workspace

A model turn is an `:llm` Run of the assignment
([model turn](../runtime/resident/is/simm/desktop/model_turn.clj)), hired
into its default workspace under the journaled Run ID and funded from the
room's allowance. Its tools are `read_file`, `write_file`, `edit_file`,
`glob`, `grep`, `shell` and `clojure_eval`, all over one filesystem
(Dvergr's mount providers, `dvergr.sandbox.mounts`):

- `/` is the workspace's own scratch repository. Simmis registers and
  selects it in the room's world before the first workspace opens, seeded
  with an `AGENTS.md` that tells the agent what the tree holds; Dvergr puts
  that file in the system prompt.
- `/memories/<id>` is the Run's branch of each attached Memory its owner and
  initiator may both read
  ([memory files](../runtime/resident/is/simm/desktop/memory_fs.clj)). The
  room's world registers each Memory of the room before its first workspace
  opens (`memory-fs/attach!`), so a workspace can branch it. The provider
  finds the Run from the world's wallet and names each Memory as a
  repository mount (`mounts/repository`), which the Run branches when it
  first touches it. Dvergr asks Simmis before every operation under the
  mount (the provider's `:admit`), in the file tools, SCI and the shell
  alike: a read needs the read right and a write the propose right, of the
  live Run, at that moment. A right withdrawn during a Run stops its next
  operation.

Edits to a Memory reach the workspace when the Run completes and stay
there: adoption from a workspace is refused until proposals are reviewed.
The Run's system prompt ends with a status line: a new or continued REPL
session, and per Memory the changed paths nobody adopted, or that the
Memory moved on since the workspace opened. Closing a room's desk discards
its workspaces; pausing or removing an assignment discards its own.

Two Dvergr behaviours shape this. A repository with no commit cannot settle
a Run that opened it (`Workspace ref has no publishable commit`), hence the
seeded scratch repository. And a plain merge carries commits only, so
Simmis's Memory policy commits a Run's worktree before merging it into the
workspace; a repository mount requires exactly that of its host.

## Harness ownership

The desktop journals a business request and calls `program/hire-prepared-in!`.
Dvergr owns the task, provider loop, sandbox tools, physical join, wallet
and execution record. Simmis selects authorized evidence, supplies domain
tools and chooses what to publish. Only a completed workspace change reviewed
for adoption should reach a shared Memory. The [workspace review](room-agents.md#workspace-review)
archives a bounded change to one Memory. Multi-Memory and typed changes
remain private.

* Simmis selects history and evidence under disclosure limits. Dvergr's
  `program/preview-llm` estimates the task with workspace instructions,
  tools and output options. Dispatch checks the formatted request.
* Simmis decides when to abandon a waiting hire or failed automatic merge.
  Dvergr's `harness/abandon-automatic!` releases the held world and
  `harness/receipt` reads execution, settlement and wallet evidence.
* Use Dvergr's experiment runner for generated cases, child hires, judging
  and settlement. Keep payer authority and trusted evaluators outside the
  generated specification. A child must draw from its delegated resources.

## Funding target beyond fixed grants

Budgets bound agents. Turns and tool calls are not counted, which matches
the alpha's deliberate removal of turn caps. Its room budget was copied into
each agent's conversation, so three agents could spend three budgets. Here
money is transferred, never copied.

- The room wallet in microdollars is the single balance. Each model call
  reserves its bound before egress, settles actual cost and returns the
  rest. Ambiguous spend stays reserved.
- Subscription calls debit their list price (`:list-price-of`), so a
  Claude Code or Codex Run draws from the same budget as an API Run.
- An assignment may hold its own wallet, a child of the room wallet funded
  by transfer. Its Runs draw from it first. With the room fallback enabled,
  they then draw from the room. Without it, an empty agent wallet pauses
  the Run. An assignment without a wallet draws from the room directly.
- A Run takes no fixed envelope. Before each reservation it tops up its own
  wallet by the missing amount, from the first source in its chain that can
  cover it. Every draw is a conserved transfer, so concurrent Runs cannot
  overdraw. On completion the remainder returns in reverse order of the
  draws, room share first, so fallback never moves room money into an
  agent wallet. Forks and child Runs draw the same way and may only narrow
  their chain.
- When no source in the chain covers the next bound, the Run pauses at
  that call boundary with a room notice. A top-up of any source in its
  chain resumes it. External effects are not replayed on resume.
- Optional wall-clock deadlines and idle timeouts are independent of money.
  Loop detection, cancellation and context compaction stay separate as well.

The [desktop allowance](../runtime/resident/is/simm/desktop/allowance.clj)
configures supervisor top-ups and selects the room as the funding source.
Dvergr owns the wallet, per-call draws, reservations, list-price accounting
and settlement. The program ceiling is the room balance at admission.
Only Studio and the reviewer’s personal room have a USD 10 demo default.
Agent-specific pools remain future work.

Before adding agent pools, test concurrent reservations, interrupted
settlement, exhaustion and top-up, room fallback, nested draw chains,
retries, cancellation,
a subscription Run and a priced Run exceeding ten calls. Before granting
autonomous Memory access, test detach and reattach, cross-room denial,
provider switching, fork isolation and stale fork approval through all
three entry points.
