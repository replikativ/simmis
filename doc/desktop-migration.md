# Simmis desktop migration

This page describes the local team prototype. The [replacement specification](simmis-spec.md)
and [acceptance gates](simmis-map.md) guide the next implementation.

Use the original desktop as an interaction reference. New code runs on the
[local runtime](room-contracts.md) with a fresh profile. There is no import, compatibility
layer or shared database with the old application. The workbench supplied
examples of transaction receipts and Spindel mounting. It is not a second
application dependency.

The [replacement checks](room-contracts.md) run the new runtime and desktop
without loading the alpha application. The desktop owns its base
stylesheet in `desktop/base.css`. Agents can submit bounded Markdown changes for
[review and recovery](room-agents.md#workspace-review). Still to cover are
late Memory attachments, streamed activity and resume after funding against
the [harness boundary](agent-sandbox-map.md#harness-ownership).

## What owns what

* Spindel supplies time, task ownership, signals and DOM updates.
* Dvergr supplies rooms, interpreted processes, delivery, effects and grants.
* Simmis owns the journal of business events, authorized decisions, evidence,
  projection fields and the host that installs the room. See [programming
  rooms](room-programs.md).
* [The desktop](../desktop/src/is/simm/desktop) owns a session, a subscription,
  the current presentation state and local edits. A view describes elements and
  submits intents. Reading or remounting a view cannot admit a command.
* A business application supplies room logic, permissions, commands,
  projections and perspectives. Keep that description concrete until a
  second application exercises the same interfaces.

## Capability inventory

The original shell on branch `engine-v2` at `4b96787` has a single entry point
that imports the column renderer and its feature views. The new shell uses a
small [layout model](../desktop/src/is/simm/desktop/layout.cljc) and a pane
renderer. Only functioning perspectives appear in its navigation.

| Area | Available in the new desktop | Next acceptance requirement |
|---|---|---|
| Identity | Two local identities, withdrawal of pinned views, session expiry and sign-out | Organization membership, delegated identity, media read permissions |
| Layout | Three tab stacks, keyboard moves, drag, resize, pinned paths, independent drafts, responsive context and saved preferences | Scroll restoration across hiding and full keyboard navigation |
| Reactive data | Authorized roster, scoped snapshots, keyed Spindel columns, cursor reads and revision-aware edits | Dynamic membership and bounded, versioned projections |
| Commands | Shared desktop and MCP operations, assessment and decision IDs, replay after lost replies, stale review refusal | Shared command lifecycle for document, chat and journal writes |
| Business applications | Fictional inbox, intake queue, history, recorded campaign comparisons | Shared firm and matter roles, documents, outbound approval and operations |
| Rooms and agents | Nested private rooms, pinned offline source, addressable thread tabs, scoped replies and parent navigation, addressed SCI Guide and pause/recovery | Run panes with streaming, steering, stop, resume and cost details |
| Knowledge | Native checklists, standalone Memories, read-only mounts, searchable sidebar trees, file tabs, Geschichte Markdown history, indexed wiki backlinks, revision citations, [typed pages, records, relations and tables](memory-properties.md) | Block properties, multiple types, schema migrations, block anchors, binary previews, file moves, full declarations, branch review and remote read caching |
| Coordination | Open work from pending reviews, room programs and restart tests | Tasks, workflow editing, schedules, notifications and feed |
| Reviews | Intake decisions, checklist proposals, retained campaign branches | Ancestry, rejected experiments, nested SMC, interpreter reload/reset, adoption and reconciliation |
| Accounting | Execution grants and balances tested on the host | Kontor journal, historical corrections, long ledgers, precision and drilldown |
| Evaluation | Offline examples and inference contracts | Reviewable scorecards and trajectories, held-out evaluation, separate adoption permissions |
| Operations | One exclusive local host per fresh profile | Administration, model configuration, retention, backup and audited recovery |

The original [desktop views](https://github.com/replikativ/simmis/tree/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views) retain
the broader feature set. The temporary intake RPC, worker socket and separate
worker launcher have been removed. The original build has no intake route.

## Verification and next steps

1. Run [room acceptance](room-contracts.md) and the [desktop rehearsal](desktop-port.md).
   Check that only the host can provision funds. Verify a browser restart
   and a host restart independently.
2. Introduce the authenticated organization and room roster before adding
   shared matter data. Test membership changes during load, old replies,
   sign-out, and revocation across restored tabs. Treat an actor change as
   a new session with a fresh projection.
3. Bring multi-room chat and agent Runs through that boundary. Re-evaluate Spindel
   Distributed for multiplexed streams when the roster and chat exercise
   multiple concurrent scopes. Preserve the same command and read contracts.
4. Port knowledge, workflows, history, accounting and administration in
   independent changes. Compare behavior with the relevant existing pane
   before retiring it. Keep business decisions separate from authority to
   adopt a program or merge an experiment.
5. Repeat the desktop pattern with invoice review before generalizing the
   product extension API. Commercial deployment, external actions, real
   client records and training are separate decisions.

Check each slice against [the room contract](room-programs.md), document
removed owners and residual gaps, and review the change independently.
Rollback means switching builds and profiles. Never point the original
server at a resident desktop store.
