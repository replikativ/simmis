# A programmable intake desk

For the signed-in, persistent version, see [Intake in the Simmis desktop](desktop-port.md). The standalone fixture is described below.

This is a synthetic demonstration of a contact request. The standalone form has a single local workspace and keeps one draft in memory. Use fictional data. It has no sign-in, case database, outbound delivery, conflict check, deadline monitoring or legal decision. Everyone with access to the local listener shares the same page.

## Rehearse the demo

From `runtime` with JDK 22 and Clojure CLI, run `./resident/intake.sh demo`. Allow a few minutes for the first JVM startup. Wait for the ready message and open [the local intake desk](http://127.0.0.1:8789/). The script uses an isolated temporary Dvergr home. No model credentials are needed for this mode.

1. Leave the fictional email or phone blank. Click **Check enquiry**. The review panel identifies the missing detail.
2. Enter `alex@example.invalid` and click **Check changes**. Compare the details on both sides. Only a complete snapshot can be queued.
3. Click **Queue this snapshot**. The page records a simulated human decision on the displayed snapshot. Unsaved changes in the editor are excluded.
4. Click **Reset** to discard the draft. Stop the process with Ctrl-C.

The [Ring page](../runtime/examples/is/simm/intake/ui.clj) uses the Simmis runtime's Hiccup stack and a loopback-only HTTP Kit listener. It is a standalone example outside the Simmis workbench. The host creates a fresh simulation world per check. The check submits one event and closes the stream. No model, tool or external inbox is available in the demo environment.

## What the room author writes

Read [room.clj](../runtime/resident/is/simm/intake/room.clj) first. This file is the complete interpreted program. To change the required facts, edit its field list and the UI's field descriptors together. To add an outbound action, define a separate, authorized host operation with its own idempotency key and explicit human approval.

The author writes ordinary Clojure inside a Spindel task. A spin derives the current model preference. For every input, the task derives the missing fields, offers a plan at a savepoint, reads the model preference and calls the suggestion effect. The same code runs with no intervention or with a host that pauses, changes the plan and forks the continuation. A model response is a suggestion. The workflow and human operator decide how to route the draft.

The room emits one draft per event. The form and SMC hosts collect drafts until the stream closes. The continuous host delivers each draft immediately and drops the accumulator. Its task can wait on the next event while a reviewer works on the previous one.

## What the host owns

The [adapter](../runtime/resident/is/simm/intake/host.clj) exposes a plan savepoint, a suggestion effect and an output effect to a reviewed SCI program. Spindel preserves the JVM binding of `*preference*` across suspension. A signal change selects a new preference for the next request. Neither operation transfers spending authority.

- The [Dvergr adapter](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/doc/room-cookbook.md#rp2-host-adapter) runs a suggestion as owned work. A paid call requires a live Run in its original control room. Both worlds' filters apply before a live debit. Dvergr replay uses an input-specific key and skips the metered executor. A live retry uses the desk's durable answer or stops on an uncertain debit.
- Resolve the effect against the actual running world. Numeric world IDs can repeat across independent roots. A fork has no handler until the host supplies one. The test explicitly gives the child a simulation environment.
- The test host provisions the root and transfers a conserved grant through a manager Run to a worker Run. The worker receives no minting or wallet interface. Each metered assessment consumes a logical unit. The Dvergr gateway separately enforces the native model dispatch allowance. These units do not measure actual currency charges.
- Within a Run, one request UUID identifies one assessment. The stored digest binds the request, reviewed plan and chosen route. Use a new request ID when changing inputs. Identical retries return the recorded Datahike result. Reusing the same key with different input fails. The host must keep route implementations stable within the Run.
- The debit precedes dispatch. If no answer can be found after a debit, stop for reconciliation. Repeating a provider call automatically could incur a second charge. There is no atomic commit spanning an external provider and local storage.

## Verification

Run `./resident/intake.sh test` for [room and wallet checks](../runtime/test/is/simm/intake/room_test.clj) and [form checks](../runtime/test/is/simm/intake/ui_test.clj). These exercise the Ring handler directly. Run `./resident/intake.sh live` only to spend one subscription dispatch on a synthetic smoke test. It switches a running task from a stub to Luna, sends a fixed instruction with field labels and retries the same request from the archive. It never uses the UI's form values.

The host grants are process-local. Store replay is tested with a fresh work world sharing the same control store. Tests cover concurrent requests in one process, denial of forged fields, missing grants and exhaustion. The SCI source is host-reviewed. This experiment establishes the behavior of the provided effect boundary. It does not certify a sandbox for arbitrary third-party code, provide distributed recovery, clone a mutable SCI heap or guarantee exactly-once provider execution.

## Run the room under Foerster

From `runtime`, run `./resident/intake.sh smc`. The [inference host](../runtime/resident/is/simm/intake/inference.clj) loads the same SCI program as the form. Both hosts publish `intake/plan` at `[:plan request-id]`. The original anonymous savepoint collided on the second request in a single particle trace. Use a fresh event UUID for each revision. The case identity can span many events.

The simulation preloads two synthetic events and closes the inbox before forking. Each of 32 particles samples a suggestion uniformly from clarify and review. A trusted pure grader assigns a log factor of 0 for agreement with the plan and −8 otherwise. Each grade is a barrier. Systematic resampling occurs when effective sample size falls below 32. The next event runs on the surviving continuations. Neither the room nor its user chooses a grader, a payer or a provider.

At the REPL with `is.simm.intake.inference` aliased as `smc`:

```clojure
(let [run (smc/infer smc/example smc/settings)]
  {:survivors (frequencies (map smc/actions (:drafts run)))
   :stages (mapv #(select-keys % [:ess :resampled? :ancestors]) (:history run))})
```

Seed 17 gives 32 surviving pairs of `[:clarify :review]`. Inverting the score reverses both suggestions while preserving the original plans. This is a test of steering. Agreement with a rule is neither independent validation nor a calibrated probability. The run returns final draws, log weights and slot ancestry. It does not archive rejected drafts or authorize any real action. The adapter installs no provider and allocates no wallet. A future paid grader would need its own authorized and metered dispatches.

## Continuous intake and restart

Run `./resident/intake.sh restart` from `runtime` for the [two-JVM exercise](../runtime/test/is/simm/intake/process_test.clj). The launcher uses a temporary file-backed Datahike store, removed on exit. The [continuous host](../runtime/resident/is/simm/intake/process.clj) also runs in the offline suite. The standalone form remains independent of this host.

A trusted supervisor supplies an admitted control room, a funded Run, a stable workflow UUID, a versioned handler and an authorization function. The following illustrates the host calls with the process namespace aliased as `p`. Keep the handle private. Only send a suitably filtered projection to an authenticated viewer.

```clojure
(def desk (p/open! {:control control :run funded-run :workflow workflow-id
                    :route :local :revision :stub-v1 :handler host/stub
                    :authorized? may-decide?}))
(def service (p/start! desk))
(p/submit! desk case-id {:id revision-id :name "Example"
                         :contact "test@example.invalid"
                         :summary "Please arrange a consultation."})
;; Observe changes with sp/observe! or read the current snapshot.
(get-in @(:view desk) [:cases case-id])
;; After the reviewer sees this exact revision in :review
(p/decide! desk reviewer case-id revision-id :approved)
(p/close! desk)
@service
```

Each submission is an immutable event. Omit missing fields. Retry with the same event UUID and identical case and payload, or submit a correction with a fresh UUID. The journal on the control ledger records acceptance before waking the worker. A single result event advances the cursor and updates the projection. A late result stays in the journal and cannot displace a newer revision. An approval or rejection records the actor and reviewed event under the same lock as submission. A decision has no external delivery effect.

Only the exact request at the queue head may enter the meter. The writer
checks the plan, route and request digest plus the full saved answer when
committing a draft. A replayed suggestion alone cannot advance the cursor.
Abandonment checks for a late answer in the same transaction. If the answer
won the race, reopen the fenced desk to recover it. Duplicate decisions
require the same actor, current authorization, revision and decision. A
superseded desk cannot acknowledge a retry.

Pass a command UUID as the final argument of `decide!` or a UUID string
in the desktop request's `:command` field. The compatibility arity derives
one from the actor, case, revision and decision. The journal row is the
receipt. Even after a correction, retrying an authorized command returns
its original receipt separately from the current desktop view. Rows from
before this change remain readable but cannot establish command identity.
The in-process adapter derives the workflow from the authenticated actor
supplied by the server and checks ownership when a decision commits.
A shared deployment needs authoritative firm and matter permissions at the writer.

The workflow, case, event and paying Run have separate identities. Reopen with the same workflow UUID, source, route and handler revision. The supervisor supplies a new Run funded from an existing balance. A workflow-scoped operation ID lets the replacement worker find the prior Run's receipt. Changing the program or interpretation requires an explicit migration.

| Durable evidence at the head | Worker behavior |
|---|---|
| No attempt, receipt or answer | Attempt the operation under the currently funded Run. |
| Answer saved before the cursor advanced | Check the request, plan and route digest. Replay without a second debit. |
| Attempt or debit with no answer | Stop for reconciliation. An authorized reviewer can use `abandon!` to advance without approval, retry or refund. |
| Result or abandonment in the journal | Rebuild the projection and skip the completed event. |

Opening a desk claims a durable generation and reconstructs its state without processing the queue. Ordinary open refuses a second owner. A trusted supervisor that has independently decided to replace the worker can pass `:replace` with the observed generation UUID. The token belongs to the host. A new Run supplies its own funding.

```clojure
;; opts describes the same workflow, source and interpreter as the old desk.
(def replacement (p/open! (assoc opts :run successor-run
                                     :replace (get-in desk [:ticket :generation]))))
(p/pending replacement)  ;; Inspect a possible unresolved attempt before starting.
```

Stop the old service and join it when reachable. Its close cannot clear the replacement. If an old answer arrives late, the new worker can reuse it after checking the digest. A claim alone says nothing about spending. Inspect the ledger before treating a unit as spent.

Call `start!` once to run the queue on an owned virtual thread, or use `step!` for deterministic single-event delivery. The completion promise yields nil on shutdown or the exception that stopped delivery. A failed head stays pending. Inspect `pending`, reconcile any uncertainty and call `start!` explicitly to resume. A failed journal write fences the whole owner because the write may already have committed. In that case call `close!` and reopen from the journal before resuming. The desktop does not expose these supervisor operations.

`close!` fences admission, wakes the queue and any active reply wait, and waits for the service and native handler before releasing the workflow. A handler that ignores cancellation can delay close. A saved answer may outlive cancellation and will be reused on restart. Abrupt process termination relies on the journal and ledger for recovery.

The durable journal is authoritative. Wakeups and Spindel observations can coalesce. Use `capture!` under the room's quiescence fence to link a projection and pending head to prior room cuts, including experimental ancestry. Those exports contain synthetic case data and grant no authority.

The restart fixture uses three JVMs. The first saves an answer before the
cursor commit and interrupts a history export after the archive commits.
The second reconciles the original cut, reuses the answer without spending again, then loses
the next answer after charging. The third requires reconciliation and
processes the remaining untouched request. Each phase closes its wallet. It tests a controlled handoff. Abrupt process termination during provider I/O, distributed ownership and arbitrary interpreter restoration remain open. The current host replays its journal at startup and keeps a per-event digest index. Storage, retention, access control and bounded checkpointing need work before real use.

## Order of integration

1. Exercise this bounded room under Foerster with an externally supplied grader.
2. Persist the inbox, cursor, incremental projections and revision-bound human decisions. Restart across effect claims, results and uncertain outcomes.
3. Run the self-organizing team, organizational evolution and invoices through the same interfaces.
4. Consolidate the Dvergr primitives and specify conservation, replay and intervention properties against those examples.
5. Port the [full Simmis desktop](../src/is/simm/uis/web/desktop/main.cljs) incrementally. Keep the shared workspace, room navigation, history and review interactions. Adapt forms, roles, queues and actions per business. Treat this standalone page as a test fixture.

## Before a real deployment

Use the existing workbench's authenticated session and party checks. Bind a case to the correct organization. Persist the submitted revision and the human decision with actor, provenance and retention policy. Recheck the exact revision and current authorization at commit. Keep private case facts out of provider requests by default. Review access, confidentiality, retention and operational responsibilities with the intended users before collecting actual enquiries.

## Design decisions to carry forward

| Exercise | Evidence to preserve when porting a workflow |
|---|---|
| Offline interpretation | Stub and model both return a suggestion with content and a route. The UI receives no provider grant. |
| Inexpensive model | The worker gets one assessment and one native dispatch from its manager. |
| Live change | One stream consumes two requests. The second samples a new preference after the first invocation starts. |
| Fork | A child has an independent inbox tail and an explicit effect environment. A missing registration fails closed. |
| Intervention | The handler replaces the child's plan with a hold. The parent continues with the original plan. |
| External limits | The caller cannot add payer, grant, handler or resource fields to an accepted request. The transfer empties the manager's allocation. A new operation after exhaustion fails before the handler. |
| Replay | Two continuations explicitly granted the same operation share a single debit and result. A changed payload conflicts. A missing result after debit blocks redispatch. |

The adapter uses a process-local registry keyed by the actual world object. Unregister each world on teardown. A closed savepoint session is terminal for that exercise. Use a new work world for a fresh run. A fork's input tail needs its own close even when the parent closes after publication. The test performs both closes.

Preserve this distinction in the next port. The host can replace a provider at the next admitted operation. Updating the preference does not cancel an in-flight provider request. The continuous host supports a controlled handoff between Runs. Durable cancellation during provider I/O remains open. Keep the adapter local until the team and invoice workflows exercise those boundaries.
