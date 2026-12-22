# Execution lifetimes and recurring work · C1–C4

Design decision for [Simmis](simmis-spec.md). The desktop shows
[model requests](room-agents.md), standing programs and review obligations in Activity. The recurring work contract below
describes both current support and the remaining work.

## Try recurring research

Ask Mira in Research studio, “Suggest checking Vancouver weather hourly.”
The `suggest_automation` tool records one proposal for the current Run.
Review it directly on the agent’s reply or open **Room context →
Activity → Automations**. Only a room administrator can approve or dismiss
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
request sends no room content and makes no model call. The admin card
shows the latest result and folds older checks behind a disclosure.

The server attaches a schedule reference only to the published response
of the proposing Run. Copied Markdown cannot create an approval control.
One shared Spindel component renders it in chat and Activity. A decision
uses the same journal and basis in either location. Older cards retain
the final decision without acquiring control of a replacement schedule.

A result stores its channel text before publication. The message ID
derives from the room and occurrence. Reopening the schedule reconciles
its retained posts with the room log without another HTTP request.
Existing results recorded before channel delivery have no post to replay.

The agent selects two enumerated identifiers. The host pins a catalog
revision and stores the exact specification with the originating Run.
An approval names that Run and the current schedule basis. Changing the
catalog invalidates outstanding suggestions and holds existing schedules
on dispatch. A rejection retires the suggestion without changing an
active plan. Reuse the command UUID for lost acknowledgements.

```clojure
(let [room "studio"
      view (ops/invoke! host actor :workspace {:room room})
      {:keys [basis suggestions]} (get-in view [:automations :monitor])]
  ;; Inspect the selected suggestion before submitting this decision.
  (ops/invoke! host actor :set-monitor
    {:room room :action "approve" :run (:run (first suggestions))
     :command (str (random-uuid)) :basis basis}))
```

MCP exposes the same decision via `simmis_set-monitor`. Use actions
`reject`, `pause`, `resume` or `stop` with a fresh basis and command.
Approval and rejection require a suggestion Run ID. For pause, resume
and stop include `:activation` with the selected plan's `:id` from
`[:automations :monitor :activities]`. Each entry contains its own plan
and recent checks. The list retains active entries and the latest four
terminal entries by start position. All controls use the room's current
monitor basis to guard against stale changes.

[Wiki maintenance](room-programs.md#room-activity-for-wiki-maintenance)
uses the same activation controls. [Hourly enrollment](wiki-graph.md#following-new-evidence)
also accepts `now` to request an early check. Published results identify
the original activation and Run. Historical text stays fixed while the
controls reflect current state. Results outside the retained schedule list
show text only. A replacement schedule never takes over an older card.

For manual quotation, enable the tool with action `wiki`, then call
`simmis_wiki-note` with `room`, `activation`, `message` and a new `command`
UUID. This manual event does not start a clock. Use the command as `run`
and the returned `review` to inspect the proposal with `simmis_workspace-review`.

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

The original twelve-check SCI Run monitor remains a local runtime test
and diagnostic via action `start`. It receives only Run status and settlement
and has no network or model access. Paid recurring agent work, arbitrary
program installation and outbound publishing require further review.

## What ends when Vár replies?

Suppose someone asks Vár to check a folder each morning until a reviewer
accepts a draft. Vár can finish its work today even if review takes a month.

1. The request starts Run R1. Vár proposes code and a schedule. The frozen
   proposal identifies the source and requested authority. R1 can settle.
2. A reviewer adopts the code and explicitly enables activation A. Merging
   code alone never starts a clock. A records R1 as its origin.
3. Monday's 09:00 slot O1 admits R2. Vár hires Mira within R2's grant.
   Mira's Run R3 is an owned child. R2 waits for R3's return and its own
   publication and settlement. A draft remains pending after both finish.
4. Tuesday's O2 can skip with reason “awaiting review” under this program.
   No model call or new wallet is necessary. The case still has a next step.
5. A decision a month later is a new input. A rule can admit R4 against
   current rights and funding to close the case and retire A. R4 follows
   that decision and draft. It cannot inherit a closed R1 wallet.

The case shows this whole story. A Run answers who owns executing work,
what can be stopped together and when the resources can be returned.

## Identities and ownership

| Object | Lifetime and identity | Owner |
| --- | --- | --- |
| Program | Immutable revision of room logic, including its declared inputs | Room and reviewed source |
| Activation | One installation of a revision with triggers, scope, owner, overlap and funding policy. May stay enabled indefinitely | Host under current organization policy |
| Resident | A live Spindel process consuming input, optionally restored from a durable checkpoint. One incarnation at a time per owned stream | Dvergr room supervisor |
| Occurrence | One intended delivery to an activation. May be skipped, held or admitted. Retries retain the key | Durable trigger journal |
| Run | One admitted execution with a responsible principal and a settlement boundary. A Run can wait, fork, invoke tools and own children | Dvergr Run family |
| Workspace | Working files and interpreter of a room assignment and fork. May span Runs until refreshed or retired | Dvergr workspace under Simmis Memory policy |
| Case | Optional durable business object correlating waits, decisions, evidence and Runs across rooms | Application |

A chat request can start a Run without installing an automation. A continuous
signal update, scheduler tick, model call or tool invocation need not be a Run.
A resident may process many occurrences or none. Keep a Run open during a wait
only while it actually owns unfinished work. For an independent human decision,
commit the outstanding obligation and cursor, settle and resume on a fresh input.
A live closure or an open browser is never the only record of that obligation.

Keep distinct edges for structural parentage, causes (possibly many), activation
origin, case membership, workspace basis, proposed changes and commit parents.
Only structural parentage requires joining. Delayed follow-ups cite the prior
Run as a cause. Every traversal checks the viewer's current access at the
destination. A visible message grants no access to private execution details.

## Admission and recovery contract

- Bind a slot once to organization, room lineage, activation, pinned revision,
  trigger and source identity. For a timer use the intended instant under the
  persisted calendar and zone. For an event use the stable source and event ID.
  A redelivery with different input is a conflict. Freeze the input reference
  or explicitly record when it will be captured. Never derive identity from
  wake time, worker, retry number or permission generation.
- Write the pending occurrence and advance the source cursor together. A
  duplicate returns existing evidence. For multiple targets, retain a durable
  obligation per target before acknowledging the source. A crash before
  admission leaves discoverable work.
- A recoverable worker claim carries an owner fence. At admission recheck the
  current installation, rights, generation, branch mode and available grant.
  Atomically bind the occurrence to one logical root. If journals differ,
  use a durable outbox and an idempotent destination keyed by occurrence.
  Losing an acknowledgement must recover the same binding.
- Execution attempts belong to that root. Retry only after confirmed safe
  failure or with a destination that deduplicates the same operation. Hold
  uncertain effects and debits for reconciliation. A receipt for admission
  proves neither execution nor delivery. Record completion, publication,
  physical child return and wallet settlement separately.
- For periodic summaries prefer the latest anchored due slot, count coalesced
  misses and record skips while busy. For individual customer events preserve
  each input with bounded backpressure. Select overlap policy at installation.
  Expose missed, blocked and skipped work even when no Run exists.
- Pause fences new admission. Record the disposition of pending work and keep
  claimed work visible. Stop targets a particular live family and waits for
  physical cleanup. Withdrawal also fences future effects. Resume rechecks
  policy and cannot erase an earlier claim. A stale owner cannot publish.
- Replace code at a checkpoint. Existing admissions retain their pinned source
  and evidence. Explicitly drain or skip pending old slots and hand off the
  cursor at a single cut. A new revision cannot reconsume the same source
  interval by default. Deliberate backfill is separately authorized and linked.
- An agent can propose a timer or subscription. Installing or renewing it
  requires an explicit host grant. Automatic descendants share a finite
  allowance across agents, retries, restarts and deferred work. Include
  zero-cost events in a causal work limit. A paid budget alone cannot stop
  a free feedback loop. Only an independently authorized trigger can replenish
  that allowance. Use Dvergr resource accounting for spend.
- Inherited wall clocks are inert in forks. Simulation takes explicit virtual
  inputs and isolated grants. Adoption of a result never replays its side
  effects or turns a simulated subscription live.

## Review of existing implementations

| Layer | Keep | Boundary or gap |
| --- | --- | --- |
| Spindel (2fc7a01b) | Live process, signal, scope, cancellation and join. Bounded work releases capacity on physical return | A timer or suspended task alone gives no durable business receipt |
| Dvergr (68e4a35a) | `room.resident` checkpoint and generation, `room.continuation` delivery identity, native Run family, grants and settlement | A resident commit saves output. Its consumer must separately deduplicate consequences. Old input IDs under replacement code conflict. Read the original receipt through history instead of submitting to the successor |
| Dvergr room scheduler | Room-owned clocks, inert forks and Run worlds, prompt message identity from room, schedule and intended slot | Local Dvergr now leaves code pending until the child claims it. A child task alone carries no durable Run identity. A prompt message also cannot certify handler completion |
| [Earlier Simmis scheduling](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/workflow_schedules.clj) | `due-tx` persists the slot and next cursor together, coalesces pending work and records busy skips. Pause distinguishes pending from claimed. Keep immutable target checks and retained inputs | Reuse these semantics in Dvergr. Leave application source selection, reviewer policy and business filing in Simmis. Avoid bringing the old workflow runner into the new desktop |
| [Current assistant](../runtime/resident/is/simm/desktop/model_context.clj) | File, shell and SCI workspace tools, optional proposal tool, Dvergr funding | No first-class schedule tool in this roster. Editing a file is separate from proposing, approving, installing and running code |

### Reproduction and limits

Run from the replacement checkout with sibling Dvergr. The
[experiment](../runtime/test/is/simm/simulation/lifecycle_test.clj) uses
in-memory Datahike and a real resident with no provider.

```sh
(cd runtime && clojure -M:test -e "
(require 'is.simm.simulation.lifecycle-test)
(System/exit (if (clojure.test/successful?
  (clojure.test/run-tests 'is.simm.simulation.lifecycle-test)) 0 1))")
(cd formal && clojure -M:check)
```

- A test program requests a schedule and waits. The host closes the resident
  and releases the connection. After reopen the test supplies approval on
  logical day 30. Replaying day 1 still returns the original skip. A delayed
  day 31 input after replacement conflicts without advancing the cursor.
  Day 32 reaches the new handler. The names are handler labels. Clock events
  and approval are test inputs, outside the interpreter's authority.
- For scheduled code the test discards the selected row before starting
  the child and reconnects. Dvergr at 68e4a35a returned
  `{:advanced? true :redelivered? false}`. The regression now requires
  `{:advanced? false :redelivered? true}`. This isolates the handoff
  without simulating a whole process crash. After claim, the Dvergr journal
  holds uncertain work and retries only publication of saved results.
- Dvergr also offers an optional Kontor unit (`schedule-admission`) for a
  shared finite number of timer admissions in a room, across agents, including
  new timers. A host must install and provision it. The demo has not enabled
  this policy. It does not cover ordinary messages or cross-room descendants.
- [Ansatz checks](../formal/README.md) prove receipt persistence and at most
  one logical admission for a fixed key over serialized traces. A counterexample
  admits twice with permission checks alone. Two finite traces model alternating
  replies and self-timers. All 50 fresh events can pass deduplication. An
  external allowance of three stops both at three. This is an illustration
  of a required policy, not a production implementation or termination proof.
- Run the legacy `is.simm.model.workflow-schedules-test` from the repository
  root on its own dependencies. The old application imports Spindel v1.
  Dvergr's scheduler, resident, ownership, continuation, effect, capabilities,
  Run family and SCI program suites cover individual mechanisms including
  funded children, cancellation and in-flight replacement. Spindel's join
  and work suites check physical ownership. These tests do not establish
  end-to-end multi-owner recovery in Simmis.

## Projecting the same evidence

Open **Room context → Activity** as a room administrator. Each pane
selects its own filter. Watching a room starts no work.

- **Runs** shows the latest 12 requests with tools, publication and settlement.
  **Inspect child Runs** loads a snapshot rooted in the journaled Run.
  Dvergr supplies up to 32 records including the root. Only descendants
  connected by same-room ownership edges appear. A quote, a later invocation
  and a causal link do not establish ownership. Refresh to see later changes.
  **Run history** opens the room’s paged history.
- **Automations** shows the local Guide, its program identity, current
  enabled state and step count in this process. Inspect and pause or resume
  use the same commands as room settings. A restart resets the step count.
  Previously published replies retain their own source identity. Dvergr
  timer plans show their intended dates separately from claimed or
  unpublished code deliveries. A claim can outlive cancellation. No
  scheduling grant, installer or clock is added by this view.
- **Waiting** shows all authorized pending Memory proposals for this room,
  including their frozen bases, and unreviewed SCI requests from the
  recent Run window. SCI approval changes the interpreter. Memory adoption
  publishes a commit. These remain separate decisions. **Review history**
  links to the same room’s change records.

Clojure callers use the same authenticated operations as the desktop.
MCP exposes them as `simmis_workspace`, `simmis_model-run` and `simmis_rooms`.

```clojure
(let [read! (partial ops/invoke! host actor)]
  {:automations (:automations (read! :workspace {:room room-id}))
   :family (:family (read! :model-run {:room room-id :run run-id :family true}))
   :waiting (filterv #(and (= room-id (:room %)) (nil? (:decision %)))
                     (:workspace-reviews (read! :rooms {})))})
```

The family lookup requires the room administrator and a known model request.
Its child rows omit prompts, results, tool arguments and workspace files.
The timer projection omits code, prompt bodies, saved results and claim tokens.
A planned tick is distinct from an observed execution or a simulated branch.
Per-installation authority, renewal and case deadlines still need durable
evidence before the desktop can display or change them.

### Landing order

1. Keep automatic installation gated. The local Dvergr scheduler covers
   code handoff, claim races, uncertain work, lost publication acknowledgements
   and an optional room timer allowance. The remaining boundary is an approved
   installation and causal authority for other event sources, especially
   cross-room descendants. Never infer that authority from a link.
2. C2 sets the [project working directory](room-agents.md) independently of
   browsing preferences. C3 links requests, Runs, proposals and main commits
   through [authorized History projections](workspace-references.md). Both
   work locally without activating schedules.
3. C4 projects Activity and Automations from real receipts. C5 shows
   [Memory ancestry](workspace-references.md) and retained proposals.
4. D adds case-specific workflows and alternative futures over the same
   identities. Keep application screens optional.
