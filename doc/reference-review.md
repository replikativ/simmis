# What the replacement must account for

[Desktop implementation agenda](desktop-agenda.md) · [Component map](simmis-map.md) · [Current desktop](desktop-migration.md) · [Rollout](rollout.md)

## Review method

Use this record when planning a slice, before removing an old path and before
switching the default desktop. Keep the [specification](simmis-spec.md) authoritative
for the intended behavior. The old implementation supplies evidence about what
people could do. Preserve outcomes even when the owner or architecture changes.

1. Start with `scripts/review-reference.py`. It checks every original view name
   against the component map. Use `--files` for the full reference file list and
   `--find 'knowledge.bases|memory.owner|memory.policy'` to search both trees.
   Use the original terms as well as the proposed names. Follow callers into
   services, agent code, RPC, resources and tests. Check the actual mounted path.
2. Have an independent reviewer trace the old task from entry point to durable
   effect and back to the user. Ask another reviewer at broad checkpoints to
   check the new implementation against S1–S9, including what a headless agent
   can observe and change. Reconcile contradictory evidence against the code.
3. For each behavior record the original evidence, decision, replacement owner,
   and an exercise below. Mark uncertain or disconnected paths explicitly.
   **Keep** describes an obligation. **Change** records an intentional difference.
   **Later** preserves scope without blocking earlier slices. **Open** needs a
   decision before relying on the behavior.
4. To close a row, link the replacement test or reproducible human walkthrough
   and revision, and update the [capability inventory](desktop-migration.md#capability-inventory).
   Exercise failure and recovery as well as success. Document accepted losses
   before deleting the last working implementation. Leave gaps visible.

## First comparison

Reference `1431c5a`, replacement `7eb2ab1`. Three independent static reviews
covered Memory, team interaction, and the shell and business perspectives.
The inventory spans 528 source files, 578 test-tree files, 98 example files,
73 resources, 30 scripts, 9 public files and 8 extension files. It counts all
44 view entry points. These counts measure search scope only. No end-to-end
parity is certified here. The [attachment tests](../runtime/test/is/simm/memory_test.clj) now cover
default changes, visibility, branch selection and path revocation in isolation.
The integrated exercises below remain outstanding.

### Room and Memory ownership · S1–4

The [older KB model](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/knowledge_bases.clj) had multiple
access paths. The [later file authority tests](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/authority/memory_remote_test.clj)
exercise an owned default. The [prototype](../runtime/resident/is/simm/desktop/operations.clj)
offers a room checklist. Combining many-to-many sharing with Geschichte
revision identity is a deliberate design change.

| Decision and evidence | Replacement exercise |
|---|---|
| **Keep** room sharing and read-only markers. **Change** to one file-backed Memory identity. **Open** direct person-to-person sharing without a room. | Give A and B distinct defaults. Attach A’s default read-only to B. Show both navigation directions only where discoverable. Change B’s default while editing. Neither a retry nor a draft can migrate. Remove the B attachment and keep A usable. |
| **Keep** [coordinated creation](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/model/knowledge_rooms_integration_test.clj). | Interrupt installation before publication and lose the final reply. Reconcile one room, default attachment, membership and messages. Creating a Memory alone starts no funded agent. |
| **Keep** [agent targets](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/agents/memory_policy_test.clj), [receipts](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/agents/memory_write_test.clj) and [link scope](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/agents/memory_links_test.clj). | Repeat a write through Clojure, MCP and UI. Distinguish trunk, proposal and child world. Recover an uncertain outcome. A pending branch link must not appear as an adopted revision. |
| **Keep** [subscription identity](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/runtimes/owned_memory_changes_test.clj) and [metadata demand](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/web/desktop/memory_metadata_test.cljc). | Replace a target with byte-identical content during subscription setup. Regrant after withdrawal and discard late results. Missing data and unrequested data render differently. |
| **Keep** [drafts](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/web/desktop/memory_actions_test.cljs) and [editing](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/web/desktop/memory_editor_test.clj). | Duplicate a pane, save in one, type further, move it, then deliver an old acknowledgement. Preserve both drafts, the receipt and any conflict. |
| **Later** [saved reports](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/web/desktop/memory_saved_views_test.cljc), [cells](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/web/desktop/memory_cells_test.clj), selective Office corrections and [knowledge processing](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/model/knowledge_processing_test.clj). | Reproduce the report from saved source, show changed inputs, preserve untouched source on correction and retain pending ingestion evidence until a decision. |

### Outside the shell · S2, S4, S5, S8, S9

| Decision and evidence | Replacement exercise |
|---|---|
| **Keep** distinct capabilities for [MCP](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/runtimes/mcp.clj) reads, work and worker control. **Change** to a shared operation catalog. | Compare available tools and results against Clojure and UI for each role. Read historical Attempt evidence separately from current workspace files. Test [workspace export](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/scripts/mcp_workspace.py) as an explicit capability. No need to preserve old tool names. |
| **Keep** durable [scheduled occurrences](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/ops/owned_schedule_occurrences_test.clj) and [worker reconciliation](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/ops/worker_recovery_test.clj). | Restart after admission or ambiguous dispatch. Recover the original selection and allowance once. Expiry alone cannot demonstrate that physical work stopped or return its funding. |
| **Later** [browser capture](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/extension/service-worker.js), mail, Git and other source adapters. | Separate manual capture from automatic collection. Demonstrate source identity, consent, duplicate delivery and withdrawal before enabling a connector. Web capture is distinct from legal enquiry intake. |
| **Keep** [shipped workflow definitions](https://github.com/replikativ/simmis/tree/522c1faf18ca6185ee07525718a64a9bd31121f4/resources/is/simm/workflows) and [evaluation fixtures](https://github.com/replikativ/simmis/tree/522c1faf18ca6185ee07525718a64a9bd31121f4/examples/workflows) as references. | Trace one marketing evaluation from case to checker and retained result. The [legal benchmark](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/examples/workflows/legal-matter-normalized/README.md) supplies checker components only. Test a working intake flow independently. |

### Team, conversation and media · S1–4, S6

The [new team pane](../desktop/src/is/simm/desktop/team.cljs) has real posting
and replay. The host supplies the last 50 messages with author, ID and text.
A new root on each send does not exercise threaded discussion.

| Decision and evidence | Replacement exercise |
|---|---|
| **Keep** [workspace creation](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/workspace_creation.cljs), [personal rooms](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/personal_rooms.clj) and [room assignments](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/room_settings.cljc). | Put the same agent in two rooms with distinct roles and response policies. Change model mid-delivery. Assignment cannot create funding or start a schedule. |
| **Keep** [dispatch](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/agents/dispatch_test.clj) and [failed join isolation](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/agents/join_failure_isolation_test.clj). | Resolve room-local mentions and reject ambiguous handles. Exercise always, mention and manual policies. Preserve the human post if nobody wakes. One unavailable agent must not silence the rest. Keep failures in the correct thread. |
| **Keep** [transcript context](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/chat_history_test.cljs), [notifications](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/message_notify_broadcast.clj) and [session isolation](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/web/desktop/roster_notify_epoch_test.cljs). | Follow a reply outside the loaded window, load its ancestor and return to the unread anchor. Exercise all, mentions and muted. Avoid duplicate notices for the sender or visible room. Never project private prompts. |
| **Keep** [typed messages](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/chat.cljc) and [run actions](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/run_actions.cljs). | Open a proposal, result, capture or digest from its conversation. Inspect related runs, grouped tools, approvals and cost. Cancel or promote through the same operation as MCP. Dedicated steering and general uploads need new evidence. Voice playback alone proves neither. |
| **Later** [Jitsi and column lifetime](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/columns.cljc). **Change** to explicit rejoin. | Move the host column, then transfer the call between columns. Check exactly one live connection and visible leave control. Restoring the layout must not request a meeting automatically. The old static participant and recordings labels prove no live roster. |
| **Later** [time-windowed grants](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/screen_grants.clj), [historical descriptions](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/runtimes/screen_history_test.clj) and [delivery](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/web/desktop/screen_delivery_test.cljs). **Open** personal mirroring and history retention policy. | The old path automatically included a personal room and allowed replay of closed windows. Require separate choices for recording and audiences. Exercise stopping future delivery, withdrawing historical access and deleting retained content independently. |
| **Keep** [authenticated media behavior](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/runtimes/workspace_media_wire_test.clj). | Seek after a permission change, verify exact revision, HEAD, ETag and unsatisfiable ranges, and reopen an Office preview from a long-lived tab. |

### Workspace and business perspectives · S3–7

| Decision and evidence | Replacement exercise |
|---|---|
| **Keep** [resource routes](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/routes.cljc) and [tab healing](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/web/desktop/tab_heal_test.cljc). **Open** number of simultaneous columns. | Open in place, a new tab and another column. Round-trip a block or thread link without encoding the pane instance. Preserve world and work selectors through restore before and after roster arrival. The [current layout](../desktop/src/is/simm/desktop/layout.cljc) has two visible panes and fixed room IDs. |
| **Keep** [Tasks](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/ops/tasks.clj), [Feed](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/ops/feed.clj) and [cross-room refresh](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/perspectives_sync.cljs). | Mix typed pages, dispatches and proposals. Include unassigned work in the legacy personal filter or explicitly relabel. File once and see one transition everywhere. Reconnect with a changed filter and less access. The intake queue covers only its own workflow. |
| **Keep** [global books](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/ops/accounting_report.clj), [team reports](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/ops/book_report.clj) and [governed book branches](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/ops/book_fork_test.clj). | Restore Accounting independently of agent wallets. Show unavailable books and orphan postings. Exercise all five report modes, per-commodity precision, report period and transaction cut. Label live versus historical totals. Drill into a run only with unambiguous provenance. Reject a booking off trunk and recheck the governor on adoption. |
| **Keep** [SCI blocks](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/block_editor.cljs), [widget actions](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/widget_sandbox.cljs) and [cell receipts](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/memory_cells.cljc). **Change** by extending to programmable tabs later. | Rendering cannot write. Recheck viewer authority for an explicit action, roll back a refused prediction, distinguish schema changes from value edits and disconnect stale output. The old widget used RPC. The [sandbox panel](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/sandbox_panel.cljc) was an inspector. |
| **Keep** [scoped time](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/db_signal.cljc), [history graph](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/history_subway.cljc) and [partial review](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/ops/run_world_proposals_test.clj). **Later** global timeline. | Freeze one resource while another stays live. Distinguish transaction times from commit ancestry and label unknown authors. Accept one component and reject another. Hold the world through the last decision. Missing evidence or settlement failure leaves recoverable work. The current intake journal covers decisions only. |
| **Keep** [workflow setup](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/workflow_setup.cljs), [attempt costs](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/attempt_board_test.clj) and [comparisons](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/leaderboard.cljc). | Confirm exact source, model origin, finite funding and cadence. Distinguish unknown, list and paid cost. Report paired comparisons, uncertainty and exclusions. Restart between execution and publication without repeating the run. A recorded campaign does not demonstrate live execution. |

## Desktop planning checkpoint · f6387a06

Three independent static reviews compared the shell, chat and Memory with
the [desktop agenda](desktop-agenda.md). The 44-view inventory passed.
These are acceptance obligations, not completed features.

| Evidence found outside the primary view | Decision and exercise |
|---|---|
| [Column footer and live hosts](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/columns.cljc), [tab healing](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/tab_heal.cljc) | **Keep** independent bottom panels. **Change** placement according to available pane space. Exercise two contexts, reorder and restore. The old wiki outline placeholder provides no evidence of a working outline in the footer. |
| [History tests](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/chat_history_test.cljs), [render contract](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/chat_render_contract_test.clj), [proposals](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/chat_proposal_test.clj) | **Keep** passive viewing, scoped parent previews and stale-diff protection. **Change** full-history reconstruction to bounded authorized reads. Exercise C history with mixed visibility. |
| [Report navigation](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/memory_report_navigation_test.cljs), [editing](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/web/desktop/memory_actions_test.cljs), [draft protection](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/web/desktop/memory_edit_owners_test.cljc) | **Keep** request ownership across moves and dirty edits in multiple representations. **Change** room-local conflict checks to canonical document checks across authorized paths. Exercise D navigate and edit. |
| T3 at `a5b1bffa`, `apps/web/src/hooks/useRightPanelSheetLayout.ts`, `packages/client-runtime/src/work-log/scrollAnchor.ts` and `docs/user/composer.md` | **Change** window-based fitting to pane-based fitting. Test anchor stability on prepend and expansion. **Later** optional previews, queueing and steering. |

### First pane ownership check · 5fea75f

[Session tests](../desktop/test/is/simm/desktop/session_test.clj) cover refused
close, moves, roster removal, text changes, a reused pane slot and an old
command reply. The release build and isolated desktop rehearsal passed before
and after restart. The browser exercises duplicate drafts and moves. The late
reply and partial roster loss are simulated in the pure tests. Shared document
conflicts, pending payload removal on partial withdrawal and accessible context
placement remain open.

### Workspace and shell rehearsal · 0b6b522, 3c05e60, b71d728

The [host rehearsal](../runtime/test/is/simm/desktop/intake_test.clj) drops
a committed detach acknowledgement. Private links become unavailable while
the directory owner is fenced. Reopening restores the durable version and
recognizes a retry. The native team path remains available. The authority
review also found that admin receipts needed a studio route and shutdown
had to await private room startup. The registry now joins each installation
before returning control to the HTTP handler and drains owners on exit.

The [browser rehearsal](../desktop/test/browser.cjs) creates a private room,
replays its creation through MCP, verifies colleague exclusion, attaches the
team checklist, changes the default, detaches a pin and tries the old grant
after reattachment. It checks three independent stacks, restored contexts,
column moves with a selected text range, separate footer heights, wide docking,
a narrow menu and Escape. The [session tests](../desktop/test/is/simm/desktop/session_test.clj)
check identity reuse for unchanged Spindel items during typing. The final
static review reported no further demo blocker.

**Still open.** The local roster has two actors and fixed private ownership.
A shared path grants a read only to someone who can already read both rooms.
General delegation and cross-organization sharing require a policy and grant
lifecycle beyond this fixture. Checklist commands always target the native
room. File identity across edits, inactive scroll restoration, real message
windows, mixed visibility and lazy snapshots in the desktop remain separate
acceptance cases. No old UI path was retired.

## A.1 · Room creation and Memory ownership

Two independent source reviews compared the replacement with legacy Simmis.

* **Keep** the separate owned, directly shared and room-granted paths in
  [knowledge bases](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/knowledge_bases.clj). Folder nesting
  and typed blocks do not establish a general parent relation between stores.
  Mounting an independent Memory is an extension. New private rooms have
  separate native Memory IDs. Their checklist still lives in the source room.
* **Change** room grouping to an explicit navigation parent. Legacy
  [groups](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/rooms.clj) suppressed implicit Dvergr parents.
  Keep worlds, access and budgets independent.
* **Recover in C** the reviewed [starter bundle](../starter/is/simm/documents/starter_bundle.clj)
  and [initialization](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/documents/profile.clj) provenance.
  Preserve edits and deletions on reopen. Importing source must not execute it.
  Require a verified source when installing a dependent program. Compare
  [agent dispatch](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj) for room-local mentions,
  response policy, unavailable agents and accidental broadcast.
* **Recover in D** [file operations](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/memory_remote.cljc),
  Markdown at any path, durable page and block references, and multiple
  [declarations](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/memory_declarations.cljc).
  Check an exact schema and source revision, rename, required fields,
  unknown-field preservation and a stale form submission from MCP.

## A.1 and first C/D integration · 72d21e25 through 1d249520

The [browser rehearsal](../desktop/test/browser.cjs) uses a fictional
consultation and a research question. The [runtime suite](../runtime/test/is/simm/desktop/suite.clj)
covers failures independently of the browser. The [walkthrough](desktop-port.md#rehearse-a-fictional-consultation)
uses the same operations as MCP and the Clojure host.

| Legacy obligation | Exercised here | Remaining work |
|---|---|---|
| Owned, shared and room-granted Memories | Independent creation under a navigation parent, read-only attachment and withdrawal, retained original, reverse navigation and permission checks on conditional reads | Direct grants to another principal, writable secondary links, moving mounts and cross-organization grants |
| Reviewed room initialization | Shared offline bundle, source provenance, interruption, committed edits, deletions, uncommitted work and explicit installation recovery | Alternate repository profiles, code review and activation of edited programs |
| Addressed agents | Two humans, explicit local Guide, pause, restart, idempotent replay, thread windows over private traffic and two independent panes | Multiple assignments, unread positions, background delivery, model streaming, stop, cost and tool approval |
| Files and wiki | Nested Markdown, exact historical source, link traversal and pinned discussion through a current attachment | Folder paging, search, backlinks, block identities, rename/move, merge, rich and Office editing, IndexedDB integration |
| Metaschema | User-editable Matter template, server validation, required fields, choices, stable record ID and pinned schema | Multiple types, block declarations, reference properties, indexed entity queries and explicit migrations |

Reviewers traced old room setup, agent addressing, sharing and declarations,
then checked the implementation for stale views, replay and missing evidence.
The checks exposed a paused retry losing its receipt, duplicate panes sharing
a cursor, stale raw form repinning and an interrupted installation reported
as complete. The host keeps passive receipts separate from explicit recovery.
The UI retains original draft fields and preserves uniform line endings.
Mixed endings require exact-source editing through MCP. No legacy feature
path has been deleted.

The host still serializes admission and local work across the demo. The
history cursor bounds message bodies, while selecting IDs may scan history.
The first view of a Memory opens its local store and reads the complete
tree and at most 100 commits. A stable subscription checks the head after
authorization and reuses the previous result when unchanged. This does not
establish performance on a large repository or suitability for sensitive data.

## Mounted navigation and conversation review · b0c0d7f3

Two independent reviews traced Teams and chat. The Memory pass followed the
mounted sidebar, the file dispatcher and the history of the roster. Source
paths below are relative to `src/is/simm/uis/web/desktop/` unless qualified.

**Runtime evidence.** Ran the existing compiled legacy browser tests in a
fresh Chromium profile using a temporary copy of the browser runner, selecting
namespaces matching `.*memory-(actions|tab-address|report-navigation|backlinks)-test`.
86 tests, 710 assertions, zero failures or errors. Inspected DOM generated
by the mounted sidebar tests in `test/is/simm/uis/web/desktop/memory_actions_test.cljs`
(lines 1566–1643). Expanding Knowledge rendered “Find files in Knowledge”
above Result.md with a book icon. The collapsed roster had Knowledge, Mail,
Web and the plus row Add memory. Add memory remained with an empty roster.
This used fixture replies. The full browser run stopped in
`property_controls/commit!` with a null callback. No full signed-in legacy
session or live media, import, editing or sharing test here.

### What one user could do

1. **Pick a workspace.** `main.cljs:283` mounts `views/nav.cljc:857`.
   Teams was a flat, searchable roster with kind badges, unread and joinable
   experiments. Memory was a sibling section. Both iterated rooms at
   `1431c5a8`. At `49fcef48`, the Memory section also listed shared wikis
   and drives once, naming their teams and showing read-only status where
   applicable (`views/nav.cljc:659–723`). `9b470eb0` removed those extra
   rows. The later mounted test explicitly excludes them. Preserve both
   ideas by giving each Memory ONE expandable node and showing access paths
   there. Only show authorized team names. Never union rights across paths.
2. **Explore without disturbing the document.** `views/memory_navigation.cljs:88–164`
   owns an independent navigation controller per room. Expand folders lazily,
   hide .keep, focus a subtree with ↳ and climb via breadcrumbs. Enter runs
   a case-insensitive substring search across full paths in that workspace.
   Results show full paths, a 100-result cutoff and a narrowing hint. Clear
   returns to the tree. See `src/is/simm/documents/files.clj:154` for the
   bounded Geschichte path index. File bodies are unnecessary for this search.
3. **Open files side by side.** `views/memory_navigation.cljs:19–44` and
   `memory_tree.cljc:59` reuse a matching room/path tab in the destination
   column or open a tab titled with the basename. Another column may open
   the same file independently. A room folder shortcut prefers an authored
   index.md and otherwise focuses the folder. New files carry a creation
   intent. A missing read cannot silently become a create.
4. **Work on the file.** `views/memory.cljs:622–862` binds header actions,
   dirty state and content to the selected path. It dispatches to document,
   source, code, media, PDF and Office views with a download fallback.
   The context below the file includes backlinks and revision previews
   (lines 897–983). Keep page/block links, typed properties, declarations,
   saved views and cell provenance in scope. A Markdown editor and a JSON
   form example cover only a fraction of these behaviors.
5. **Create in place.** Plus rows ended each section. `views/add_source.cljc`
   opened a reusable chooser, then `views/workspace_creation.cljs` owned
   submission, uncertain outcome checks and waiting for roster visibility.
   Several integration choices were placeholders. Nesting is a newer feature.
   Keep a direct root action and a separate child action. Organizational
   parents, attached Memories and folders are three different relations.
6. **Follow a conversation.** `views/columns.cljc:1290,1490–1724` owned the
   thread panel and default reply target. `views/chat.cljc` alone misses
   this. The footer (2750–2865) exposed people, agents, roles, policies,
   settings and costs. A comment mentioning pins is insufficient evidence.
   Calls stayed mounted across tab changes. Agent screen grants had their
   own lifecycle.

### Replacement assessment

In `desktop/src/is/simm/desktop/`, `navigation.cljs` filters titles and puts
both creation forms after the groups. `library.cljs` puts the tree inside
the Memory pane. Selecting a file changes that pane's editor. The address
still identifies the Memory. `team.cljs:20–38,105–121` changes the history
window on Open thread while Post message takes its parent from the draft.
That can post at room level or to an earlier selection. Treat this as a
correctness issue. Keep bounded authorized history and the current independent
Memory identities. See the [next acceptance sequence](desktop-agenda.md#next-acceptance-sequence).

## Recovery checkpoint after 7014f98

The replacement uses one layout address for room, thread, Memory and file
tabs. A resource suffix identifies a thread root or a path and optional
revision. Copies carry separate pane state. Snapshot requests, drafts and
page selection use that same address. Room and attachment admission still
come from the host. The client can request a projection but cannot grant
itself another path. The new sidebar and file renderer live in
`desktop/src/is/simm/desktop/`. No legacy rendering code is loaded.

| Exercise | Replacement evidence | Remaining work |
|---|---|---|
| Post from a thread | `conversation_test.clj` exercises a root outside the page, public parent anchors and private message denial. `session_test.clj` checks draft ownership and reply overrides. | Retain pixel offsets, live-edge following and return from a parent jump. |
| Discover and create | `navigation.cljs` places creation in Teams and Memory. A child selection preselects a parent. Attachments are grouped under the Memory with separate read-only destinations. | Invitations, joined experiments, unread status, notifications and external integrations. |
| Browse without changing tabs | `explorer.cljs` owns folder rendering. `session/rail-requests` produces metadata requests for expanded routes. `files_test.clj` checks pagination and search projections. | The server still materializes tree metadata. The overview returns the whole file list. IndexedDB caching is separate. |
| Open and edit | `layout_test.clj`, `session_test.clj` and `desktop/test/browser.cjs` cover route identity, split copies, historical reads, typed record creation and independent read-only mounts. | Restore moved paths and scroll anchors. Add conflict reconciliation and rich editing. |
| Read a document | Markdown tokens render as text and known elements. Path links and revision citations open file tabs. The Datahike link index is published with the file receipt and Geschichte commit. `files_test.clj` checks historical backlink selection. | Existing content needs a save to be indexed. Block destinations, exact wiki parsing, full metaschema, Office and media viewers remain open. |
| Inspect a team | Room context shows the demo roster, roles, Guide status, addressing policy, code, attachments and activity. | General membership, arbitrary agent assignment, budget controls and run inspection require host operations. |

Keep the [business, application and collaboration phases](desktop-agenda.md#follow-through)
open. The synthetic walkthrough exercises one local Guide and one form.

Verification on the release build included 27 desktop tests (135 assertions),
24 runtime tests (370 assertions), the two-identity browser/MCP rehearsal
before and after a JVM restart, and the separate development login exercise.
The latter now closes the old page before injecting session expiry so that
an earlier long poll cannot consume the single simulated response. The
standalone fixture also exercised a chat citation through a historical
Markdown file to a wiki destination with rendered headings and lists.

## Schema and workflow review

Four static reviews at resident desktop `e8f8a73a`. The inventory check
accounts for all 44 legacy view names. Test links identify cases to reproduce.
No legacy suite was run for this review.

* **Types and storage.** [Alice](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/type_queries_test.clj)
  carries Page and Person. The [seed](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/seed.clj) defines
  Person contact properties and scalar refinements. The [file contract](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/data-model.md#portable-typed-declarations)
  accepts explicit types without ancestry inference. No seeded Customer or
  Partner hierarchy was found in this checkout. Compare the [agent declaration](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/attributes.clj)
  with the [file reader](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/documents/properties.clj). Installing
  an attribute could omit the source and category needed by the reader.
  Preserve [constraints](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/documents/constraints_test.clj)
  and [intersection queries](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/documents/page_views_test.clj).
* **Views.** The [timeline code](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/timeline_source.cljs)
  records removal of unused UI functor mappings. The working [saved view](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/saved_view_component.cljs)
  used shared tables and property editors for fixed sources. Keep the
  [saved source checks](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/ops/owned_saved_views_test.clj).
  The [widget sandbox](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/widget_sandbox.cljs)
  exposed viewer-scoped KB helpers. Keep explicit [cell execution](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/ops/owned_cells.clj)
  separate from viewing. Reconcile [Markdown charts](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/documents/chart_spec.clj)
  and block charts through typed data and host renderers.
* **Workflows.** Use [owned admission](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/ops/owned_workflow_admission.clj)
  and [schedule cases](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/ops/owned_schedule_occurrences_test.clj)
  as behavior references. Avoid carrying forward the dual dispatch in
  [work API](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/ops/work_api.clj). Verify pinned code, live versus
  pinned knowledge and one filing per occurrence on the resident runtime.
* **Evaluation.** [Coordinator cases](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/ops/coordinator_benchmark_test.clj)
  cover recursive funding and offer isolation. [Recovery](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/ops/worker_benchmark_recovery_test.clj)
  delays refunds through cleanup. Dvergr still provides subexperiments. The
  [resident catalog](../runtime/resident/is/simm/desktop/operations.clj)
  offers a recorded study, with general Attempt and Scorecard access outstanding.
  Retain [cost distinctions](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/attempt_board_test.clj),
  [comparisons](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/leaderboard_test.clj) and
  [notification retries](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/ops/benchmark_notifications_test.clj).

## Managed Memory, Guide and campaign checkpoint

The legacy property editor, saved views, room context and experiment tables
were reviewed again against the running replacement. The [walkthrough](desktop-port.md#contacts-and-matters)
uses a fictional consultation and an unrelated campaign to check reuse.

| Legacy behavior | Current implementation and evidence | Still open |
|---|---|---|
| Inherited properties, reference search and reverse navigation | Managed roles share field IDs. The editor asks for reference choices only for the roles being edited. Search by title or ID and retain the current value independently. `collections_test.clj` exercises strict payloads, historical pages, schema extensions and links. | Search can scan the type. Add indexed text search, more scalar controls, archived relationships and richer type editing. |
| Files, wiki and tables | Versioned entity Markdown, ordinary Markdown forms and saved role tables use the same authorized Memory path. `managed_test.clj` checks live versus reconstructed facts. `desktop/test/browser.cjs` covers forms, a shared attachment, a dual-role contact and a linked matter. | Ordinary page templates and managed roles still have separate schema semantics. General computed views, rich editing, file moves, merge review and agent-defined presentation remain open. |
| Participants, mentions and automation | The room retains Guide source identity, pause state and a configurable checklist. `conversation_test.clj` checks paging and interrupted delivery across replacement and restart. Only an initial address invokes the resident. | General agent installation, scheduling, paid execution controls, streaming output, calls and screen sharing. |
| Evaluation tables and nested execution | Campaigns exposes an offline Dvergr comparison with certified Attempts and child Runs. `evaluation_test.clj` interrupts publication and checks unchanged Run IDs on recovery. A user can prepare a summary draft or download Markdown. | General dataset selection, editable SCI views, publication to a versioned Memory, independent adoption and funded training. |

The current server admits schema installation and entity edits through the
same reviewer policy. A read-only mount does not transfer edit rights.
The browser uses server projections. Tiered browser replication remains a
separate experiment. The accounting and deployment gates in the agenda
still apply.

At `3df134c` the runtime suite passed 476 assertions, the schema suite
passed 79 and the desktop suite passed 136. The headless rehearsal passed
both initial operation and fresh JVM recovery. A separate fictional profile
confirmed the same Scorecard ID in the displayed result, Markdown summary
and unposted Studio draft. The inventory accounts for 44 legacy view names.
That count measures inventory coverage only.

## Markdown, notebooks and room conversation

The editor and evaluation reviews compared the previous foreign editor,
document ownership tests and private interpreter handling with the new
[editor](../desktop/src/is/simm/desktop/source_editor.cljs) and
[admission path](../runtime/resident/is/simm/desktop/notebook.clj). The chat
review revisited the reference paths above and T3's reading position, work
log and composer. These are independent acceptance checks within the
[desktop agenda](desktop-agenda.md).

| Area | Recovered behavior and evidence | Remaining work |
|---|---|---|
| Markdown | One source buffer, inline decorations, source mode, typed code previews, wiki hints, revision history and opt-in autosave. [Browser rehearsal](../desktop/test/browser.cjs) compares the exact saved file with MCP. | Full paste and attachment handling, renames with backlink updates, broader completion and Office previews. |
| Room evaluation | Explicit saved cell or private scratch execution. [Tests](../runtime/test/is/simm/desktop/notebook_test.clj) exercise stale basis, command reuse, publication failure, aliases across calls and isolation. Tables and bars travel with the receipt. | General programmable panels, tool grants and review of proposed program installation. Code in chat never executes. |
| Conversation | Public rows and reply previews are admitted separately. [Window tests](../runtime/test/is/simm/desktop/conversation_test.clj) include tied timestamps, hidden ancestors, public actions, backwards and forwards paging and historical checklist identity. [Pane tests](../desktop/test/is/simm/desktop/session_test.clj) discard mismatched requests. | Unread counts, durable scroll positions across remount, arbitrary attachment uploads and large-room performance measurements. |
| Harness | Local addressed Guide, pinned checklist, exact source identity, limited activity summaries, private evaluations and retained campaign evidence. Expand an activity to see the evidence available to this viewer. | Streaming provider turns, approval and cancellation, actual usage and cache receipts, agent handoffs, shared run review and fork adoption. |

A reference implementation can explain the intended gesture. It cannot
establish authority to expose prompts or tool data to another participant.
The room log stays authoritative. The client requests bounded windows and
directory listings. The separate browser replica, media, accounting and
enterprise integration exercises remain on the agenda.

## Recovering the continuous Markdown editor and semantic blocks

There were two distinct editors. The [older block editor](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/block_editor.cljs)
wrote Datahike entities through distributed operations. The later
[continuous editor](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/rich_editor.cljs) mounted
one Tiptap document with protected semantic boundaries. Use this second
interaction model in the new desktop. Preserve the old outliner's gestures
where useful. Keep one authoritative copy of the file in Geschichte.

### What to retain

1. [Markdown](../runtime/src/is/simm/documents/markdown.clj) keeps exact source and
   UTF-16 offsets. A syntax node, a heading in an outline and a durable
   knowledge object have distinct lifetimes. [Grouping](../runtime/src/is/simm/documents/blocks.clj)
   gives unmarked content provisional IDs. Paired top-level comment markers
   identify a durable group of paragraphs, lists and independently identified
   children. Opening a file must never manufacture durable IDs.
2. [Metadata](../runtime/src/is/simm/documents/metadata.clj) allows separate page and
   block scopes in frontmatter. Under `simmis.blocks`, each explicit UUID
   has its own types, property bindings and values. A label used for display
   in a wiki link is independent of an alias for a schema field. Use the
   same trusted property definition for a page, a block and a record.
   [Property patches](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/documents/property_source.clj) preserve
   comments, line endings and unrelated fields. Keep raw source accessible
   when the patch cannot be made safely.
3. [Rich documents](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/documents/rich_document.cljc) protect
   opaque syntax and block boundaries. The [host](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/documents/rich.clj)
   checks source ownership, ranges and topology again. Keep this second
   check even if the client refuses the edit. Use CodeMirror for whole-file
   source and local code. A continuous prose edit should keep its selection
   and scroll position without replacing the page with an edit form.
4. [Block lookup](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/documents/block_reference.clj) follows an
   explicit UUID within one repository snapshot across a move. Ambiguity
   fails closed. [Backlinks](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/documents/backlinks.clj) identify
   the innermost containing block. That resolver only accepts canonical
   Markdown routes. It deliberately excludes wiki spellings. Preserve this
   distinction when adding an explicit Obsidian-compatible resolver.

### Integration order

* Extract the portable source, grouping, metadata and rich-edit code with
  its existing tests. The old storage adapter imports the previous Spindel
  engine. Replace its snapshot and writer boundaries. Do not bring the old
  desktop runtime into the new application.
* Project a single saved file with two nested blocks through the existing
  authorized file operation. Derive links, outline, code units and source
  spans from the same parse. Resolve exact paths and aliases, local headings,
  named anchors and qualified block IDs explicitly. Never guess among
  duplicate names. Pin historical navigation to the selected commit.
* Exercise an inline edit, then an explicit structural move. Recheck the
  Memory generation, revision and permission at commit. Preserve child bytes
  and block references, reject a duplicate ID and a stale draft, and compare
  the browser, Clojure and MCP projections after reopening.
* Let a reviewer select a block, assign an existing type and edit one
  property without changing the page's value of the same name. Show a
  query table spanning both scopes and navigate each row back to its
  source. Replace the current file-level regex hint index only after these
  tests cover fenced examples, comments and renamed targets.

### Evidence and limits

52 tests with 692 assertions passed for Markdown, grouping, property source,
rich documents and links on the new runtime classpath with the old parser
dependencies. A separate 24 tests with 206 assertions passed on the original
classpath for metadata, governed properties, explicit projections, block
references and backlinks. Another 39 tests with 630 assertions passed on
the original classpath for the rich codec, edits, tables and footnotes.
The original tests demonstrate reusable behavior.
They do not establish that the current desktop implements block semantics.
Today the desktop can open exact Memory path links and aliases in prose.
The [Memory projection](memory-identity.md) now indexes parsed wiki occurrences and excludes literal code.
The current inline mode decorates a source buffer and typed records still
have their own edit form.

A direct probe of the original [rich-text codec](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/documents/rich_text.cljc)
found a specific gap. These are JVM results on the original dependencies.
A rich value of `nil` means the paragraph needs source fallback.

| Paragraph | Source parser | Rich model |
|---|---|---|
| `See [[Notes\|Team notes]].` | target Notes, label Team notes | nil |
| `See [[File#Heading\|caption]].` | target File, fragment Heading, label caption | nil |
| `See [Team notes](Notes.md).` | ordinary Markdown link | editable |
| Literal wiki spelling in inline code | no reference | editable |

Add a round-trippable inline wiki node to the shared rich codec before
adopting that editor. Preserve the exact raw token during surrounding edits,
expose its target and label when editing the link, and handle missing and
ambiguous destinations without changing source. Check copy, paste, undo,
and edits on either side of the link in both runtimes. On the host,
`rich/apply-edits` currently reparses the document per edited region. Keep
its structural checks and measure a many-region edit before deciding whether
to batch validation into one final parse.

### Incremental rendering and links back to conversations

The Spindel v2 examples at `2fc7a01b` ran in release mode in Chromium.
The block editor retained its ten contenteditable nodes through indent,
outdent and insertion. The fixed-height scroll demo mounted 14 of 10,000
rows at the top and retained 12 overlapping rows after scrolling 240 px.
These probes establish DOM reuse. They do not measure total computation
or cover variable-height messages. The desktop currently pins 0.2.214.

Keep rendering in Spindel. The [shell](../desktop/src/is/simm/desktop/shell.cljs)
uses `ifor-each` for columns. An unchanged DOM node inside a column can
still incur parsing or rendering work. Measure those costs separately.
For a block editor, key by stable block identity and keep each item's
render dependencies explicit, including link resolution and editability.
Use a foreign element only where native editor state needs one owner.
[The browser test](../desktop/test/browser.cjs) checks that execution
keeps the heading, notebook, code editor and scratch editor connected.
A pending action disables execution without changing the cell structure.

For chat, start with explicit **Earlier messages** and **Latest**.
Compare a narrow position rail with automatic paging on long discussions
that include expanded tool output. Test whether people can return to a
specific exchange without losing their place. Preserve the visible message
and its pixel offset across updates. Do not assume fixed heights or a known
total. Keep navigation independent of how much history is mounted.

* Reuse the [authorized window](../runtime/resident/is/simm/desktop/conversation.clj)
  for links from a document to a room, optional thread and immutable message ID.
  The current anchor ends the window at the message. Highlight it, offer newer
  context and restore the document position on Back.
* For agent-created files, associate the exact Memory, path and Geschichte
  revision with the creating run and any public message evidenced by its
  receipt. Keep explicit user citations distinct from creation evidence.
  A run without a public message must not acquire a fabricated chat link.
* Recheck access on each side when projecting backlinks or opening a link.
  Cover revoked access, private runs, renamed files, old revisions and targets
  outside the current window. Avoid leaking message excerpts or counts.

## II.A–B · Personal rooms, names and delivery

The [alpha personal-room model](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/personal_rooms.clj)
paired one user's assistant room with Vár. The [dispatch planner](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/dispatch.cljc)
distinguished parties, mentions and agents that respond. The [room sender](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj)
posted one envelope and isolated failed speakers. Preserve those distinctions
in the [resident contract](room-agents.md).

- **Keep** private defaults, case-insensitive local handles, explicit manual
  activation, multiple recipients and immutable historical attribution.
- **Change** the assistant from an implicit provider selection to an
  inspectable, deterministic example. A separate assignment endpoint pins
  every activation to the original roster. Guide keeps its initial address
  rule and checklist revision.
- **Verify** with [JVM contracts](../runtime/test/is/simm/desktop/agents_test.clj)
  and [desktop rehearsal](../desktop/test/browser.cjs). Cover a participant
  who can manage their own assistants without managing the team, a failed
  recipient, a private envelope, replacement under the same handle, a
  roster change during recovery, a paused Guide and a mistyped address.
- **Later** expose a reusable profile picker, configurable organizational roles,
  broader human membership management and provider selection. Connect durable
  Runs, costs and approvals before enabling external effects. Preserve the
  local-only program as a test fixture.

## II.C · Model-backed Studio requests

Preserve the [alpha Run view](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/run_detail.cljc)
principle of joining durable execution evidence to chat. The
[Studio boundary](room-agents.md#iicd--governed-runs-and-contextual-attention) resolves a named
assignment, hires it as one `:llm` Run in its workspace with a separate
wallet and projects a linked request and public answer. Only a completed Run
publishes. Replay can publish an acknowledged result without running the
model again.

The [contract tests](../runtime/test/is/simm/desktop/model_turn_test.clj)
exercise duplicate requests, a failed second dispatch, interrupted publication,
run outcomes, a stop during a model call, Memories as files and reopening. In the
[desktop test](../desktop/test/browser.cjs) the reviewer selects a pinned
file and checks the same Run and remaining balance through MCP after restart.
Paid routes are disabled in the browser fixture.

## II.D · Selective participation

The [alpha agent join](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj) retained
per-agent conversational context. The Dvergr default hydration policy
can include recent conversation on first use. A private room may contain
unrelated chat, abandoned prompts or local replies. The current supervisor
accepts an explicit published Run chain instead. It uses Dvergr attention
decisions for contextual invitations and its silence convention on completion.
Tests cover explicit context after reopening, omission of ambient messages,
whole-exchange trimming, source rechecks and silent settlement.

General shared-room model activation, agent-initiated write proposals,
separate summary grants, organization budgets and provider preferences
remain open. The only file operation a Run can use is a pinned read
approved by the caller. The optional SCI tool proposes code for operator review.

## Direct replies and the previous room harness

The [old send path](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L3210) resolved
assignments before delivery. The [join](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L2715)
assembled the persona, skills, SCI, source Memory or KB bindings, authorized
tools and room budget. [Model changes](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/agents/room_agents.clj#L212)
could switch live participants while preserving their contexts. The
[old budget](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/rooms.clj#L186) defaulted to ten dollars.

The resident profile now saves the route on an assignment and starts a
bounded direct exchange from the composer. It intentionally starts a new
chain when routes change. The supervisor funds the room through the Dvergr wallet.
The [starter bundle](../starter/is/simm/documents/starter_bundle.clj#L13)
seeds the native Memory. Assignment forks use the same checked mount for
the project and any attached Memories. The [agent contract](room-agents.md)
covers the current context, tools, explicit activation, workspaces and
review. Keep the separate human notebook and assignment interpreters.
GitHub synchronization and whole-room review across multiple stores
remain separate work.

See the [sandbox and funding comparison](agent-sandbox-map.md) for the alpha behavior, current limits and proposed boundaries.

## Proposal and branch interaction checkpoint

T3 Code at `a5b1bffa6` separates choosing a branch from reviewing a change.
The web components `BranchPicker.tsx`, `pullRequest/PullRequestRow.tsx` and
`pullRequest/useInlineActionConfirm.ts` illustrate selected state, compact
rows and confirmation tied to the current action. Simmis uses the shared
row and distinct version labels described in the
[interaction language](navigation.md#desktop-interaction-language).
Defer hover previews and context menus until several objects need them.

The alpha's `proposal_card.cljc` linked a proposal to its message.
`proposals_remote.cljc` separated visibility from per-fork adoption.
Preserve that distinction when broadening reviewer roles. Each workspace
review covers one Memory and one initiating reviewer. A Run may submit
several such reviews. Each has independent authority and a separate
adoption commit. The desktop currently grants write access to the native
Memory and read access to other attachments. Cross-store atomic publication
and browsing arbitrary live paths remain outside this contract.

## Assignment, conversation and workflow checkpoint

Dvergr workspace discard retires the whole interpreter. A decision on a
submitted cut cannot automatically discard current private work. The
reviewer can refresh an idle fork explicitly. Capture the workspace ID
and journal position to reject a stale click. Run the refresh, conflict
and mixed-file tests in `model_turn_test.clj` after changes to this boundary.

Dvergr owns provider callbacks, the next model step and its reservation.
Simmis owns the human instruction, journal and transient display. Check
the scripted provider test for exactly one consumed instruction, cleared
preview and completed settlement even after a read of an empty Memory.

The earlier simulation and intake hosts demonstrate how to keep sampling
and grading outside the worker. In Campaigns, retain Dvergr's native
Attempts and Scorecard, then score their verified decisions in Foerster.
Only a separate Studio review can change the simulation default. The
evaluation tests exercise lost publication, pinned source, rejected
ancestry, replay and recovery of the installed worker. This example has
no held-out set, external effects or claim of generalization.
