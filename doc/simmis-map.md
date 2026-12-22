# Replacement map and acceptance gates

[Desktop implementation agenda](desktop-agenda.md) · [Draft specification](simmis-spec.md) · [Formal model](../formal/README.md) ·
[What ships today](desktop-migration.md) · [Behavior reviews](reference-review.md)

## A. Ownership inventory

Baseline at 1431c5a. The [reference desktop](https://github.com/replikativ/simmis/tree/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop)
has 42,058 Clojure-family source lines, the [intake desktop](../desktop/src)
747. Track production, tests, generated code and proofs separately. Record
removed namespaces and duplicated owners at each replacement checkpoint.
The adjacent experimental workbench at 4d659cd is a design reference only.
No branch import, legacy data compatibility or second production client.

The table allocates all 44 original [view entry points](https://github.com/replikativ/simmis/tree/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views).
Keep behavior unless marked deferred. Names point to references for tests,
without committing to a one-for-one port.

| Reference views | Target owner and decisions | Acceptance |
|---|---|---|
| core, nav, columns, status_bar | S3, S6 workspace. Reuse intake layout transformations and theme. Room and Memory tabs use scoped references. Extend these to other resources. | Deep link, keyboard, split, pin, resize, restore and heal after withdrawal. |
| workspace_creation, new_contact, new_room, room_settings, profile, settings, admin, personal_connections, model_picker | S1–2 organization and host. Keep scoped settings and provisioning. | Actor switch cancels work owned by the session. Role changes affect open and restored views. |
| chat, agent_inspector, run_inspector, run_history | S1–4 Dvergr conversation and run projections. Preserve group conversation, threads, media, streaming, cost and cancellation. Treat dedicated steering and general uploads as new work. | Two humans and one SCI participant. Reconnect during a tool group. One transcript and one charge. |
| memory, memory_navigation, files, types, new_kb, kb_settings, mermaid | S1, S3, S6 Memory. Geschichte tree and content, Datahike metadata and backlinks. Keep exact source, blocks, Rich/Outline, typed views and search. | Open beside chat. Rename, stale edit, link, historical read and revoked blob. |
| add_source, conversation_capture, room_digest, github_sync, mail | S2, S4 source ingestion. Keep evidence and capture. Defer connector-specific UI. | Imported material cannot invoke effects. Repeated ingestion preserves source identity. |
| feed, tasks, schedules, workflow_setup, workflows | S1–4 cross-room perspectives and room programs. | Same item and status locally and globally. Schedule survives restart and respects current grants. |
| accounting, book | S2–4 Kontor and business books. Retain exact precision, date ranges, transaction time, correction and drilldown. | Long ledger paging, balanced posting, lost reply, partial coverage. Distinguish compute usage and business entries. |
| proposals, retained_source, history_subway, timelines | S5 review and [History](workspace-references.md). Shipped room-scoped sources and revision trees. Retain the graph and cross-store cuts as separate work. | Changed source or target refuses adoption. Rejected child remains discoverable after fork cleanup. |
| attempt_board, benchmark_result, leaderboard, sandbox_panel | S5–6 scenario lab and programmable panes. | Reproduce a scored attempt, inspect variants, isolate compute and egress, compare held-out results. |

### Behaviors outside the view inventory

Counting the view files misses nested components and session-owned resources.
Treat these as acceptance cases for S2, S3 and S6. The collaborative prototype
has yet to pass them. Media implementation can follow the core workspace.

| Reference | Replacement exercise |
|---|---|
| [Navigation](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/nav.cljc), [tab healing](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/tab_heal.cljc), [columns](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/columns.cljc) | Open two rooms and duplicate a page beside a thread. Move, pin, deep link and restore them in either roster arrival order. Test a context panel for members and pins, backlinks and outline, or filters. Withdrawing one room leaves the others usable. |
| [Message renderer](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/chat.cljc), [composer](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/chat_tiptap_input.cljs), [host calls](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/chat_remote.cljc) | Columns also owned the composer and optimistic list. Inline fork bars had been removed. Follow [run promotion](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/run_actions.cljs) through proposal settlement. Reconcile a local send with the canonical Dvergr message. Preserve unread position, follow a thread, jump to a linked page revision and inspect a run. Reading a transcript cannot settle business work. |
| [Memory targets](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/memory_owner.cljc), [drafts](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/memory_edit_owners.cljc), [saved views](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/memory_saved_views.cljc) | Open one document twice, edit independently and rename it. Preserve drafts across a competing write, recheck the target on save, and render the same properties in a saved table and an application form. |
| [Jitsi call hosts](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/columns.cljc), [meeting authorization](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/runtimes/auth_config.clj) | Preserve one connected call through tab changes and column moves. Verify explicit leave, fresh authorization on rejoin and withdrawal during a call. No automatic rejoin from layout restore. |
| [Capture](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/screen_share.cljs), [grants](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/screen_grants.clj), [intake](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/runtimes/screen_intake.clj), [recordings](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/runtimes/screen_recording.clj) | Share one source with two rooms. Revoke one while processing a frame, expire the other by losing its heartbeat, verify stop and test private replay and deletion independently. Require explicit recording opt-in in the replacement. |

### Reuse below the views

| Existing implementation | Keep and validate | Replace or retire |
|---|---|---|
| [Access](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/access.clj), [authority rules](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/authority.md), [MCP](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/runtimes/mcp.clj) | Default deny, credential scope, trusted principal, explicit tool ceilings. Check [invoice MCP](../runtime/examples/is/simm/examples/invoice/mcp.clj) as a narrow headless example. | Duplicate policy logic across routes, MCP and widgets. Generate adapters only where two real callers agree. |
| [Roster](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/user_rooms_sync.cljs), [database signal](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/db_signal.cljc), [replica ownership](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/replica_io.cljs) | Subscribe before initial load, local reactive queries, optimistic edits and disposal. Memory file content already loads on demand. | Always acquiring an entire store for a small query. Workbench refresh-before-subscribe and manual cache reset lists. |
| [Transport](../desktop/src/is/simm/desktop/transport.cljs), [enquiries](../desktop/src/is/simm/desktop/enquiries.cljc) | Preserve drafts on conflict, interrupted command identity and passive refresh. | URL-keyed cancellation, one observation timer, single local reviewer and workflow identity as platform assumptions. |
| [Document semantics](semantic-interfaces.md), [room apps](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/runtimes/room_apps.clj), [widgets](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/widget_sandbox.cljs) | Shared typed writer, controlled SCI and independent app lifetime. Check workbench wiki, transcript and store boundaries. | Separate writers for the same property and ad hoc privileged view APIs. |
| [Resident rooms](../runtime/resident/is/simm/rooms), [simulation](../runtime/src/is/simm/simulation), [intake](../runtime/resident/is/simm/intake) | Real Spindel programs, Dvergr delivery and grants, Foerster campaigns, evidence, checkpoint and branch operations. | Promoting application-specific routing, accounts and grading policy into the platform. |
| [Desktop intake](../runtime/resident/is/simm/desktop), workbench book and review | Keep receipt and conflict behavior, scoped workbench operations and preexisting ledger semantics. | Per-click retry IDs, fixed history limits, separate aggregate stores, application-specific grants in generic sessions. |

Retire a path only after its acceptance case runs against the replacement or a
scope decision defers it. Preserve original code in Git. Use one integration
branch and review the collaborative scenario before switching the default build.

## B. Infrastructure decisions and outstanding checks

### State placement

Default candidate is a session with a bounded set of named interests. Use a
single authenticated connection with multiplexed requests and a session-owned
change channel. Unsubscribe individual interests explicitly on the host.
A change envelope identifies the interest, generation, predecessor, successor
and bounded payload or invalidation. The owner controls the epoch. Remote data
cannot issue a replacement or grant. Maintain a separate local signal per
interest. Derive visible rows, counts and filters in local spins. Keep drafts
separate from confirmed data. Batch simultaneous opens and coalesce repeated
invalidations per interest. A command has its own ID and acknowledgement path.

Spindel Distributed 4659202 reserves each signal topic once per authenticated
session in `reserve-subscription!`. Its `subscribe-session-signal!` checks
connection activity. Neither is a per-pane authorization generation. A new
topic for each tab lifetime risks unbounded reservations. Test one stable
session channel with disposable logical interests first. Avoid a shared
broadcast of protected data. If release cannot be bounded, implement and test
owned subscription release in Spindel Distributed before depending on it.

[Datahike #1285](https://github.com/replikativ/datahike/pull/1285) landed
experimental embedded CLJS suspendable reads. Use `:sync? false` on the
request map for q, pull or pull-many. A cold read suspends outside the render
path. This capability alone provides neither pagination nor authorization.

For B4, use one Spindel interest per distinct authorized target and window.
Read a chat tail and a page tree at explicit heads. Page older messages by a
stable ordered key with a tie breaker. Insert new messages while paging and
check for omissions, duplicates and scroll jumps. Compare the same results
through the three placements below. Keep domain writes on the server.

Try Konserve tiered storage with IndexedDB in front of an authorized read
backend, `:frontend-first` reads and `:frontend-only` cache writes. Treat
mutable heads and membership as supervised inputs. Fetch immutable pages
by version. Test a cold miss, head advance, eviction, reconnect and revocation
during a fill. A late fill must never repopulate the withdrawn active cache.
Key caches by organization, subject, partition and grant generation. Purge
retired data. Previously disclosed bytes cannot be recalled.

Allow eager konserve-sync only for a small, wholly readable partition including
its reachable history and indexes. Warm the same cache when feasible. No raw
store access for a mixed-permission partition, even behind a filtered query.
Use server windows there. Compare these placements before choosing defaults.

| Candidate | Best case | Reject when |
|---|---|---|
| Entire permitted partition | Small, frequently queried, stable access and repeated local joins | First paint depends on unrelated data, or partition contains unauthorized data. |
| Bounded materialized windows | Large chat, files, tasks, books and scenes | Refresh amplification or server query load dominates. |
| Async range cache | Exploratory joins over authorized indexes with high reuse | Cold dependent seeks serialize, access is finer than a block, or eviction cannot be bounded. |

Measure cold/warm time to usable content, round trips, encoded bytes, server
query count/CPU, peak client heap, retained interests and catch-up latency.
Vary unrelated history by 100× with the same active window. Test local and
delayed links, 1 and 20 panes including duplicates, slow consumers and repeated
close/reopen. Require zero remote work for local selection, sorting loaded rows
and animation frames. No unrelated file bodies at bootstrap. Report page limits,
compression and hardware with results. No end-to-end performance claim yet.

### Verification register

| Check | Evidence or next test | Status |
|---|---|---|
| B1 stale projection and live effect admission | [Ansatz checks](../formal/README.md) and compiled event examples | Model only |
| B2 connection recovery and suspended delivery | Distributed authenticated WebSocket, signal and bidirectional suites plus [receive probe](../formal/probe/simmis/transport.clj) | JVM component checks. Exercise browser teardown and per-session routing next. |
| B3 delivery, review, accounting and inference | `./scripts/room-contracts.sh simulation programs` | Existing component suites. Still need combined actor/branch checks. |
| B4 state placement | Run workloads above after implementing a common test adapter. | [IndexedDB probe](browser-replica.md) measured cold and warm queries, historical Memory reads and chunk selection. The released stack passed warm binary reads and delayed transport in isolation. Revocation during fills, eviction and desktop integration remain open. |
| B5 permission and transport integration | Two authenticated actors, two rooms, shared pin, same-session withdrawal, late packet, renewed membership, revoked media and MCP. | [Local Chromium and stdio MCP](desktop-port.md) cover two accounts and pinned withdrawal in one team. Private studio ACL and roster tested separately. Dynamic room revocation, media and delegation open. |
| B6 complete S7 | One fixture drives desktop intents and MCP, reorders replies, interrupts after commit, compares evidence and settlement. Include an isolated simulation branch. | [Inspectable rehearsal](experiment-replay.md) with conversation fork. Browser approval recovered via MCP. Full workspace fork and combined settlement open. |

### Release evidence for B6

Use the [ordered roadmap](roadmap.md) to decide when to switch the default
branch. The existing tests exercise separate failure boundaries.

| Boundary | Where to check | Remaining connection |
|---|---|---|
| Lost reply | [Browser](../desktop/test/browser.cjs) exercises intake approval and assignment draft adoption through the desktop and MCP. Check the same command and unchanged Memory head on retry. | Include the model Run charge and public proposal decision in the same trace. |
| Authority changes | [Access tests](../runtime/test/is/simm/desktop/access_test.clj) check discovery and invocation after withdrawal. The browser drops a pinned view and preserves an unrelated draft on regrant. | Delay a pre-withdrawal response until after regrant and verify it cannot restore the old view. Repeat with the opt-in directory worker. |
| Review and settlement | [Run tests](../runtime/test/is/simm/desktop/model_turn_test.clj) cover governed replay, interrupted checkpoints and independent Memory decisions. | Carry one reviewed source revision through the public proposal, the experiment and the rejected branch. |
| Experiment isolation | [Juniper tests](../runtime/test/is/simm/shop_test.clj) check repair, forecasting and nested rooms. | Verify the live head, effect count, rejected ancestry and cost from the same two-user case. |

These checks supply evidence for S7 individually. The combined exercise remains open.
Use S7 as the integration gate. When a counterexample crosses a library
boundary, reproduce it in that library before changing the abstraction.

## Integration owners for the [rollout](rollout.md)

| Responsibility | Reuse and boundary | Next evidence |
|---|---|---|
| Identity and policy | Original [access](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/access.clj) and authorized operation table supply semantics. Keep one Simmis policy gate for UI, MCP and agents. Directory adapters contribute relations. | Withdraw a group without disconnecting and refuse a late receipt. |
| Mail and documents | One Briefkasten sync owner per account. Dvergr intake reads local messages. Reuse [account grants](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/mail_accounts.clj) and [GitHub Memory](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/github-memory.md) provenance. | Begin with synthetic mail. Verify duplicate ingestion, source withdrawal and changed upstream basis before live use. |
| Transport | Kabel sessions and Spindel Distributed 555a51c support bounded page RPC. A follow reader polls empty pages. Prefer one invalidation channel per session. Netz is optional for peer discovery and repair. | Check rights again after suspended reads. Authorize full partition replication separately. |
| Storage | Datahike owns facts and Geschichte revisions. A server command owns writes. Async reads help inside a fully authorized partition. A small result can still fetch unrelated leaf data. | Preserve B4 and B5. No browser transactor dependency. |
| Intelligence | Dvergr executes room programs and owns grants. Foerster Marketing and Raster supply model outputs. Simmis owns projections, decision records and visibility. | Show the same source and outcome in the task, room, desktop and MCP. |
| Federation | Each installation owns local policy and receipts. A peer can expose a service without a database replica. | Exchange a synthetic translation request and selected document revision, then withdraw access. |
