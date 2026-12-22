# Programming rooms in Simmis

Start with [intake](../runtime/resident/is/simm/intake/room.clj) or
[invoice review](../runtime/examples/is/simm/rooms/invoice.clj). These are
the complete room programs. To change what a room does after an event, edit
the loop. To change what it may do, edit the host grants. To change what a
reviewer can see or approve, edit the Simmis projection or decision handler.

For example, an invoice policy change follows this path.

1. Simmis accepts a request UUID and appends the proposed threshold to its journal.
2. Dvergr delivers the next request to the running task. The task exposes a
   checkpoint, requests evaluation, then chooses a review or failure route.
3. The host pays for one evaluation and checks the published answer against
   the evidence for this request. Simmis records the proposal as a result.
4. A human can adopt or discard the proposal in the company store. Reading a
   proposal and selecting a candidate in an inference run cannot adopt it.

The [programming specification](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/doc/room-programs.md) defines
the boundary and identifies open guarantees. The team, evolution and invoice
examples share one SCI vocabulary. Intake still uses specialized plan,
suggestion and output effects for its inference experiment.

## Architecture checkpoint

Keep ordinary Spindel programs as the authoring interface. The shared
[Dvergr SCI setup](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/src/dvergr/room/program.clj) takes a world, source,
initial preference and effect names. Preparing the stream creates no payer.
The supervisor chooses when to start it and which grants to install. Foerster
can supply its own world. The room never needs to know it is a particle.
Intake uses `program/prepare` in a Foerster world. The live desk and invoice
policy hand a `program/open!` world to serial delivery. Their application
journals commit each output together with the corresponding business evidence.

Team and evolution share [Dvergr's resident API](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/src/dvergr/room/resident.clj).
The host opens a resident once and calls `resident/step!` for each assignment
or generation. The Spindel task awaits the inbox, performs authorized work,
calls `(room/commit id next-state result)` and recurs on the remaining stream.
The host can inspect the last committed state with `resident/observe`.
These two examples keep that state in memory. Participant journals and the
campaign's retained trials already supply the recovery records. A new run
reconstructs progress from them under the host's authority.

| Contract | Exercised here | Still required for wider use |
|---|---|---|
| RP1, time and work | Intake, invoice, team and evolution share stream and signal setup. Team assignments keep their checkpoint address across restart. | Exercise interventions against edited team programs. |
| RP2, effect authority | The host checks queue membership before charging. Intake verifies the plan digest and exact answer on the journal writer, including under replay. | Review each new host's evidence checks before allowing agent-written programs to publish. The interpreter alone cannot validate business evidence. |
| RP3, conservation | A nested Spindel fork explicitly given an old endpoint cannot reserve a new attempt after replacement. The successor spends once. Managed evolution delegates from a manager Run and waits for wallet closure. | Exercise independently funded child rooms and live provider settlement across room boundaries. |
| RP4, recovery | Intake and invoice share durable generations and serial delivery. A saved answer prevents a concurrent abandonment from committing. | Deploy trusted recovery for the supported Datahike destinations. Legacy opaque sections and external providers still need separate reconciliation. |
| RP5, review and search | One funded intake handler runs seeded Foerster inference. The successor recovers its evidence, while approval remains separate. | Protect dependent archive pins and integrate institutional access policy into decision transactions. Test a policy update, evaluation and reviewed activation before claiming a training loop. |
| RP6, acceptance | [Local tests](room-contracts.md) cover these examples on specified checkout combinations. | Exercise a signed-in user through disconnect, retry, correction and history inspection before migrating another desktop feature. |

Keep the application journal, paid operation identities and decision rules
in Simmis while the examples differ. Dvergr supplies the fences and lifecycle.
A single shared supervisor for every kind of room would conflate continuous
delivery with a finite search or a coordinated team.

## Running the examples

Spindel SCI evaluates ordinary Clojure in each example. The [Simmis host](../runtime/resident/is/simm/rooms/host.clj) selects reviewed source and builds the resident grant. The [Dvergr runner](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/src/dvergr/room/program.clj) creates an inbox position and a preference signal, binds a table of operations to the actual world, and supplies the room effects. `room/checkpoint` publishes an addressed value that the host can intercept. `room/perform` suspends the task until an allowed host operation returns. A resident uses `room/commit` to report its next state and result for the admitted input. A missing binding fails closed. A preference does not grant an operation.

The host and [intake](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/intake-room.md) use the same [Dvergr interpreter](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/doc/room-cookbook.md#rp2-host-adapter). Each named operation runs as a child of the requesting task. Invoice evaluation uses the admitted Run and returns evidence for human review. Team and evolution use a manager-funded Run for evaluation. The supervisor can also restrict execution to verified replay. Closing the dedicated world waits for native work to exit before returning control to the workflow owner.

From `runtime` with JDK 22 and Clojure CLI, run the following offline.

| Command | What to inspect |
|---|---|
| `./resident/run.sh walkthrough` | The team changes its own review procedure and prints votes and balances. |
| `./resident/run.sh team` | Three JVMs interrupt the change, recover it and verify no outstanding work. |
| `./resident/run.sh programs` | Two generations, invoice policy changes, denied effects, the intake suite and its SMC checks. |
| `./resident/intake.sh restart` | The intake journal and wallet handoff across JVMs. |

## Team

The host reads the current lead's request before each step. [The coordinator loop](../runtime/resident/is/simm/rooms/team.clj) receives it in the inbox, publishes the assignment, executes it and acknowledges completion. The lead's [resident program](../runtime/examples/is/simm/examples/team/coordinator.clj) uses durable observations to decide whether to delegate, consult another role or replace itself. After disagreement the [new lead](../runtime/examples/is/simm/examples/team/consensus.clj) installs an auditor. The next iteration reads the new lead immediately.

The [host](../runtime/resident/is/simm/rooms/team_host.clj) checks each proposed assignment against the lead's current request, bounds execution and requires a completed action before acknowledgement. [Participant bindings](../runtime/examples/is/simm/examples/team_host.clj) resolve real Geschichte revisions, enforce allowed transitions, request evaluations and deliver evidence. A restart reconstructs the next action from participant journals. The test pauses after installing the auditor and before acknowledging installation. On recovery the idempotent installation returns the current ticket. See [programming a team](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/programming-a-team.md).

## Organizational evolution

[The evolution room](../runtime/resident/is/simm/rooms/evolution.clj) publishes a candidate population, asks for a generation and samples the current strategy after receiving selected parent IDs. In the two-generation exercise it adds an auditor and changes the council schedule. [The host](../runtime/resident/is/simm/rooms/evolution_host.clj) limits population and generation counts. [The existing evaluator](../runtime/src/is/simm/simulation/search.clj) validates ancestry, counts distinct designs per scenario, computes the external objective, uses Foerster systematic resampling and archives the results.

The trusted supervisor supplies a logical campaign UUID in `:run`, explicit
`:rules-revision` and `:engine-revision` keywords, and a separate live payer.
The following call runs the [complete loop](../runtime/resident/is/simm/rooms/evolution.clj).
The host already owns a funded Run and the reviewed context.

~~~clojure
(evolution/evolve! context campaign :add-auditor payer)
;; After settlement, verify and read both generations without a new grant.
(evolution/evolve! context campaign :add-auditor :replay)
~~~

The first round spends four evaluation units. Two offspring of the same parent share one revised design, so the second round spends two. The losing design remains readable. A replay of both generations reuses receipts and history without invoking the scorer again. The team walkthrough uses a separate five-design wet-weather campaign followed by five independent dry-weather reviews.

This exercise evolves room declarations and links from a frozen coupled system. The host uses Foerster's weights and resampling functions. The [intake SMC experiment](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/intake-room.md#run-the-room-under-foerster) separately exercises continuation resampling. Neither experiment automatically merges live interpreter heaps.

## Invoice policy

[The invoice room](../runtime/examples/is/simm/rooms/invoice.clj) consumes a stream of threshold-change requests. It publishes the proposed change, asks the company coder to evaluate it and routes the scorecard for review or failure. [The host](../runtime/examples/is/simm/rooms/invoice_host.clj) accepts only the admitted queue head. Each evaluation costs one unit from a manager-funded worker Run. The host sends the request to the [existing coding simulation](../runtime/examples/is/simm/examples/invoice.clj). The room receives evidence and has no adoption capability.

An authorized reviewer can inspect the stored proposal, then call `decide!` with the actor, request UUID, proposal UUID and decision. The company transaction checks the current base revision and passing checks before adoption. A failed candidate can be discarded. Changing the active approval policy does not pay an invoice.

Intake and invoice processing share a [Datahike journal](../runtime/resident/is/simm/rooms/journal.clj) and use the [Dvergr meter](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/src/dvergr/room/meter.clj) alongside organizational evolution. Simmis defines each operation’s identity, input digest and price. Dvergr takes the payer from the active grant and checks the original debit on replay. The [test](../runtime/test/is/simm/rooms/programs_test.clj) interrupts a result commit after the meter persisted the answer. Reopening the invoice host rebuilds its queue. Use `step!` for one request or `start!` to run continuously. Both intake and invoice use [Dvergr delivery](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/src/dvergr/room/delivery.clj). A failed journal acknowledgement fences the current owner. Call `close!`, reopen and inspect `pending` before resuming. A committed result advances the reconstructed queue. A saved answer for an outstanding request supplies the original evidence without another debit. A debit without an answer requires reconciliation. A company proposal and the control ledger live in separate stores, so an interruption between those writes can leave an orphaned proposal.

## Replacing a worker

Only the trusted host selects a replacement. Ordinary open refuses an active owner. Pass `:replace (get-in old [:ticket :generation])` to open the same workflow against the expected generation. A second replacement using that generation fails. Stop and join the old worker separately. Replacement withdraws permission for future writes and admissions. It cannot cancel an already authorized call.

Intake checks its recorded origin and pins the model. Invoice pins both the room source and the coder source. Older invoice journals have no source hashes, so verify the reviewed checkout before first activation. A change of program requires a separate migration decision.

[Ownership](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/src/dvergr/room/ownership.clj) checks each journal write, charge admission and dispatch admission at the Datahike writer. An old worker can still save evidence for an admitted call. Only the current owner can publish it. A reservation without an answer blocks automatic retry even when the worker might have stopped before spending. Inspect the payer and provider evidence before reconciling.

### Recovery of decisions and history exports

For an invoice decision, pass a stable command UUID as the final argument
to `policy/decide!`. For an intake history export, pass it as the fourth
argument to `capture!`. Retain it until the result is known. The default
invoice command derives from the actor, request, proposal and decision.
The default export creates a new command for each intentional snapshot.

The [Dvergr handoff](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/doc/room-recovery.md#recoverable-commands-across-two-datahike-stores)
keeps replacement blocked until the destination either returns the saved
outcome or seals the interrupted attempt against a late write. The invoice
writer checks the actor's policy and the proposal's eligibility. Only
a matching command can replay a decision. A second actor cannot claim
credit for an already adopted proposal. A history retry returns the original
cut, even if its body was subsequently released.

After an interruption, a trusted operator with the original control and
destination connections can use the following procedure before replacement.

~~~clojure
(require '[dvergr.room.commit :as commit])
(def entry (commit/pending @control-conn workflow))
;; Inspect the actor, operation, target and token before reconciling.
(when entry (commit/reconcile! control-conn destination-conn entry))
~~~

Retain the block if the destination is unavailable, the identity differs
or the legacy section has no intent. This is an explicit host operation.
No background timer grants authority to a replacement. A cancelled attempt
can be retried with the original command and preparation. A changed export
requires a new decision and command ID.

## Boundaries

Each managed workflow has one active generation. The `takeover` check exercises two live JVMs sharing a file store on one machine. The late-answer scenario uses distinct Runs within one JVM. Cross-machine failover and live provider recovery remain unverified. The invoice test reopens a host on the same stores within one JVM. The team and intake tests also exercise fresh JVMs. The institution supplies real identity, authorization and policy review. No external credentials, payment mechanism or production case data are involved. The desktop port remains separate.

## Room activity for wiki maintenance

In non-personal rooms enable hourly maintenance with the room model or
choose **Follow room** in **Activity → Automations**. Inspect the last
batch there or control the schedule on the result in chat. The [workflow specification](wiki-graph.md#following-new-evidence)
defines the evidence boundary, automatic proposal and review cycle.

For local quotation only, choose **Review earlier posts** and expand
**Revisit earlier posts**. The activating administrator can use **Propose
wiki note** on their own public post. This explicit action authorizes that
individual quotation, even for an older post. The local quotation uses
[a small Spindel resident](../runtime/resident/is/simm/desktop/wiki.sci).

The host checks the activation, principal, wall-clock eligibility, source
digest and current native Memory grant. A short-lived resident receives
the selected quotation and a message reference, with no tool operations.
It emits Markdown. The host stages a new `Notes/<message-id>.md` in a
temporary fork and journals the immutable review cut and message association
together. The proposal links back to the exact message. The command ID is
the review Run key. No agent session, wallet or model Run is created.
Replaying the command returns its receipt. A new command for a message
already submitted conflicts, including after rejection or reactivation.
Stopping the activity leaves submitted proposals reviewable. Adoption
uses the same grant and base checks as other note proposals. The native
Memory may be attached elsewhere, so check its audience before adoption.

This local action captures one note at a time. It does not reconcile
existing pages or generate summaries. Publishing project code cannot
silently replace the bundled resident.

See [the knowledge graph contract](wiki-graph.md) for sourced records and
multi-record agent proposals. The manual quotation is independent of them.

### Next steps for unattended maintenance

The earlier [version 6 workflow](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/resources/is/simm/workflows/maintain-wiki/v6/workflow.edn)
and [digest specification](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/conversation-digests-and-knowledge.md) describe
the source-coverage and review behavior to retain.

Today [bootstrap](../runtime/resident/is/simm/desktop/bootstrap.clj) installs
a pinned project tree in an empty native Memory. Opening a desk restores the
journal, starts the local Guide and calls the
[automation supervisor](../runtime/resident/is/simm/desktop/automation.clj).
A research suggestion only becomes a schedule after approval. The local
diagnostic opens an SCI resident for each sample. Research polling is still a
host handler. Neither discovers executable files by scanning the Memory.

Ship one editable Spindel resident with the room template. Compose the
Simmis workflow with the generic Dvergr sandbox at packaging time. Keep
wiki paths, page types, evidence selection and review policy in the Simmis
layer. Record a per-room activity ID and an approved source revision in
the host journal. Restore that binding on reopen. Adopting new source
makes a revision available for activation without changing the running
revision. Use a shared room clock and independent Dvergr activations for
timed work. Event-driven activities consume inbox events directly.

Extend the existing activation card with pending inputs, permissions,
funding and destination status. Keep the manual trigger available.

1. Observe eligible source IDs and revisions. Keep a durable cursor and a
   bounded queue of deferred items. Do no inference just to show this state.
   Room-agent listening, workflow source grants and publication rights are
   independent. Never infer a workflow grant from a direct request. Room
   coverage includes Post only messages. Exclude private tool output and
   the activity's own notices.
2. A manual request or scheduled activation freezes an authorized batch,
   its destination Memory revision and the resident source version. Use
   Dvergr scheduling, Run identity, cancellation, wallet and recovery.
   A retry resumes the same occurrence. An uncertain dispatch stays held.
3. A digest may help navigation. Pass original evidence to the maintainer
   even when a digest exists. Do not reuse private model compaction.
4. Produce edits in a fork of the selected Memory. Preserve block IDs,
   typed properties and existing links. Require a record for every input
   with exact source ID and revision, affected page paths or an explanation
   for no change or deferral. Hold incomplete coverage for follow-up.
5. Publish a proposal with links back to source messages, the Run and its
   cost. A review decision controls adoption. Recheck source visibility,
   destination audience and revision at review. Keep rejected evidence
   without resubmitting the same work on every tick.

The default to decide is whether an authorized room queues a batch for
manual launch or starts it automatically on an idle interval with a separate
spending limit drawn from the room. A wider destination audience requires
a separate publication decision. A room's default Memory can be shared
with other rooms.
