# Collaborative desktop implementation agenda

[Ordered roadmap](roadmap.md) tracks the active phase. The labels below are local to this document.

[Named assistants, room delivery and Runs · II.A–D](room-agents.md) · [Navigation proposal](navigation.md) · [Memory A–C](memory-identity.md) supplies shared identity and indexing for these phases. D–G remain separate decisions. Resume the existing workflow, chat, harness, accounting and replica milestones against the same desktop contract.

[System contract](simmis-spec.md) · [Evidence and differences](reference-review.md) · [Component owners](simmis-map.md) · [Customer rollout](rollout.md)

This is the engineering sequence for the replacement desktop. Customer rollout
is staged separately. Use the names below in issues and reviews to distinguish
desktop phases from rollout phases and the B1–B6 verification checks.

Current [navigation recovery checkpoint](reference-review.md#recovery-checkpoint-after-7014f98) · [A.1 and C/D checkpoint](reference-review.md#a1-and-first-cd-integration--72d21e25-through-1d249520) · [workspace and shell checkpoint](reference-review.md#workspace-and-shell-rehearsal--0b6b522-3c05e60-b71d728) · [Try the demo](desktop-port.md#compare-a-private-room-and-a-shared-memory)

After D5.5 the [local access implementation](relationship-access.md#local-implementation)
covers named membership, separate operator policy, room settings and a
suspended RPC exercise. Continue the [access gates](relationship-access.md#implementation-gates-before-git-synchronization)
with independent teams, private-room invitations, and authenticated transport
and replica tests before Git synchronization.

## What counts as progress

Start from Simmis `f6387a06`, legacy `1431c5a8` and T3 `a5b1bffa`.
The starting two-room demo has a checklist, a last-50 transcript, a two-column
split and one session projection. The catalog and [browser read experiment](browser-replica.md)
are tested separately. Neither is the desktop data path. The [reference review](reference-review.md)
tracks old behaviors and intentional differences. Use its Keep, Change, Later
and Open decisions. Record coverage there instead of maintaining a second
parity count.

The recurring exercise uses fictional data. A reviewer and colleague handle
a new enquiry in Intake. Research is private. The reviewer opens a thread,
a shared procedure and a case document side by side. An agent proposes a
change. A human checks the exact revision and cost. While a reply is delayed,
withdraw one access path and restart. Verify the other path, drafts, audit
trail and settlement through both the UI and a headless client. Reuse the
same shell with a marketing comparison to expose legal-specific assumptions.

## A · Resource and session contracts

1. **Resolve a destination.** Separate resource identity (organization, kind,
   stable ID, branch and optional cut), access path (room, attachment and
   current grant), pane instance and column. A thread adds its root, a
   document adds a page and optional block. A link carries a destination,
   never a credential. Resolve both a saved layout and a deep link before
   and after the roster arrives. Do not render titles or request content
   until admitted. A removed target cannot silently open its replacement.
2. **Install one real shared Memory.** Replace fixed room names with a
   host-owned roster. Create a third room through an authorized operation.
   Restart across creation and recover exactly one room, membership and
   default Memory. Use the [catalog](../runtime/src/is/simm/memory.clj)
   for forward and reverse navigation. Attach Intake's default branch
   read-only in Research. Switch defaults during a pending proposal, then
   detach and reattach. Old grants fail, the pending target stays fixed,
   the original room still works and no path reveals a hidden room.
3. **Own observations.** Subscribe before snapshot, reconcile cursors and
   discard replies from a previous session, grant or request. Two panes may
   share one read at an equivalent authorized basis. Closing the last
   interested view releases it. Pins alone cost no reads. Reconnect preserves
   local edits pending revalidation. Confirmed withdrawal removes affected
   views, context, drafts and pending payloads from use. Retain only the
   opaque receipt reference where authorized. Regrant starts fresh.
   Never claim that a remote withdrawal erases copies already downloaded.
4. **Exercise the boundary.** Use the same named operations through Clojure,
   MCP and the desktop. Compare discoverability, refusal, conflicts and
   receipts under both actors. Lose a reply after commit and inspect it
   from another interface. No extra write, charge or agent run on read.
   Keep server writes. Use bounded projections for mixed visibility and
   reserve lazy snapshots for fully readable partitions including history.

**Exit** is the shared-Memory exercise with a restart, reordered responses
and scoped withdrawal. A pure catalog test alone leaves integration open.

### A.1 · Resource identity and navigation

The local reviewer can create private children and standalone Memories,
attach a read-only path and detach it without deleting data. The next
exercise is a separate direct grant to a second principal with withdrawal
while a file or proposal is open. Require explicit Memory,
branch and generation on proposals before adding writable secondary paths.

At each A.1, C and D checkpoint, have a reviewer trace a legacy user action
from UI through authorization to storage. Compare it against the replacement
and record the exercise or explicit deferral in [reference review](reference-review.md).
Include source installation and addressed speakers in C, and a project type
with a generated form, stable references and server validation in D.

## B · Spindel workspace

Build the shell against A's destinations while the host work proceeds.
The shell owns layout and focus. Each view supplies its body, commands and
optional context. The session owns observations. A business view may use
the whole pane without any room controls.

| Interaction | Acceptance exercise |
|---|---|
| Find and open | Separate searchable, collapsible Teams and Memories trees from global perspectives. Reveal shared and read-only paths. Open in the focused stack or explicitly alongside. Keep keyboard and pointer equivalents, meaningful labels, native links and browser history. |
| Arrange | Give each column ordered tabs, its own selection and width. Open chat, Memory and comparison in three columns. Move a tab by keyboard and drag, pin, duplicate, resize, join and restore. Splitting must not invent an unrelated History tab. Preserve the focused stack and each selection. |
| Keep ownership | Two copies have separate drafts, selections, scroll anchors and reply targets. Moving a pane preserves all four. Closing and reusing a slot rejects old callbacks. A refused close preserves the draft. Detect competing drafts by canonical document across rooms. Check authority separately per path. |
| Update locally | Typing in one composer must not refetch or recompute the adjacent book, transcript or document. Count reads, renders and subscriptions in tests. Dispose the last owner. A hidden call has its own lifetime. |
| Restore | Reload under another actor, then withdraw a pinned pane while a packet is delayed. Heal only invalid destinations and fall back to an authorized view. Never restore microphone, capture or a recording from preferences. |

### Context placement decision

Keep the old footer's ability to compare independent contexts. Give each
pane its own selection and open state. Column geometry owns available space.
Avoid one global inspector that changes whenever focus moves.

* **Split or narrow column** — a collapsible bottom region keeps the full
  document width. Its body scrolls separately. Resizing one leaves its
  neighbor alone. The composer stays reachable.
* **Wide single pane** — try the same content docked on the right when
  there is room for both. Allow a bottom preference. Measure actual pane
  space, including zoom and navigation, before applying it.
* **Phone or short viewport** — try a dismissible sheet. Escape and close
  return focus to the opener. Expanding context must never strand the editor.
* **Long-lived comparisons** — open a referenced resource in a normal pane.
  A temporary preview may be replaced only while clean. Editing keeps it.
  Preview tabs are optional follow-up work.

Run a wide single view, a wide window with narrow splits, a phone and 200%
zoom. Keep members and backlinks open at once. Resize, switch tabs, move,
rotate and return. Check keyboard reachability, text selection, scroll,
drafts, live calls and request counts. Compare footer and side placement
on the same tasks before picking final thresholds. T3's panel and scroll
patterns are references. Its single-thread focus does not decide ownership.

**Exit** is a keyboard and pointer rehearsal with two independent contexts,
three columns and a restored session. Review the actual desktop at this
point before expanding feature work.

## C · Conversation and D · Memory

Proceed independently once a scoped link, observation, receipt and pane
lifetime work end to end. Integrate first on a message linking to an exact
document revision and a proposal linking back to its originating run.

### Next acceptance sequence

Use the [mounted reference review](reference-review.md#mounted-navigation-and-conversation-review--b0c0d7f3)
to exercise complete tasks. Keep the remaining C–G scope below.

1. **Protect thread delivery.** Open the room and two threads side by side.
   Give each root a stable address, draft, reply selection and scroll anchor.
   Post without clicking Reply, then reply to a descendant and cancel that
   override. Verify the actual stored parents, including after paging past
   50 messages, retry and reconnect. Keep private roots out of previews.
2. **Restore section actions.** Put keyboard-accessible plus actions inside
   Teams and Memory, including when empty or filtered. Start at root by
   default. Offer Add child on an eligible parent. Confirm the destination
   and open in the initiating column after acknowledged creation. Keep Room
   in the programming API. Teams is a proposed display label for group work.
3. **Restore the navigator.** Expand two Memories while chat stays visible.
   Keep independent folder expansion, focus, breadcrumbs and path search.
   Search a nested filename before expanding its ancestors. Clear the search
   and recover the tree. Fetch bounded metadata on demand. Verify zero file
   body reads until selection and ignore stale search replies. Show one
   shared Memory with its permitted routes. Revoke one route during a read.
4. **Make documents addressable.** Open two identically named files from
   different folders, reopen one via search and duplicate it in a split.
   Reuse only a matching document in the destination column. Preserve Memory
   identity, generation, access route, path and live or pinned revision.
   Keep draft and scroll state per pane. Restore links after reload, handle
   revoked access and distinguish a missing path from an explicit new file.
5. **Recover content and collaboration.** Verify the selected file occupies
   the pane with its own header and context. Follow a wiki block link from
   chat and back. Exercise the viewer and editing matrix below. Restore
   membership, agent assignments, response policy and usage in team context.
   Compare a human action with the same authorized Clojure and MCP operation.

### Wider acceptance matrix

| Slice | Required exercise |
|---|---|
| C history | Page beyond 50 mixed public and private events. Filter before limiting, preserve order across overlapping pages and restart. Open a thread beside the room, jump to an unloaded parent, return to the previous anchor. Parent previews must not expose private prompts. Preserve message and pixel offset on prepend and tool expansion. Follow only at the live edge. |
| C send | Two humans and an SCI speaker. Complete @mentions and page references without sending on suggestion Enter. Change draft and reply while the first send is pending. Reverse echo and acknowledgement, lose one and reconnect. One canonical message, newer draft intact. Check unread across visible panes, hidden browser and notification preferences. |
| C agents | Stream a turn, collapse tools, copy code, inspect run, cost, context and cancellation. Reconnect mid-tool group. Inspect proposal diff and retained evidence. Distinguish change request and dismissal. Queue, steer and general attachments are additions. Offer them only to capable participants, separate from broadcast. |
| D navigate | Open a folder index or fall back to the folder in the requesting column. Navigate away before resolution. A late reply cannot take focus. Copy a page or block address. Traverse backlinks, tree, search, branch and history at the displayed cut. Show unavailable, loading, empty and denied distinctly where permitted. |
| D edit | Edit the same file twice through different paths. Move a tab during rename. Type past autosave, duplicate the acknowledgement, delete remotely and reopen. Preserve newer text and expose conflict without recreating the file. Include properties, declarations and pending moves. Compare exact source with Rich and Outline round trips. |
| D read | Exercise Geschichte file and historical reads, cold and warm, with eviction, moving head and withdrawal during fill. Reject obsolete results. Test source, Office preview and typed fields before claiming parity. Reproduce a saved table and chart. Bind cell outputs to evaluated source and receipts. |

## Next cross-cutting exercises

These proposed exercises link D (Memory), E (business perspectives) and F
(programmable applications). Keep their existing scope, including Accounting.
Use the [review](reference-review.md#schema-and-workflow-review) and
[interface options](semantic-interfaces.md#resident-desktop-proposal-for-discussion).

The [first CRM and storage probe](schema-probe.md) covers logical roles,
file-backed queries and a divergent Datahike branch. The [installation rehearsal](schema-probe.md#managed-installation-checkpoint)
adds atomic schema publication from a scoped Dvergr resident, historical
discovery and refusal of incompatible changes. The [fresh Memory test](schema-probe.md#fresh-memory-reconstruction)
compares live and rebuilt facts across revisions and forks. Keep legacy import
out of scope. The [desktop checkpoint](reference-review.md#managed-memory-guide-and-campaign-checkpoint)
covers CRM tables, room checklists and nested offline comparisons across
the browser and MCP. Historical reads and flexible views need more work. These exercises
do not supersede the conversation, replication or deployment gates.

1. **Specify the CRM example.** Demonstrate one Person who is both Customer
   and Partner. Resolve shared fields once, distinguish identical labels,
   remove one role and reject a cycle. Include a company with two dated
   relationships. Compare explicit typing and implied membership. Decide
   identity, validation and source ownership before changing persistence.
2. **Compare bindings.** Prototype against the same fixture in isolation.
   Rename a page, change a field label, fork a definition, then read both
   revisions. Verify query parity and measure cost. Inspect and install a
   property from room eval. Reject unauthorized installation and stale plans.
3. **Exercise [one UI language](simmis-spec.md#rendering-and-programming-model).**
   Use the schedule card as the first host-rendered example. Keep a chat
   draft and a second pane open while a check arrives. Verify focus, scroll,
   disclosure state and the absence of duplicate commands. Open the
   same contact as a wiki page, a table row and an agent-authored card. Edit email once and compare with MCP.
   Revoke access during a read. Show an exact archived Scorecard through the
   same table with no edit or execution authority. Verify chat and report
   cells agree and report retry creates no second report.
4. **Install and observe a workflow.** Distinguish saving, inspecting,
   installing, funding and starting. Use the same admission for scheduled
   and interactive work. Restart between execution and filing. Follow a
   nested Run to its source and evidence without exposing private inputs.
5. **Evaluate two candidates.** Repeat synthetic cases under a coordinator.
   Retain failed and successful Attempts, distinguish settlement from grading,
   inspect uncertainty and exclusions, and reconcile child grants after cleanup.
   Retry publication with zero additional execution. Review adoption separately.
   Repeat with a second domain before extracting more abstractions.

## Follow-through

* **E · Business perspectives.** Restore Accounting with real balanced
  postings, correction, exact currency, historical dates and long ledgers.
  Keep compute usage separate. Compare inbox, tasks, schedules and reviews
  locally and globally. Rehearse duplicate mail, intake approval and a
  marketing recommendation without outbound effects.
* **F · Programmable applications.** Render a typed property as a form and
  a saved view. Exercise SCI panes, visualizations, resource cleanup and
  denied effects. Fork a room, reproduce a scored comparison, inspect the
  ancestry and retain a rejection. Preserve human review and headless MCP.
* **G · Collaboration and deployment.** Move a live Jitsi call between
  columns without reconnecting. Revoke one of two screen audiences during
  capture. Test explicit recording, stop and retention. Exercise federation
  and enterprise identity with one scoped connector before wider rollout.

## Checkpoints and handoff

For each slice, identify the reference path, intentional differences and
one negative test before coding. Run the nearest tests, then the integrated
rehearsal. Use independent reviewers at A's authority boundary, B's layout
checkpoint, the C/D integration and before retiring any old path. One traces
legacy behavior through callers and tests. Another checks new ownership,
duplication, regressions and failure recovery. Resolve disagreements against
running behavior. Record the revision, test and remaining gaps in the
[review record](reference-review.md). Update the [inventory](desktop-migration.md)
only when exercised. Keep commits reviewable by behavior.

Run from the repository root with the [desktop prerequisites](desktop-port.md#test).

```sh
./scripts/review-reference.py
(cd runtime && clojure -M:test -m is.simm.desktop.suite)
(cd desktop && clojure -M:test -m is.simm.desktop.test-runner)
./scripts/test-resident-desktop.sh
./scripts/test-replica.sh remote
```

The first command checks inventory only. The last command is an isolated
storage probe. Keep the fictional profile runnable between checkpoints.

## Sandbox checkpoint after programmable views

Keep portable library source and examples in dvergr-sandbox. Dvergr owns
SCI discovery, HTTP policy and execution. Simmis supplies Memory mounts,
proposal review, installed application bindings and UI. After testing
agent-authored views, check a fresh room and an existing project against
the same pinned template. Verify a public fetch, an unavailable helper,
an offline fixture, a Memory change and a reviewed installation. Document
which APIs the host supplies before updating the upstream template or
refreshing the bundled snapshot. Never replace an existing room's code
as part of a template update.
