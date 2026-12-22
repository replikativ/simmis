# Navigation and provenance

[Linking and Obsidian compatibility](linking.md) · Design for milestone I of the [desktop agenda](desktop-agenda.md). See
[S1–S4](simmis-spec.md) and [Memory identity](memory-identity.md).

## What the user navigates

* **Perspectives** answer questions across the organization. Feed, Inbox,
  Proposals, Timelines, Simulations and Accounting are the standard set. See [temporal navigation](temporal-navigation.md).
  Add `?examples=1` to the desktop URL for the Intake, Campaigns and Research profile. This
  presentation choice changes no server permissions. A perspective can
  filter by room or matter. A business object can occur in several views
  without copying its state.
* **Rooms** lead to conversations and work. Use this name for what the
  desktop currently labels Teams. A team is a set of people and agents
  and can use several rooms. Keep the room tree even when team management
  is absent. A grouping parent grants neither access, execution nor funds.
  Show active work, participants, programs, attached Memories and controls
  in room context. Open a thread, message or Run as a specific destination.
* **Memories** lead to durable knowledge. Each new room gets its own native
  Memory. Also permit independently owned Memories. Each Memory appears once
  with its authorized access paths, lazy folders, files and saved views.
  Grouping under another Memory is independent of folders within its Git tree.
  A mount connects a room to a Memory branch. It has a ceiling and a generation.
  A room can use many mounts and a Memory can have many rooms. The default
  mount can differ from the native one and may be unset. Opening an explicit
  path must never follow a later default.
* **Context** explains the focused item. Navigate from a paragraph to the
  message citing it, the execution that produced it, and the revision read by
  that execution. Show evidence only where the viewer can inspect it. A
  manually pasted link is a citation, never proof of authorship. Keep the
  personal REPL here. Preserve the choice of bottom or side docking.
* **Tabs and columns** are personal presentation state. Separate a stable
  resource address, its authorized access path, an optional historical cut
  and focus anchor, and the pane instance holding scroll and draft state.
  Two panes may share a destination and have independent drafts. Back should
  restore the originating pane. A link carries no token, grant or database handle.

## Desktop interaction language

Treat a perspective, a contextual list and a detail pane as three ways to
reach the same object. Keep its identity and decision rules independent
of the entry point. Use these conventions when adding a surface.

| Surface | Question | Workspace review example |
| --- | --- | --- |
| Perspective | What needs my attention across rooms? | Proposals shows open work first, then recent decisions. Inbox highlights mentions and replies. Feed samples recent public activity across accessible rooms. |
| Room or Memory | What relates to this scope? | The room header filters by origin. The Memory picker filters by target. |
| Inline reply | What can I decide here? | Approve a schedule in place or follow a submitted change to its full comparison. |
| Detail pane | What exactly am I deciding? | Compare the retained versions, inspect current state and decide once against the submitted revision. |
| Context | How did this happen? | Runs lead to messages, tools, costs and evidence. |

Use one link destination and one row component across entry points. Put
the object name first, origin and author second, and status at the trailing
edge. Navigation badges count pending work. Label progress separately,
such as “1 of 6 checks used”. Keep the primary action visible. A user
can open a link alongside with Shift-click. Preserve ordinary browser
navigation where the target has a URL.

### Moving and sharing tabs

Drag a tab to a gap in a tab strip to insert it. The blue line marks
the gap. Within a pane, reordering keeps the selected tab. Dropping on
the body of another pane appends and activates the tab there. Existing
tabs remain in their pane. Empty panes close. With fewer than three panes
and another tab left in the source, drag to the outer left or right edge
below the tab strip to split off a pane. Escape cancels a drag.

Right-click the tab or press Shift+F10 on its title for the same placement
choices, including direct moves to numbered panes. Touch users can use
the ellipsis. Duplicate opens another instance of a room or Memory tab
with its own draft. Copy link shares the destination and any explicit
revision or anchor, omitting the local copy number. The recipient still
needs access. Pin prevents accidental closure while leaving the tab movable.
It has no effect on revision selection or access.

Only the drop indicator tracks dragging. On drop, make a single layout
change. A visible tab owns its editor, draft and transcript anchor even
when its column number changes. Preserve active editor selections during
a move. Revalidate restored layouts against current access.

For future secondary actions, use a trailing overflow menu with the same
commands on keyboard focus, pointer hover and touch. Hover can preview
local metadata. It must never be the only way to discover a decision,
trigger provider work or fetch a whole file. A right-click menu should
reuse the same actions. Keep these conventions small until a second
surface needs a shared control.

**Version labels.** Base and submitted are frozen. Adopted points at the
commit written to the target. Main and the originating workspace can
move independently. A closed workspace leaves a reviewable submission.
A changed base requires explicit approval against the new head. Refuse it
if any submitted file changed or graph checks fail. Browsing and comparing never change
the selected decision target. See [review scope and limits](room-agents.md#workspace-review).

## Project names and settings (D5.5)

A room and its project Memory start with the same display name. Find either
by searching for either name. Hover or keyboard focus highlights the pair
using the native relationship even when another attachment is the default.
The sidebar shows the short name. A matching Memory tab and its accessible
link name add `· Memory`. Room context marks **Project**, **Default** and
**Read only** independently. Private **My assistants** is per account.

The [directory](../runtime/resident/is/simm/desktop/directory.clj) records
a rename as a change to a Memory title. The room name, stable IDs, links,
generation, branches, revisions and agent grants stay intact. A change
to a shared title is visible to authorized readers. Only paths returned
by the server participate in search or highlighting.

The account button opens personal preferences at `?workspace=settings`.
Authorized users see separate organization and system icons in the sidebar
footer. The room and Memory header icons address the current resource.
A room link such as `?workspace=room.studio!settings` follows the room ID.
A Memory link such as `?workspace=memory.studio.team.8!settings` follows
the Team room Memory through attachment generation 8 in Research studio.
A detach closes that view even if the actor owns another path to the same
Memory. Opening settings alone requires no document subscription.

The desktop, MCP
and Clojure use the same [operations](../runtime/resident/is/simm/desktop/operations.clj).
Read `simmis_rooms` for the actor's directory and settings. An authorized
manager can call `simmis_rename-memory` with a fresh UUID `command`, a
`memory` ID, a nonblank `title` of at most 80 characters and the current
directory version as `basis`. Retry an interrupted submission with the
same command and payload. A stale version requires reading the directory
again. The server checks authority on every request.

| Scope | Current control | Authority |
|---|---|---|
| Personal | Display name and local appearance | Signed-in actor, with appearance saved in that browser's layout |
| Organization | Shared team membership and account suspension at `?workspace=organization` | Organization administration in the local profile. The roster is independent of operator status. |
| Room | Participants and budget in context, assignments, mounts and direct membership in [room settings](relationship-access.md#local-implementation) | Each operation checks the acting participant. A grouping parent conveys no rights or funds. |
| Memory | Inspect visible attachments and rename a managed Memory through its own path | Check the room path, grant and attachment generation. Renaming requires the directory owner with administration of team and studio. Personal projects stay outside that catalog. |
| System | At `?workspace=system`, read the pinned template origin and commit for new projects, pause or resume membership grants | Explicit host operator. The demo binds this role to the reviewer. No browser control changes the trusted source. |

The previous [personal](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/settings.cljc)
and [admin](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/admin.cljc) panels also
covered provider configuration, budgets, accounts and integrations. Keep
[room](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/room_settings.cljc) and
[Memory](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/kb_settings.cljc) decisions
scoped to their resource. Future account management, credential references
and Git remote synchronization need their own authorized operations.
Never include provider credentials in the settings projection. Dvergr
continues to enforce funding and execution limits.

## Milestone I checkpoint

The desktop routes a block by UUID and a hint path in the selected Memory.
An optional Geschichte revision pins both source and graph. The two read
operations also accept a Datahike commit or as-of time, resolved to that
revision. See [the selectors and Datalog examples](linking.md#reopen-the-evidence-at-a-publication).

Messages open around an admitted public cursor, threads open by root, and
private evaluations open by command ID for the current actor. A saved
evaluation records the source Memory, grant generation, path, revision and
unit it actually ran. Reopening this source requires a matching route.
The desktop does not infer authorship from links, maintain a reverse index
of room activity across stores, or reconstruct historical permissions.

Keep follow-up work separate. Check a real shared vault with an Obsidian
client, add reviewed Git import and external renames, and measure cold
directory and history access. The synthetic [index check](linking.md#index-size-check)
covers lookup only. Carry these cases into the model-backed room and
workflow exercises before changing the default branch.

## Where the data lives today

| Question | Current authority and lookup |
|---|---|
| What can I open? | Host admission, membership and directory. The studio host reconstructs its catalog by folding Datahike journal rows (`:desk/workflow`, `:desk/slot`, EDN `:desk/event`). `directory/describe` projects visible rooms and owned resources. `memory/paths` intersects grants and mount ceilings. |
| Where is the conversation? | Room-local Dvergr Datahike database. Resolve `:room/slug`, then `:message/chat`, `:message/id`, `:message/to` and `:message/thread-root-id`. Fetch bounded public windows around an admitted UUID. |
| What did that file mean at the time? | Separate Geschichte/Datahike store per Memory. The Git commit selects the tree and `:kg/cut` selects the matching index. `:kg/id`, `:kg/parent`, `:kg/file`, `:kg/destination` and `:kg/source` are UUID or string values, not native entity refs. Managed business rows have their own trusted schema. |
| What ran? | Private notebook receipts are scoped by actor and room. Workflow Runs, funding and review evidence have their own owners. A shared activity summary does not authorize a private receipt. |
| Where did I leave off? | Actor-scoped desktop layout and live pane state. Pins and URLs are preferences that must be revalidated. |

The old alpha created a project for both Add Team and Add Memory. The new
host separates these commands. Preserve the old convenience of a preselected
parent and opening a new resource in the active column.

## What Datahike could project

Run the [executable probe](../runtime/examples/is/simm/desktop/navigation_probe.clj)
from `runtime` with `clojure -M:examples -m is.simm.desktop.navigation-probe`.
It uses real directory changes, admission and a disposable schema. Each
immutable input database represents **one organization, viewer and policy
snapshot**. Production does not yet persist these attributes. Keep the journal
as the sole writer. If needed, materialize a rebuildable index at a recorded
journal position. Do not store all viewers' effective rights on a shared mount.
A native Datahike ref belongs to one db. Use scoped public IDs between stores.

```clojure
;; All paths to a Memory, one row for each allowed operation.
(d/q '[:find ?room ?generation ?right
       :in $ ?memory
       :where [?m :memory/id ?memory]
              [?a :mount/memory ?m] [?a :mount/room ?r]
              [?r :room/id ?room] [?a :mount/generation ?generation]
              [?a :mount/right ?right]]
     admitted-directory "team")

;; Actual Memory index. Source UUID and offsets locate each matching occurrence.
(d/q '[:find ?path ?source ?from
       :in $ ?block
       :where [?e :kg/destination ?block] [?e :kg/file ?path]
              [?e :kg/source ?source] [?e :kg/from ?from]]
     memory-at-cut block-uuid)
```

The fixture makes Intake a child of Team. Its own Memory survives choosing
Team's Memory as the default. Team retains read, propose and decide through
generation 1. Intake has only read through generation 4. A colleague with
Team access sees neither the Intake child nor its route. Detaching and
reattaching yields generation 5, clears default status and refuses a
generation 4 command. The projected rights refer to Memory operations,
not blanket permission for every command.

## Integration rules

Use small authorized projections for the rail. Open a file or a bounded
message window on demand. Resolve anchors first at the selected cut. If the
target no longer exists or access was withdrawn, show an unavailable state.
Do not retry through another grant. Reverse indexes may contain candidate
IDs only. Resolve both endpoints before exposing labels, counts or snippets.
Recheck current permissions even for a historical read. Preserve separate
basis values per store. There is no global transaction timestamp.

Before landing, exercise I (navigation and provenance), II (model-backed room
work, intervention and accounting) and III (inspect, install, fund, run,
recover and review a workflow) on the same fictional case through UI and MCP.
Preserve the then-current main tip on an archive branch. Check for changes
since the reviewed base. The observed main tree at 522c1faf equals the
collaborative checkpoint at 1431c5a8, although their histories differ.
Replay the later changes onto that verified base for a normal reviewed PR.
Archiving a branch alone does not remove the old application files from main.
Inventory entrypoints and dependencies before retiring them.

## Conversation, attention and history

### Shipped interaction rules

* A message shows author, time, text, references and any review requiring
  attention. Keep copy, reply and thread navigation as small labelled icons.
  Reveal them on hover or keyboard focus and keep them available on touch.
* The composer names the intended recipient. Type `@` for the roster, or
  `/` for commands. A leading agent mention can start a funded Run. Multiple
  mentions and thread replies stay conversational. Keep an explicit local
  post option when the default would send a direct request.
* Only active work gets a control beside the room title. Show who is working
  and allow Stop. Keep draft text and review near the originating message.
  Keep technical receipts, provider, usage and settlement in Activity → Runs.
* The [inline interaction contract](simmis-spec.md#from-a-reply-to-an-interactive-view)
  keeps schedule review, controls and the latest result on the proposing
  reply. New observations also appear in the thread. The same schedule
  remains accessible in Activity after the conversation moves on.
* In [Activity](execution-lifetimes.md), separate execution from standing
  programs and review obligations. Automations describes installed programs
  and timer plans. Waiting links to decisions that can outlive a Run. Select
  filters per pane and keep the conversation and composer in place.
* Room context answers who is here, what is running, what remains in the
  budget and which Memories are attached. Room settings holds the shared
  provider default, per-agent overrides, participation, instructions and
  workspace reset. Changing a default affects future requests only.
* Share the [simm.is](https://simm.is/) typography. Reserve Space Grotesk
  for the wordmark. Use IBM Plex Sans for text and controls, semibold
  with normal letter spacing for headings, tabular figures for
  comparisons and monospace for code. Serve the variable Latin fonts from
  the desktop with their [licenses](../desktop/fonts/LICENSE.txt). Keep
  system fallbacks for other scripts.
* In analytical views, draw recorded transitions. A selected particle has
  a continuous path with a marker at each grading step and a text equivalent
  above it. Keep the other paths still and faint. Avoid decorative motion
  or extra branches that might be mistaken for measured trajectories.
* Use neutral surfaces for resting controls, avatars, records and completed
  Runs. Reserve blue for selection and keyboard focus. State changes must
  also have a text label or a distinct shape. Never assign each agent a
  permanent color.
* Design icon previews around the next question a person will ask. Give
  every icon an accessible action name. On hover or keyboard focus, show
  the destination, relevant current state and what activation will do.
  Keep explanations short and specific to the active room. Text remains
  visible for consequential decisions. Essential actions must work by
  click, keyboard and touch without requiring hover.
* A tooltip explains one action. A preview containing choices is an
  interactive region. Allow moving the pointer into it, tabbing through
  links and keeping it open with a click or tap. Escape and outside clicks
  dismiss it. Position previews within the viewport even in narrow panes.
  Use [progressive disclosure](#progressive-disclosure) for controls,
  resources and agent-authored views.
* The room proposal icon shows the pending count and previews the same
  review cards as Proposals, including decisions. Selecting a card opens
  that exact submission. In a thread the back arrow opens its room.
  Reserve “Latest” for jumping from a historical window to live messages.
* Settings share a compact heading, labeled rows and expandable sections.
  Use a labeled icon with a tooltip for familiar actions such as Back,
  Pause and Inspect. Keep text for access levels and review decisions.
  Show the room's Memories before agent configuration. Expand one agent
  to edit it. Advanced holds the room default model and installed template.
* A subtle blue tint indicates a temporary relationship. Hover or focus a
  resolved chat citation to locate the deepest visible match in the Memory
  tree, falling back to its folder or Memory. Compare complete path segments.
  Keep highlighting local. Do not expand, scroll, select or change revisions.
  The highlighted path is a location hint. A settled preview preserves the
  cited revision. Unavailable grants must hide the link.

### Progressive disclosure

Use the smallest surface that answers the next likely question. A visible
label that already answers it needs no additional explanation.

1. **Hint.** Name the action and explain its scope or effect. Use existing
   data for room and Memory names, attachment rights, account and settings
   scope, and the role or handle behind an avatar. Online shows the desktop
   origin and time of the last successful observation. That time measures
   freshness. Long polling makes it unsuitable for estimating latency.
2. **Preview.** Let people recognize a destination before leaving their
   place. For an internal link show a heading, a short excerpt or selected
   schema fields, and the source when available. Show the referenced
   message for a thread. Show pending decisions on the proposal icon.
   Use a neutral, viewport-bounded surface. A plain preview has no nested
   links. Only a deliberately interactive region gets focusable choices.
3. **Inspector or destination.** A click opens the actual document, room,
   thread, review or settings view. Keep editing, consequential actions and
   authoritative history there. Touch users must have a direct way in.

Place previews across the direction of travel. In a vertical navigation
or file list, wait for 400 ms of stillness and align the preview with the
row just beyond the right edge of the entire column, including nested
folders. Keep it within the viewport. A file list may use its left side
when space is tight. Omit the popup if neither side fits. Keep all rows
clickable. Moving to another row dismisses the previous preview immediately.
Allow crossing the gap into the preview. For inline links and horizontal
toolbars, prefer below the target and flip above when needed.

Desktop-owned hints and links share one delegated preview surface. After
the dwell (340 ms for inline links) or a brief keyboard focus delay, reuse the visible
projection or make one authorized read for a resolved internal target.
Cancel on departure, scroll, navigation or session loss. Escape dismisses
without navigating. Never send hover telemetry, prefetch a tree, contact
external sites, call a model, run code or submit a command on hover.

The host checks the same actor and attachment generation as opening the
link. Preserve block identity, fragment and historical revision. An absent
target stays unavailable. Keep at most 24 pinned excerpts in memory,
scoped to the current desktop and cleared on navigation or access changes.
Live links read current data. Return plain text with at most 90 title,
280 excerpt and 130 source characters plus truncation marks. A rendered
preview may show fewer lines. Do not use an excerpt as a basis for edits.

### History and workspace references

[History](workspace-references.md) includes a room selector, source-specific
lists, a per-Memory ancestry graph and links to exact evidence. The wider
design below also covers cross-room aggregation and simulation lineage.

Use the same destinations from the room, file and organization. Keep
three distinct questions, with one inspector for each selected object.

| Question | Default view | Relationships |
| --- | --- | --- |
| What is happening now? | Active speakers under the title. Expand a speaker into the room's Run tree. | Parent and child Runs use explicit Dvergr containment. Handoffs and quoted messages are lateral links. |
| What happened? | A bounded activity timeline scoped to the current room, Memory or organization. Filter by actor, object and event kind. | Trigger, Run, reply, proposed change, decision, adoption and resulting revision. |
| How did this version arise? | An ancestry graph opened from a revision, proposal or experiment. | Geschichte parents, workspace base and submission, adopted target, simulation lineage and rejected alternatives. |

Start with the alpha's [Run tree](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/run_history.cljc),
[Run inspector](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/run_inspector.cljc)
and [commit navigation](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/history_subway.cljc).
Preserve missing-parent indicators, scoped drilldown and day grouping.
Do not infer a parent from adjacent times, participant names or a shared
budget. A reviewed file can have several causal links. A resampled particle
is not a Git commit. Separate these edge types in the projection.

First implement a read-only room slice with stable links, pagination in
both directions and an anchored return from the inspector. Use each
store's own cursor and a stable tie-breaker. A timestamp orders display,
not causality. Pin exact historical content by revision or Datahike commit
when available. Label as-of reconstructions. Recheck access on reads
and jumps, including after reconnection. With an inaccessible parent,
omit its identity. Keep rejected evidence navigable after closing a fork.

Acceptance example — ask Mira for a change, follow the request to its
Run and submitted file, reject it, revise it in a new Run, adopt that
proposal and follow the adopted revision back to both decisions. Repeat
with the first parent outside the visible window, then with access revoked.
Opening any step must be passive. Play, resume, fork and replay require
distinct commands with a visible target and authority.

### Perspectives and source integrations

The examples profile adds the Team room enquiry journal to Timelines. Inbox should collect actionable
items and their source links. Proposals owns pending changes. Package
Intake as a law-firm workflow. Campaigns and its Research comparisons are available in the examples profile. Consolidate their shared comparison, lineage and review surfaces
under Experiments when a second domain uses them. Keep client vocabulary
in the installed application.

Try one inbound Briefkasten mailbox before adding chat bridges. Preserve
source identity, external message and thread IDs, deduplication, actor
mapping and a local receipt. Map each source to a specific room or inbox
under explicit access rules. An imported post must never impersonate a
local user or automatically authorize a paid Run, external reply or file
disclosure. Keep outbound publication separately authorized. Telegram
and Slack can later exercise the same contract.

## Global search

Typing below the wordmark narrows the visible directory locally. Enter opens
Search. A matching perspective is a local shortcut. The desktop, REPL
and MCP use the same server operation for data results.

```clojure
(ops/invoke! host actor :search {:query "in:studio type:file outreach"})
(ops/invoke! host actor :search {:query "from:@mira type:message"})
```

Search accepts literal word prefixes together. Use one of each qualifier.
`in:` matches a room or Memory title substring or exact ID, `from:` an
author/handle prefix, and `type:` one of room, memory, file, message, run,
proposal. A word or author is required. Continue with the same query and
the returned `next` as `offset`. Each page examines at most eight sources
from the current directory, deduplicating shared Memories. A change in
membership or titles can change pagination. Start again after a change.

The server admits each source before querying. Dvergr's Scriptum adapter
ranks within each source. For message text the server inspects the first
13 ranked hits against the shared timeline and optional author. If a full
page contains excluded hits, it reranks with the exact eligible entity set
to recover displaced results. This fallback and author-only browsing still
enumerate timeline IDs. Large-room benchmarks remain open. Only the latest 30 model Run summaries and the existing
review queue are searched. There are up to 12 file and 12 message hits
per source. An unavailable index is distinct from zero matches.

Memory writes publish a searchable path and text with the knowledge graph
and Geschichte HEAD. Scriptum holds the text under a secondary-only field.
The primary indexes hold the content hash. Snippets come from that generation.
Where the first term falls in a named block the result carries its UUID.
Links normally follow live files. For provenance pair the returned revision
with path and block. Search targets the published head. Drafts, arbitrary
other branches and historical full-text queries are outside this operation.

For snapshot-bound Scriptum queries and Datalog joins in an assignment,
see [Memory read boundaries and examples](room-agents.md#joining-full-text-candidates-to-published-data).

## Navigating long conversations

The left rail represents the loaded message window in one pane. Up to twelve
evenly spaced marks preview the author, time and an excerpt on hover or focus.
The selected mark follows the top visible message while reading history and
the last message at the live edge. In narrow or short panes the rail disappears.
Jump to latest stays available when scrolled up. Its count measures arrivals
since leaving the live edge while that boundary remains loaded. An older
page with a forward cursor only promises newer messages. Neither indicator
is a durable unread receipt. Local scrolling and previews use no model or RPC.

### Longer-term design

For room-wide navigation, start with a date picker backed by indexed time
ranges and stable message anchors. Load a bounded window on selection.
Preserve the return position. A quiet month can open directly to a few
posts while a busy day may need several groups.

Reuse the [digest and knowledge design](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/conversation-digests-and-knowledge.md).
An optional funded workflow can summarize closed groups of original messages
and then groups of digests. Bound each input by count and tokens. Store exact
source revisions, coverage and citations. Recompute affected ancestors when
sources change. Derive calendar labels separately so a summary spanning a
month boundary cannot silently claim coverage of either month.

Show saved headlines when available and fall back to dates and excerpts.
Search can rank digests alongside original posts and linked wiki entities,
then follow citations to verify a claim. Keep original messages independently
searchable and eligible for wiki maintenance even when a digest missed them.
Opening a group, scrolling or searching must never trigger inference.
