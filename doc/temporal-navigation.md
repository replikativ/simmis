# Temporal navigation

A date selects a half-open interval of UTC instants. A link identifies a
source. A message keeps its room and UUID, a journal page keeps its
authorized Memory attachment, path and Geschichte revision, and an attempt
keeps its Run ID. Changing the zoom or accepting a proposal does not change
what an existing link means.

## Desktop

* Feed samples recent public conversation and links to recent decisions.
  Inbox highlights mentions and replies in that sample and links to Proposals.
  Each request reads five posts per room for up to twelve accessible rooms,
  sorted by time within that page. A busy room can push an older mention out
  of the sample. Neither surface tracks read status.
* Proposals owns decisions. The Memory revisions view shows outstanding branches beside
  published history. Simulations stay separate. Running a simulation is a
  recorded event, while its predicted outcomes remain hypothetical.
* Timelines offers Timeline and Graph. Timeline has one source selector for
  Calendar, Messages, Memory revisions, Runs, Changes and installed histories.
  Graph opens the selected Memory ancestry. Source availability follows
  current permissions. Simulations has independent selection and pagination,
  so inspecting an experiment leaves a historical view in another pane intact.
* Simulations opens an experiment selector grouped conceptually by room.
  Campaign screening shows Research studio particle ancestry. Warehouse
  planning keeps Results and Scenarios together in Team room. Workflow
  benchmark opens the paired Dvergr report when the viewer has access.
  The demo catalogue derives from these three fixtures. Opening a view
  creates no experiment, calendar event, model call, adoption or accounting entry.
* Browse by date in the room header opens Timelines → Calendar for that room.
  Select day, month or year. Published journal pages appear when present.
  Select a child date to zoom in or open its excerpt at the displayed revision.
  Messages remain available independently of journal coverage.
* Administrators also see the next scheduled checks in the period, subject
  to the current plan. A check can be paused, blocked, rescheduled or find
  nothing to do. Only its eventual execution belongs to recorded history.
* Timelines → Runs → Wiki batches opens automatic maintenance attempts.
  Drill down to the source messages and follow authorized review links.
  Failed, unchanged and rejected attempts still count as attempts.

## Reads and evidence

The same operations serve the desktop and programmatic clients.

| Operation | Selection | Result |
| --- | --- | --- |
| `:briefing` | optional `:offset` from `:next` | Recent authorized room activity |
| `:calendar` | `:room`, optional ISO `:date`, `:level`, `:after` | Up to 30 public messages ordered by instant and entity ID, adjacent periods, scheduled checks for administrators |
| `:calendar` with `:memory` and `:generation` | Current native attachment | Also returns the published page and up to 31 child pages at one revision |
| `:wiki-history` | Room administrator, optional `:node` | Newest groups first, two children per group or source IDs for a batch |

The calendar seeks the existing Datahike message timestamp index. On first
open, a database without the index backfills it in one schema transaction.
A page uses one room snapshot. Separate requests can observe new commits.
The room and Memory have independent histories. A month heading does not
claim that its current summary existed at the end of that month.

The existing wiki author maintains day, month and year Markdown pages
in a review fork. Links connect overviews to details and source messages.
Only adoption publishes these summaries. Large pages above 64 KiB remain
links without inline previews. Browsing never invokes a model.

The separate batch index reconstructs from Run admissions on journal replay.
Equal-sized consecutive groups combine in pairs. This leaves logarithmically
many roots and preserves old node IDs when more batches arrive. Grouping
follows admission order even for backdated posts. Counts measure input
occurrences, which can include repeated evidence. Groups hold references
and bounds only. Manual selections stay in ordinary Run history.

### Reviewed recursive summaries

For automatic maintenance the same funded wiki Run can return one short
line per level. The host supplies the approved left siblings needed for a
binary carry, at most 16. A fourth batch can generate a leaf, a pair from
batches three and four, then a four-batch overview combining both pairs.
The new lines are attached to the already edited daily Markdown page in
the proposal fork. Each uses its group ID as an Obsidian block anchor.
The reviewed cut records the historical wording. The tree records which
originals belong to it. Edits to today's page never rewrite a past cut.

Each prior summary requires an approved decision and a currently authorized
review in the same Memory. A gap ends the carry. A rejected or unchanged
batch still appears in the tree. The system never invents a summary for
it. A missing or malformed output line stops further synthesis for this
attempt without discarding otherwise valid journal edits. The model may
disagree with the sources. A group link establishes membership only.

The changed prompt is part of the standing authorization. If an existing
listener reports changed settings, stop it and enable it again to confirm
the new policy. Enrolment begins at the current room edge. No historical
messages are automatically replayed.

## Follow-up

Evaluate top-down consistency and factual retention on long conversations
before using automatic summaries to drive decisions. Include
corrections, repeated sources, missing days and disputed facts. Measure
citation validity, preservation of prior links, edit volume and model cost.

For personal notifications, keep a durable per-user cursor and acknowledgements
separate from the discovery sample. Add opt-in ranked sources with provenance
and current access checks before considering cross-instance recommendations.
See [source integrations](navigation.md#perspectives-and-source-integrations).

Calendar event authoring, time zones, recurring invitations and Google
Calendar synchronization need an event identity and reconciliation contract.
A scheduler wake time alone cannot represent an appointment.

### Accounting recovery

Company books remain a separate product surface. The old
[accounting adapter](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/accounting.clj) installs Kontor
and projects its attributes into the object schema. The
[report adapter](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/accounting_remote.cljc)
retains effective date ranges and transaction-time queries. The new
desktop's Dvergr room balances account for agent resources only.

Accounting now lists books explicitly bound to rooms. Both room read access
and the host's book reader grant are checked on every report. The desktop
and MCP use the same book-report operation. The demo binds a fictional,
in-memory Kontor book to Team room and recreates it at startup. Each report
reads one snapshot. Journal and ledger pages return at most 25 entries.
Server work can still grow with book size, including sorting the journal
and computing opening balances. Measure that before using large books.

Production bindings still need durable governed books, historical correction
tests and explicit posting authority with stable request IDs, replay and
balanced transactions. A proposal, model charge or simulated expense must
never silently post to a business book.
