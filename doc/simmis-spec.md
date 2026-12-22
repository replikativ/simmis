# Simmis collaborative system specification

[Execution lifetimes, recurring work and Run ownership](execution-lifetimes.md)

[Named assistants, room delivery and Runs · II.A–D](room-agents.md) · [Navigation and provenance](navigation.md) · [Memory identity and publication](memory-identity.md) · [Desktop implementation agenda](desktop-agenda.md) · [Delivery agenda](rollout.md) · [Component map](simmis-map.md)

Draft for the replacement. [Component map and acceptance gates](simmis-map.md).
The [existing architecture](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/architecture.md) describes the original product.
This document defines observable behavior for the future desktop, headless
clients and room programs. The [rollout checkpoint](rollout.md#local-checkpoint-on-the-collaborative-branch) tracks partial implementation.

## S1. One organization, many interfaces

An organization owns membership, scoped resources, books and installed programs.
A team includes people and agents. A room is a Dvergr execution and conversation
context. A team can use many rooms and a room can coordinate children. A matter,
invoice or game can refer to several rooms. These relationships convey no
implicit permission. A resource reference names its organization, scope, kind,
stable ID and branch. A source revision fixes an immutable version of that ref.
Renaming a file preserves links or produces an explicit missing reference.

Humans, delegated agents, headless clients and installed views use the same
operations. The host authenticates the caller and resolves the principal,
delegation chain and installation. Only the following distinctions matter:

| Operation | Input | Observable outcome |
|---|---|---|
| Discover | scope | currently available operations, schemas and limits |
| Observe | named projection, bounded arguments, optional cut | authorized data, basis, coverage and next cursor |
| Subscribe | active interests and last accepted cursors | changes, resets or withdrawals under S3 |
| Command | operation, target, request ID, payload and required basis | refusal, conflict, receipt or durable pending ID |
| Inspect | authorized operation or evidence reference | current status, retained result or explicit absence |

Discovery is advisory. A room program can express loops, concurrency, tools,
nested simulations and coordination in ordinary Spindel and Dvergr SCI.
Business vocabulary extends named queries and commands, e.g. record a matter,
request review, post a journal, run a scenario. Avoid a second workflow engine.
MCP tools adapt the same schemas, results and errors. A headless session must
be able to complete a permitted workflow without mounting a view, driving a
browser or receiving a blanket evaluator. Long operations return handles.
Steering, cancelling, adopting and changing a grant are separate commands.

### Independent use and composition

Publish domain operations as Clojure functions over host-supplied handles.
The host owns authorization, lifetime, accounting and writes. A deployment
may install only the domains it uses. Declare dependencies explicitly and
omit unavailable operations from discovery. A headless installation must
start without browser assets, demo accounts or an intake workflow. A custom
frontend can consume the same authorized observations and commands as the
stock desktop. MCP adapts those operations without requiring a browser.
A local Clojure caller still needs a scoped principal. Room SCI receives
only the installed capabilities. Neither a renderer nor a transport owns
business rules.

Test one document proposal through a Clojure client, MCP and the desktop.
Drop the first acknowledgement, inspect the same receipt through another
client as the same subject, then try a changed payload and a withdrawn grant.
Repeat with only the Memory domain installed. The stock application adds
navigation, sessions and presentation to those same domains.

### Teams, rooms and Memories

Team membership and room participation are distinct relations. A team can
use several rooms. A room can involve participants from several teams.
The common one-team, one-room case needs only one navigation entry.
A Memory has its own stable identity, owner, branches and revision history.
A room may attach several Memories and a Memory may serve several rooms.
An attachment names the exact Memory and branch, permission ceiling and
grant generation. It does not grant access to any other attached room.

Provision a new room with a default Memory and attachment unless given an
authorized existing target. The default is an explicit choice among current
attachments. Sharing the default does not duplicate its contents. Setting a
default never expands permission. Resolve an omitted target once at admission
and retain the resolved target, revision and grant context on the command.
A retry, open draft or pending proposal must never follow a changed default.
Unknown, ambiguous or withdrawn targets fail explicitly. A read-only default
does not authorize writes. Detaching revokes a path, preserves the Memory
and leaves any independently authorized attachments intact.

Expose both navigation directions subject to current access. A room lists
attached Memories with permissions and a default marker. A Memory lists only
rooms the caller may discover. A pane names the Memory, branch, document,
optional revision and originating access path separately from its instance.
An experiment can fork the default while pinning a shared reference read-only.
Record both choices in the review basis. Keep business books separate from
agent funding. Global Accounting uses the same authorized per-book projections
as a team view and reports incomplete coverage.

#### Executable attachment model

The [Clojure model](../runtime/src/is/simm/memory.clj) covers target selection.
The host installs attachments only after authorizing their creation. It supplies
a scope for the current organization and actor with grants keyed by
`[room [memory branch]]`. Each grant includes current rights, a policy epoch
that changes on regrant, and an immutable revision. An attachment limits
rights further. The first attachment sets the default. Detaching a default
leaves any remaining attachments without a default until explicitly selected.

```clojure
(require '[is.simm.memory :as memory])

(def rooms
  (-> (memory/catalog :firm)
      (memory/attach :legal [:cases :main] #{:read :propose :decide})
      (memory/attach :studio [:research :main] #{:read :propose})
      (memory/attach :studio [:cases :main] #{:read})))

;; A synthetic host snapshot for one principal.
(def scope
  {:organization :firm :actor :alex
   :grants {[:legal [:cases :main]] {:rights #{:read :propose} :epoch 1 :revision :c1}
            [:studio [:cases :main]] {:rights #{:read :propose} :epoch 2 :revision :c1}}})

(memory/paths rooms scope {:memory :cases}) ; two paths, only legal can propose
(def basis (memory/admit rooms scope :legal nil :propose))
(memory/recheck! rooms scope basis) ; in production use a fresh host scope
```

Run `scripts/room-contracts.sh memory` for the [selection tests](../runtime/test/is/simm/memory_test.clj).
The model is pure. A client cannot supply the grant map or certify its own
basis. The host still needs durable provisioning, admission and receipt
storage, serialized policy changes and a final check at effect and response
boundaries. The [fictional desktop](desktop-port.md#collaboration-operations)
exercises direct ownership, native checklists and main-branch file history
with read-only secondary attachments. It implements a single local admission
fence and two roles. Delegating writable secondary access, cross-organization
authority and arbitrary program installation remain outside this profile.

### Example of a shared application contract

A firm installs a version of intake that supplies a matter schema, a room
program, a review queue, an optional form and a benchmark. An agent can propose
a new version of any of those artifacts. The existing host decides which
capabilities the proposed version can exercise in an experiment. Changing a
schema or rendered action cannot add permission. An operator can use the
following domain operations in a room, from a form or through MCP. These names
illustrate the contract and are not published endpoints.

| Intent | Inputs beyond the target | Result |
|---|---|---|
| Observe pending reviews | page limit and cursor | rows with proposal refs, source revisions, coverage and next cursor |
| Request assessment | request ID, matter revision and selected document revisions | receipt and run ref |
| Evaluate candidate | request ID, candidate revision, scenario and declared grader refs | experiment ref, progress and evidence |
| Decide proposal | request ID, target basis, candidate and evidence revisions, disposition | durable decision and resulting revision if adopted |

A new business can replace the form, field schema, room logic and grading
criteria while keeping the same lifecycle for references, evidence, review
and funding. A port must explicitly map its source identities, permissions,
historical cuts and side effects before accepting writes.

## S2. Authority and effects

[Room settings and relationship-based access](relationship-access.md) specifies the proposed S2 implementation and tests.

Effective authority is the intersection of current policy on the target,
principal rights, each delegation, installed capabilities and execution mode.
Deny unknown actions and targets. Separate read, propose, decide, execute,
fund, administer, install and external dispatch. A role name, opaque ID,
cached row, page link, parent membership or visible button proves none.
A tool argument cannot choose the acting identity, native runtime, credentials
or payer. Hosts resolve references and check the whole path including blobs,
search hits, backlinks, exports, historical reads and aggregate contributions.

Serialize policy changes with command admission and check again at each
irreversible boundary. If authority and the destination do not share a
transaction, use a host-owned generation and fenced admission, or refuse the
operation. Check current access before emitting each response or stream chunk,
including replay. No newly authorized output may rely on an obsolete decision.
A previously emitted packet may already be in flight. Client withdrawal takes
effect on learning the change. No protocol can retract already disclosed data.

A run spends only transferred resources through Dvergr's host. Approval of a
proposal does not authorize sending mail, booking funds or calling a model.
An already dispatched effect can complete after revocation. Retain its evidence,
settle against the original payer and fence publication. Never refund merely
because a client disconnected.

## S3. Local reactivity and bounded replication

Keep the V1 ability to derive many views locally. Replicate an authorized
working set. Each interest names a projection version, canonical parameters,
scope and branch, window and cut. Its owner also binds principal, session,
permission generation and subscription incarnation. Use fresh identities on
reconnect, policy change, replacement, close/reopen and branch switch. Never
reuse an old identity after regrant. The client never authors an authority grant.

1. Keep focus, drafts, selection, layout, game frames and local sorting local.
   Restore references only after resolving the current roster. Scope drafts
   to actor and resource. Clear withdrawn data, derived caches and media handles.
2. Acquire one shared interest per equivalent active query. Register for changes
   before snapshotting or establish an atomic snapshot plus replay cursor.
   Buffer/coalesce concurrent invalidations. Releasing the last owner cancels
   pending work and bounds retention. An inactive pin is a reference only.
3. Bootstrap with a paged roster and summaries. Open a bounded chat tail,
   document region, ledger page or scene tile on demand. Cap encoded bytes,
   rows, simultaneous interests, queued changes and outstanding reads per
   session. Chunk oversized items or refuse explicitly. No silent truncation.
   Page cursors bind query, scope, authorization and basis. Never ship an
   unrestricted storage index to filter it in the browser.
4. Each snapshot has a basis. A delta has an exact predecessor and successor.
   Within an incarnation accept a complete snapshot at or above the current
   basis, or a delta from the current basis to a strictly newer one. Ignore
   duplicates and late replies. A gap, overflow or incompatible cursor triggers
   one coalesced resnapshot of that interest. A reset fences earlier replies.
   A slow consumer must not accumulate an unbounded log. Resume after fresh
   authentication with revalidated cursors or a new snapshot.
5. On withdrawal or loss of trusted session, invalidate the incarnation before
   disposing listeners. Clear affected local materializations including search,
   aggregate totals, inspector, previews and embedded apps. Hide protected data
   offline by default. A no-longer-authorized client may receive a generic
   withdrawal without resource details. Regrant requires a fresh observation.

Within an interest a basis identifies exactly one immutable result. Conflicting
payloads at the same basis are a protocol error requiring a fresh snapshot.
A basis orders changes within one source. Cross-store projections carry a vector
of source cuts and coverage. Label missing/stale contributions without exposing
unauthorized scopes. Never present partial accounting as a complete total.
Use the same per-scope query for local and global views. Historical reads are
read-only and subject to current permission. A timeline slider is optional.

Choose representation by workload. Small fully authorized datasets may use a
Datahike replica. Default to bounded materialized data in Spindel signals with
local indexes as needed. Async Datahike range reads are an optional optimization
for authorized partitions. Batch adjacent demand and prefetch within budget.
The synchronous render path must never issue a remote query per field.
A renderer can integrate a scene locally between authoritative simulation ticks.

### Memory replication

Separate branch heads, Datahike index pages, document metadata and immutable
payload bytes. Resolve a path at a fixed revision and authorize that path
before serving a payload or range. A content ID verifies identity and confers
no permission. The storage reachability walk used for GC or complete replica
sync is not a browser demand list. Keep complete replicas and partial caches
distinct. Never advertise a partial cache as a recoverable full replica.

Pin the selected revision for the read lifetime. Validate manifests and
selected chunks. Bound reconstruction work for full and delta encodings,
which may need much more than the requested byte range. A Git pack, a file
chunk and a Datahike index page have separate access and transfer costs.
Where a block may reveal unrelated content, perform resolution and bounded
range serving on the host. Fence late results and cache fills on revocation.
Refreshing a branch must not splice new chunks into an earlier read.

## S4. Writes and recovery

Generate one durable request ID per intent before sending. Bind its receipt to
organization, principal, target including branch, operation, basis and canonical
payload digest. Reauthorize before returning any prior receipt. Identical retry
returns the original outcome even after the basis moved. A changed fingerprint
under the same key conflicts. A new intent against an obsolete basis conflicts.
Record the domain change and receipt atomically, or atomically enqueue a
recoverable obligation. Losing a response leaves the same ID pending. Distinct
commands must never cancel each other because they share an endpoint.

For external work retain separate admission, debit, dispatch, answer, publication
and settlement evidence. A missing answer after possible dispatch is uncertain.
Reconcile before retry. Mounting, replaying projections, reconnecting or opening
history must never execute, spend or decide. Use Dvergr's delivery contracts
and [room programming guidance](room-programs.md). A chat cursor is insufficient
proof of business completion.

## S5. Simulation and review

A scenario pins input cuts, room graph, source, interpreter policy, model and
handler versions, seed where meaningful, budget, grader and evaluation set.
A child inherits the selected state at the cut and a fresh identity. Clear
live handles, subscription incarnations, pending approvals and dispatch rights.
A copied wallet value is historical data. Simulated business postings and
external effects go to isolated stores and handlers. Explicitly funded inference
may consume real compute from a separate experiment grant. Resampling,
self-modification and nested forks do not multiply that grant. A branch cannot
turn itself live. A live host must separately admit any adoption.

Record ancestry, candidates, scores and their interpretation, retained evidence,
cost, rejection and retention policy. Distinguish likelihood from a heuristic
grade. Separate training from held-out evaluation. Candidate source, grader,
workflow, form and visualization are all reviewable artifacts. Recheck target
basis, exact candidate and binding revisions, permission and evidence at decision.
Allow only declared merge semantics per resource, including suitable CRDTs.
Choose interpreter reload or reset explicitly. Never merge arbitrary running
continuations. Adoption cannot replay simulated egress. Retain rejected history
until authorized collection, independently of releasing a live fork.

## S6. Programmable surfaces

A reviewed application version declares named projections, commands, schemas,
scene or form assets and limits. A tab receives scoped observable values, a
local state owner and intent functions. A minimal intake form need show only its
fields and relevant actions. A simulation can fill the pane. Use shared property
and revision semantics for documents, tables and custom forms.

SCI may compose supported components. A rich renderer such as Three.js can
consume versioned scene data through a host adapter. Untrusted executable
bundles require an isolated surface with a narrow message protocol, resource
limits and termination. No ambient session, DOM of the host, credential,
network, evaluator or store access. Dispose work, subscriptions and GPU resources
on close or withdrawal. No per-frame RPC. Headless execution and evaluation
must share the same domain transitions as interactive use. A privileged action
must remain independently inspectable through trusted host UI or MCP.

### From a reply to an interactive view

**Design rule.** Put the next decision where the person encounters the
work. A sentence is enough for an answer. Use an inline control when a
person can understand and decide there. Open a linked pane when the task
requires sustained editing, comparison or more space. A proposal for a
recurring weather check can fit in chat. Reviewing a change across
three Memories needs a comparison pane. Never make a person hunt in a room
header for a decision an agent just requested.

| Where | Purpose | Example |
|---|---|---|
| Reply | Explain, inspect and act in place | Approve or dismiss a schedule |
| Room context | Find ongoing work after the message scrolls away | Pause a schedule or inspect its checks |
| Pane | Work with a larger object while keeping the conversation | Compare revisions or edit a matter |
| Perspective | Find related work across authorized rooms | Review pending changes |
| Timeline | Reconstruct a decision or compare alternatives | Inspect a past check or a simulated campaign |

Each entry point resolves the same object under its own access path. Share
the rendering and command logic where possible. Density and available
actions can differ. A room header owns navigation and urgent controls for
active work. Settings owns defaults and policy. See the
[desktop interaction language](navigation.md#desktop-interaction-language)
for placement, typography and visual states.

**Keep the message and the current state distinct.** The original request,
suggestion and decision are historical evidence. A live card can reflect
later changes to the referenced object. Preserve access to the original
terms. A pinned historical view shows the recorded state at its cut, with
an explicit link to the current object. A simulated view identifies its
branch and assumptions. Neither grants live execution rights.

**Use ordinary room operations.** The agent can suggest a supported
interaction. The host resolves its reference, validates the inputs and
supplies the available commands. Text, Markdown, tool output and copied
links cannot create an action or grant authority. Keep an intelligible
textual account of the request and outcome for people and headless clients.
An unavailable renderer must leave the evidence readable within current
permissions. Unknown actions are inert.

Before a consequential action, show what will change, who can see it,
when it will happen, what will leave the room and the applicable resource
limit. Label units. Six checks, six model calls and six dollars are different
commitments. A schedule states the first execution, interval, total count
or stopping rule, delivery destination and any cost. Give the person a
visible alternative to accepting. An administrator can decide while a
participant may see only the public outcome.

Submit a command against the reviewed basis with a stable request identity.
Recheck access and freshness at admission. While the outcome is unknown,
show that state and recover the receipt before offering a new action. A
stale decision requires fresh review. A terminal decision remains visible
on its original reply. A later workflow cannot take over that reply's
controls. Separate acceptance, execution, publication and settlement.
A successful model reply can still report a failed fetch.

### Rendering and programming model

The desktop composes ClojureScript functions with Spindel signals, tasks
and direct DOM updates. Keep the reactive unit as small as the interaction
needs. Key a message by its durable ID, a schedule by its activation and a
check by its occurrence. Changing one check must preserve the composer,
scroll anchor, open disclosures, editor selection and adjacent panes.
Ordinary interactions should require neither whole-pane reconstruction
nor a second virtual DOM. A host adapter may own a rich editor, chart or
3D scene within a stable element. It must handle updates and disposal.

| Owner | Owns | Lifetime |
|---|---|---|
| Room or application | Domain facts, workflows, decisions and evidence | Independent of all open clients |
| Session | Authorized projections, shared subscriptions and invalidation | Until withdrawal or last interest |
| Pane or inline instance | Focus, local drafts, disclosure and selection | One mounted instance |
| Host | Admission, trusted confirmation, effect policy and disposal | Across every presentation of an operation |

Describe an application view in terms of its typed inputs, named
observations, local interaction state, permitted intents and fallback.
Use ordinary functions to compose behavior and data to name and validate
those boundaries. Do not require every interaction to be expressed in
a new layout language. A form, conversation and simulation have different
interaction needs. Let a room program outlive every mounted instance.
Rendering, scrolling, reopening and reconnecting must never start that
program, fetch an external source on its behalf or repeat a decision.

For example, a contact editor takes a stable entity reference. It observes
the authorized record and effective schema, keeps partial edits local and
submits a field change against the observed revision. A chat card can ask
for a missing email address. A CRM pane can show the entire record. Both
use the same field identity and validation as the wiki and MCP. Customer
specific layout belongs to the installed application. It must not introduce
a second copy of the contact or a separate write path.

Build in three stages. First use host components for common decisions.
Then allow reviewed SCI code to compose them with schema-derived editors
and authorized observations. Introduce a specialized renderer only for a
concrete interaction the existing components cannot express. Keep the
trusted confirmation outside agent control in every stage. Saving a view,
installing it, granting resources and running work are separate decisions.

### Reference implementation · recurring research

The current desktop implements the first stage. An agent selects a catalog
source and cadence with `suggest_automation`. A published response gets
a server-issued `:schedule-ref` for the proposing Run. The same Spindel
card renders in chat and Activity. An administrator uses `:set-monitor`
with the schedule basis and Run ID. The room owns the resulting activation.
The proposal does not depend on the Run remaining in the recent Runs list.

For hourly Vancouver weather the first of six public reads is due on
approval. The remaining five are one hour apart. The card shows progress,
next and last planned times, controls and the latest reading. Each newly
recorded result or source failure is a plain-text reply from Room automation
in the originating thread. A stable occurrence-derived message ID lets
the host reconcile publication after restart without another lookup.
An interrupted read can remain unconfirmed. The card is useful to a person
reviewing the request, while the threaded messages preserve what happened
for the room. See [delivery semantics](execution-lifetimes.md#delivery-boundary).

This is a host-authored component with a finite catalog and one current
schedule per room. General SCI view installation, arbitrary schedules and
historical rendering of every interactive state remain targets.

### Schema and view consistency

Start with a fresh Memory. Old installations supply behavioral examples.
Importing their databases or supporting their encodings is outside scope.
Once a new-format commit is acknowledged, preserve its meaning under later
edits, schema changes, forks and restarts. Reconstruct the same domain values
and relationships from that commit alone. Database-local IDs can change.
An unsupported change must fail before publication and preserve the prior
state. Never discard data to make a new definition fit.

A domain field keeps its identity, value contract, provenance and authorized
edit target across generated controls, agent-authored panes, room programs
and MCP. Resolve shared fields once for entities with several types. Display
names are mutable. A type assignment cannot grant access. A declaration must
identify its domain, value type or target, cardinality and owner before use
as a managed property. Check installation separately from editing data.

Keep certified results read-only across reports, chat and tables. Every
projection identifies its source and revision. Opening one cannot launch
work. See the [design options](semantic-interfaces.md#resident-desktop-proposal-for-discussion)
for type composition, room databases and physical storage choices.

### Programming a wiki record and publishing a form

See [room wiki maintenance](wiki-graph.md) for the evidence vocabulary,
bidirectional queries, agent batch preparation and the discovery contract.

**Design target.** Start with one private Person page and one public request
for contact. The two may share field descriptions. They have different
identities, readers and lifetimes. A person can be both Customer and Partner.
Each submission is a separate claim, including when the email matches an
existing person. Never infer identity, consent or access from that match.

**Current implementation.** The [managed writer](../runtime/resident/is/simm/schema/managed.clj)
stores each record in `Entities/<uuid>.md` using the [wiki metadata profile](memory-identity.md).
The file UUID, YAML `simmis-id`, knowledge page ID and Datahike
`:simmis.row/id` agree. The page and business row are separate projections
of the same source. A declared type on an ordinary page or block remains
an annotation. Only a validated record publication writes business facts.

Top-level YAML properties use qualified aliases such as `customer.status`
and `partner.status`. The reserved `simmis` mapping carries version 1,
asserted type UUIDs, each alias's field and declaring type UUIDs, and the
optional ordered `card` field IDs. The installed schema determines scalar,
reference and collection semantics. The Markdown body follows the closing
delimiter. Record edits regenerate managed frontmatter and preserve the
supplied body. This subset requires a binding for every value and excludes
nested block property declarations. Arbitrary vault import remains separate.

Reads of old fenced EDN revisions never rewrite them. The next managed save
uses YAML. When reviewing and adopting a proposed change, the host checks
that the submitted record matches the current writer byte for byte. A
pending proposal with the retired format or stale property aliases must be
regenerated. The full record viewer can display the original bytes as text.
Compact chat citations omit both the body and source.

**First implementation.** See [named wiki records](desktop-port.md#named-wiki-records-chat-cards-and-saved-programs)
for the running API. The managed writer and archived agent proposals share
destination validation, including references among new records. Adoption
publishes the exact reviewed files and derived rows together. Human and
MCP proposals use the existing review journal. A model prepares source from
a published cut and writes it through its existing mounted workspace.
Preparing a second edit from main does not compose private changes.

A record can store an ordered selection of up to twelve stable field IDs.
Its pinned chat preview reads the record and schema without reconstructing
the historical collection. Title and roles remain visible. Missing selection
means all populated fields. A preview omits notes and does not change access.
Querying historical tables may still rebuild
the historical graph. A saved SCI cell can read named records at its cut and
compose one private result with `simmis.ui/show`. The host validates an
ordered vector of one to six `[:card title rows]`, `[:table columns rows]`
or `[:bars columns rows]` items before storing any of them. The desktop
renders these using its existing components. No nested views, event handlers
or executable markup cross the receipt boundary. Live programmable browser components,
automatic installation and public forms remain outside this implementation.

**Proposed higher-level authoring interface.** A room program should be able to inspect
a type, select a bounded page of records, follow a reference and propose a
small edit using names from the installed schema. For example, given a
contact reference selected in chat and a host-bound agent workspace:

```clojure
(let [person (wiki/read workspace contact-ref)]
  (wiki/patch! workspace person
    {:add-roles #{:customer}
     :set {:customer/status "Active"}
     :append "Requested a follow-up on Friday."}))
```

This sketch changes the agent's fork. The room's existing proposal process
reviews the change. Make the following properties observable through SCI,
Clojure and MCP before adding a custom CRM renderer.

* Reading returns a stable Memory and record reference, revision, effective
  roles, named fields and body. Discovery supplies valid names, types and
  reference targets. A bounded result includes its basis and continuation.
* Resolve qualified names against that basis. Keep stable IDs in storage
  across renames. Return useful field errors for unknown names, invalid
  targets or stale definitions. Never guess between two people by name.
* A patch preserves omitted fields, roles and prose. Clearing is explicit.
  Validate the resulting whole record with the shared writer. Bind a durable
  command identity to the edit so retrying an append cannot duplicate it.
  A stale basis returns a conflict. The host checks the actual actor, scope
  and destination on each operation. An agent cannot choose a canonical
  destination by changing arguments.
* Derive tables, cards and indexes from the same saved revision. A missing
  index may delay a query. Never answer it with rows from a different cut.
  Keep operational evidence such as Run receipts and submissions in its
  own journal. Link to that evidence only through an authorized reference.

**Public surface.** Use a [pinned Room site and submission inbox](publication-and-collaboration.md#room-sites-and-contact-requests).
A private card may offer an authorized edit. A public form may submit a
request. A historical card shows the terms at its cut. A simulation writes
only to its simulated inbox. Reuse field controls and validation where
appropriate. Each surface receives only the data and operations it needs.

### Workspace composition and media

A pane has its own instance ID and a typed destination identifying the
organization, room, resource and optional branch or revision. Two panes may
show the same destination. Share authorized reads at the same basis while
keeping selections, scroll anchors, edit buffers and focus local to the pane.
A room can offer conversation, Memory, calls and installed applications.
A business perspective can combine authorized references from several rooms.
Opening a reference must preserve its target and source context. Restore saved
destinations only after reconciliation with current membership.

A mounted pane, a live call, a screen capture and a recording have distinct
lifetimes. A human explicitly joins a meeting. Changing tabs or moving columns
must preserve the call and keep a visible indicator and leave control. Restoring
a layout cannot rejoin a meeting, activate a microphone or start a capture.
A meeting grant conveys no permission to let agents observe the screen.

The capture belongs to the person. Each room needs its own revocable,
expiring grant. Show the active audiences and a global stop control. Losing one
grant stops delivery to that room, including queued frames and derived
descriptions. Stop capture after the final grant closes. Recording requires
a separate visible choice and owner-scoped replay, retention and deletion.
Closing, signing out and losing permission must dispose the corresponding
resources. Test provider-side removal separately from hiding local controls.

### Human inspection

A cross-room perspective and a local reference resolve the same authorized
review. Listing exposes only the metadata needed to choose a review.
Opening it rechecks authority. A discussion link identifies an immutable
change and grants no access. Any live comparison is supplemental. Reading
it must never open a new fork or substitute a later assignment for the
original one. Decide only against the submitted cut and verify the target
basis on publication. The [desktop interaction language](navigation.md#desktop-interaction-language)
maps these rules to navigation and controls.

Every experiment must have a human-readable account from the same evidence
used by the headless client. Show the input revision, proposed change, acting
principal, authorization or refusal, resource impact, outcome and retained
alternatives. Distinguish measured values from estimates. Let a person inspect
a decision at its original cut and follow its links to the current result.
Replays cannot rerun work. An operator's audit view and the projection visible
to a participant are separately authorized. Mark missing evidence explicitly.

The [synthetic replay](experiment-replay.md) is the first inspection fixture.

## S7. Reference scenario

Two people open a team room. One writes a Memory page, the other links its
revision in chat. An SCI agent proposes a change against that revision. The same
task appears locally and globally. An authorized reviewer adopts it through MCP
or the desktop. Drop the reply and retry through the other interface. Expect one
revision, one decision, one authorized compute charge and matching evidence.
Revoke a reader during a pinned reload, deliver old packets after regrant, and
verify fresh access only. Fork the same case for a benchmark, modify the policy
and scene, and reject the result. Live state and external dispatch are unchanged,
experiment costs and rejected ancestry remain inspectable by authorized actors.

## S8. External sources, federation and staged adoption

[Rollout and acceptance agenda](rollout.md) defines the order of delivery.

Every external binding identifies the owning organization, connector instance,
upstream tenant, stable resource ID, revision, purpose and mode. A mirror
records its source checkpoint, policy generation and last successful coverage.
A path or email address is a label. A regrant creates a new generation.
The host chooses a mode per resource.

* **Reference** fetches on demand under current rights.
* **Mirror** reconciles server-side copies and tombstones. Only the source
  advances its canonical revision. Local interpretation is a separate artifact.
* **Bidirectional** records an explicit proposed change and expected upstream
  basis. Concurrent change requires reconciliation. Writeback is an S4 effect.
* **Migration** transfers ownership only after an audited cutover with a final
  source checkpoint and an explicit plan for in-flight commands.

One sync owner advances a checkpoint only after durable application. Replays
of the same source identity and revision cannot repeat business work. On a
gap, rebuild a bounded snapshot before claiming completeness. Never treat
omission in a partial response as deletion. Withdraw stale or unprovable
source rights from reads, search, summaries, prompt assembly, cached panes,
experiments and exports. Retention of restricted evidence conveys no read grant.
Keep simulation inputs pinned while enforcing current access to those inputs.

A peer installation can offer a service, an online resource or a separately
approved replica. Identify both organizations and the delegated actor. Each
host enforces its own policy, budget and receipt. Discovery, connection,
participation and replica possession confer no additional permissions.
A copy grant must cover the entire disclosed partition and history. Its
withdrawal stops future transfers. Do not promise recall of data already sent.

## S9. Applications and evidence

See [workspace references](workspace-references.md) for the read contract,
the distinction between published and simulated outcomes, and the first
desktop implementation.

Use the same S1 operations for legal intake, marketing decisions and research.
Each application supplies domain rules and projections. Record whether evidence
is observed, inferred, simulated or imported. Separate model uncertainty from
a host's spending limit. A recommendation, human decision, live dispatch and
a confirmed destination result are distinct events. A simulator cannot acquire
live dispatch rights through an application version or inherited room state.
A recorded study can be inspected without rerunning it. A new run records its
own input cut, model and program revisions, parameters, resource use and lineage.
