# Recurring work and wiki maintenance

A room can have several activities. An activation records which program
may run and under what conditions. Each execution has its own result.
Opening the room doesn't start a new model request. Check **Room context →
Activity** for both active plans and individual Runs.

### When access changes

A recurring activity belongs to the person who approved it for that room.
Suspending that person or transferring ownership puts the activity on hold,
even if the account is restored or the room is handed back before the next
check. A new owner can stop the old activity and approve a new one. An
external request already sent cannot be recalled. Its late result is discarded
if the approval has lapsed.

## Try recurring research

Ask a room agent, “Suggest checking Vancouver weather hourly.”
The `suggest_automation` tool records one proposal for the current Run.
Review it directly on the agent’s reply or open **Room context →
Activity → Automations**. Only the room’s owner can approve or dismiss
a published suggestion. The review shows the exact source URL, cadence and
number of checks. No schedule runs on suggestion. A one-off web lookup is
separate and may run during an ordinary conversation.

The current catalog has two read-only public sources,
[Vancouver weather](https://open-meteo.com/en/docs) and
[Hacker News headlines](https://hn.algolia.com/api). Choose three checks
five minutes apart, six hourly checks or seven checks 24 hours apart.
The first is due on approval. Daily here means elapsed time, with no
calendar or timezone guarantee. Several schedules can share a room clock. Its reader processes due checks sequentially, so a slow source can delay later checks. Pause
preserves the remaining checks and resume waits a full interval.
Every new completed or failed check produces a room message threaded
under the original suggestion. The author is Room automation. Source
text is plain text, with no agent mentions or executable actions. The
request sends no room content and makes no model call. The owner’s card
shows the latest result and folds older checks behind a disclosure.

## Approve a suggestion from Clojure

Use the [embedded operations API](mcp.md#collaboration-operations).
Inspect the suggestions in the workspace first. Set `reviewed-run` to
the exact Run ID you have reviewed and `reviewed-basis` to the monitor
basis shown alongside it. Keep `command` for retry.

```clojure
(get-in (ops/invoke! host actor :workspace {:room room-id})
        [:automations :monitor])
(def command (str (random-uuid)))
(ops/invoke! host actor :set-monitor
  {:room room-id :action "approve" :run reviewed-run
   :command command :basis reviewed-basis})
```

MCP exposes the same decision via `simmis_set-monitor`. Use actions
`reject`, `pause`, `resume` or `stop` with a fresh basis and command.
Approval and rejection require a suggestion Run ID. For pause, resume
and stop include `:activation` with the selected plan's `:id` from
`[:automations :monitor :activities]`. Each entry contains its own plan
and recent checks. The list retains active entries and the latest four
terminal entries by start position. All controls use the room's current
monitor basis to guard against stale changes.

## Maintain a room wiki

In a non-personal room with one active contextual agent inheriting the
room model and no prior wiki plan in view, the first room model selection
offers hourly maintenance by default. Uncheck the option for direct replies
alone. The confirmation names the agent and data scope. The same command
records both choices atomically. For MCP, add `agent`, `coverage "room"`
and `monitor-basis` to `simmis_set-room-model` to request the combined grant.

In existing rooms choose **Follow room** in Room settings or Activity →
Automations. What an assistant is given of the conversation is a separate setting. Through MCP use `simmis_set-monitor` with action
`wiki`, the current basis, agent, route, `coverage "room"` and a fresh
command ID. To enroll an on-demand plan use `follow` with its activation
ID and the same explicit coverage. Omit agent and route on `wiki` for
manual review only. Older authorizations never expand automatically.

All future transcript posts qualify, including **Post only**, replies from
other participants and public agent replies. The selected provider can
receive these and project Memory. Private tool traces and the workflow's own
requests and replies are excluded from automatic evidence. The shared minute
clock drives an hourly check. **Run now** requests an early check with the
existing grant, cursor and review rules. Opening the room never triggers
inference. An idle check uses no model. A scheduled batch contains at most
48 posts and 12,000 characters from one UTC day. Manual synthesis still
accepts up to six selected posts. Busy rooms may accumulate a backlog. An
idle wake time is local and restart may check sooner. A successful admission
durably schedules the next hourly check. The admission record stores the
cursor and Run together. An automatic proposal blocks the next batch until
review. A settled run without edits stays quiet in chat and remains visible
in Activity. Verify claims against their cited evidence before accepting.

A published wiki result carries its activation ID. Its inline controls
and Activity operate on the same live plan. A stopped activation cannot
control its replacement. Only the room’s owner sees schedule controls.
Manual review has no running state or Pause action.

An update of Simmis lets maintenance go on. If it changes what the agent is told, its tools, or what else
and how much it reads, maintenance stops until the owner stops and enables it again. So does another
model or assignment.

Pause stops new admissions. Resume starts at the latest room post, so
use manual selection for your own skipped posts. A failed or uncertain Run needs
inspection. Stop and re-enable to change the model or assignment,
then confirm Follow again. Neither the timer nor the agent can publish
into the project's main branch.

### Room journals

Automatic maintenance uses one Run for original evidence, durable subjects
and chronological summaries. A batch ends at the first UTC day boundary
or the existing post or character limit. The review includes the journal
in the same project fork as any edited subjects. For example, the
Memory can contain these ordinary Markdown pages.

- `Journal/<room>/2026/12/21.md` cites original messages and links edited subjects.
- `Journal/<room>/2026/12.md` summarizes developments and links daily pages.
- `Journal/<room>/2026.md` summarizes broader themes and links monthly pages.

See [proposals](proposals.md) for the review and [experiments](experiments.md)
for evaluating wiki behavior on fictional messages.

## Delivery boundary

Dvergr owns the clock and activation transitions. Simmis checks the
principal, room, revision and wall clock eligibility. Before an external
read it journals the occurrence and advances the cursor under the room
ownership fence. A fixed HTTPS GET runs outside the workspace lock through
the same Dvergr HTTP capability as SCI, with world handlers, a specific
origin, a size limit and no credentials. The result is recorded only for
the still-owned schedule. A missing result after interruption stays unknown.
The slot is consumed even on failure. Elapsed slots coalesce after downtime.
There is no exactly-once delivery guarantee for an external service.
