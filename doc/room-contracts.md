# Room acceptance checks

The [runtime](../runtime/deps.edn) pins the published Dvergr release. Only optional source checks need sibling repositories.

## Replacement application

Run `./scripts/room-contracts.sh replacement` from the root with JDK 22,
Clojure CLI, Node 22, Chrome or Chromium (`CHROME_BIN`) and
`npm ci --prefix desktop`. This selects `memory schemas simulation programs
coding experiments resident resident-browser`. The last group builds the desktop and
exercises a fresh local profile across a restart. No live model credentials
are required. Run the cross-process
restart and takeover probes below when changing coordinator recovery.

Run `./scripts/room-contracts.sh experiments` for the offline evaluation checks.
They cover the [reference Memory](../runtime/test/is/simm/reference_memory_test.clj),
[wiki context](../runtime/test/is/simm/wiki_eval_test.clj),
[workflow comparisons](../runtime/test/is/simm/workflow_eval_test.clj) and
[Juniper House](../runtime/test/is/simm/shop_test.clj). These cases use
synthetic data and scripted model responses. They test the evaluation
machinery. Model quality still needs separate trials on held-out examples.

## Standalone room programs

Run the Simmis examples from the repository root with JDK 22 and Clojure CLI.
No browser, running desktop, client data or model credentials are required.

~~~sh
./scripts/room-contracts.sh simulation programs team restart
# Optional takeover probe on a shared local file store
./scripts/room-contracts.sh takeover
~~~

The `simulation` group runs the simulation, invoice, history and network suites.
The `programs` group runs the room and adapter tests. Include `team` and
`restart` to exercise handoff between fresh JVMs. To run the program tests directly from `runtime/`

~~~sh
DVERGR_HOME="$(mktemp -d)" clojure -J-Djdk.virtualThreadScheduler.parallelism=32 \
  -M:test -m is.simm.rooms.programs-test
~~~

## Optional upstream checks

The default baseline runs the same groups as `replacement`. Check out Spindel and Dvergr beside Simmis for the additional source suites.

~~~sh
./scripts/room-contracts.sh spindel runtime programs
# In a shell using JDK 27 for the optional numerical check
./scripts/room-contracts.sh raster
~~~

Run one upstream suite at a time per checkout. Dvergr shares its temporary directory across test invocations.

The runner prints Git identities for the checkouts it uses. Each result
applies to the selected combination of sources and published dependencies.

- `spindel` exercises local Spindel source.
- `dvergr`, `harness` and `runtime` exercise local Dvergr source with its
  pinned Spindel dependency.
- Simmis program groups always use the published library.

## Contract map

Use the [Spindel engine specification](https://github.com/replikativ/spindel/blob/v0.2.214/docs/engine-spec.md) and [Dvergr v2](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/doc/spec-v2.md) as the current contracts. [Programmable rooms RP1–RP6](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/doc/room-programs.md) describe the proposed extension. The checks below sample those contracts. Each row points to existing tests rather than defining a second implementation.

| Group | Observable behavior | Representative test |
|---|---|---|
| spindel | Signal deltas, suspension, operation cancellation, physical joins and bounded admission | [Await operations](https://github.com/replikativ/spindel/blob/v0.2.214/test/org/replikativ/spindel/tests/await_op_test.clj), [work](https://github.com/replikativ/spindel/blob/v0.2.214/test/org/replikativ/spindel/tests/work_test.cljc) |
| dvergr | M, K, F, B, E, RP1–RP2. Reviewed SCI lifetimes, visibility after durable admission, repeated messages, failed batches, memory and Datahike agreement, native cancellation, grant return, review freshness, settlement, replay, LLM turns and compaction | [Program runner](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/room/program_test.clj), [batch publication](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/runtime/group_commit_bus_test.clj), [wallet closure](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/resource/wallet_closure_test.clj), [compaction](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/chat/compaction_test.clj) |
| harness | Run-tree visibility, prompt admission with output and tool overhead, training evidence that distinguishes model verdicts from infrastructure faults and reports dropped effects | [Turn admission](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/chat/agent_test.clj), [trajectory export](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/agent/evaluation_acknowledgement_test.clj) |
| simulation | Organizational variation, history, network, coupled processes, invoice, runtime and review | [Suite](../runtime/test/is/simm/simulation/suite.clj) |
| programs | RP1–RP5. Intake, revisions, authorization, metering, deterministic SMC, invoice approvals, nested review, interpreter reload/reset, retained rejected designs and organizational evolution | [Suite](../runtime/test/is/simm/rooms/programs_test.clj), [room review](../runtime/test/is/simm/simulation/room_test.clj), [inference](../runtime/test/is/simm/intake/room_test.clj) |
| restart | RP4. Separate JVMs hand off a saved answer, an uncertain debit and untouched work to a newly funded run | [Intake restart](../runtime/test/is/simm/intake/process_test.clj) |
| takeover | RP4. Two live JVMs, one machine-fenced Datahike file store. The original generation loses permission to dispatch, append and reserve. Its release leaves the successor current. | [Ownership probe](../runtime/test/is/simm/rooms/ownership_probe.clj) |
| team | RP4. A coordinator loses an acknowledgement, is replaced, then verifies no work remains in a third JVM | [Team handoff](../runtime/test/is/simm/simulation/team_test.clj) |
| desktop | Existing authenticated RPC inventory and control-plane permissions | [Control matrix](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/authority/control_plane_matrix_test.clj) |
| browser | Existing browser suite including old-session callbacks, offline roster changes, pending scope revocation and tab reconciliation | [Epoch cases](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/web/desktop/db_signal_epoch_test.cljs), [roster](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/uis/web/desktop/roster_notify_epoch_test.cljs) |
| raster (optional) | Compiled observation, derivative and agreement of inferred estimates with a reference likelihood | [Raster fixture](../runtime/optional/is/simm/simulation/raster_test.clj) |

Raster uses the newer ClassFile API and the preview options in the [numerical test alias](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/room-dynamics.md). JDK 22 cannot load that compiler.

The room tests exercise the desktop adapter in process, including read-only projection, restart and stable decision receipts.
The [desktop rehearsal](desktop-port.md#test) also tests the production browser bundle with a fresh profile and a host restart.

## First checkpoint · 13 December 2026

Production sources were unchanged from Spindel `03206554`, Dvergr `7cc6a886` and Simmis `f5e6f89`. The new owner tests are in Spindel `f65db947` and Dvergr `fbb1bef0`. Groups were run separately on this machine. Dvergr and harness ran in separate JVMs. The first combined command selected those same 17 targets. The browser suite used Node 24 and a temporary Chromium headless profile with the test-only sandbox override for loopback fixtures. Do not enable that override for interactive use.

| Passing evidence | Tests | Assertions |
|---|---:|---:|
| Spindel | 36 | 167 |
| Dvergr | 244 | 1,529 |
| Harness and trajectory | 4 | 36 |
| Room programs | 18 | 235 |
| Desktop permissions | 9 | 2,095 |
| Browser | 581 | 4,102 |
| Optional Raster on JDK 27 | 2 | 11 |

The separate process scripts count assertions directly. Intake checked 8 at seed and 23 after restart. Team checked 22 at seed, 23 at replacement and 23 at final verification. The final coordinator replay returned only `:done`. The three initial failures are excluded from the passing counts. This is a focused baseline. It does not include the full engine, retention census or live model suites.

## Phase B changes

Dvergr now runs the [concurrent replay checks](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/replay_contract_test.clj) as ordinary tests. At the first checkpoint two readers sharing a replay ID could both consume the first answer. The checks cover distinct answers, one remaining answer, exhaustion, recorded errors, independent keys and byte-array isolation. Replay remains scoped to one process.

The runtime group also checks branched conversation history and peer relay, prepared registration, orphan recovery and exact-incarnation close. The original counts above are historical. The first Phase B checkpoint used Dvergr `9ecc753f` and selected 22 targets.

At this checkpoint the focused Dvergr run covered 12 namespaces (197 tests, 1,070 assertions) and the Simmis programs group passed 18 tests with 235 assertions on JDK 22 and Spindel 0.2.212. The standalone replay patch also passed 3 tests with 9 assertions on Dvergr `81140067` with Spindel 0.2.204. These runs did not repeat the entire Phase A baseline.

### Recovery and accounting checkpoint

Against Dvergr `7bc0d932`, the combined runtime group now selects 24 targets. The two additions exercise a refused [orphan update](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/agent/run_test.clj) and [successor funding](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/agent/resume_funding_test.clj). Include the updated Dvergr chat schema when upgrading an existing room. The store uses `:message/write-id` to recognize its own committed transaction after a lost acknowledgement. Historical envelopes remain readable without a backfill.

Check task outcome, world settlement and wallet closure separately. A pending seal prevents a successor from acquiring a new grant against an unresolved return. The [native cancellation fixture](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/agent/sci_program_test.clj) verifies that an interrupted worker retains the grant until it acknowledges exit. These checks exercise Dvergr's existing Run owner. The RP2 adapter is checked separately below.

The focused Dvergr run covered 23 namespaces with 363 tests and 2,050 assertions. The separate chat schema tests passed 2 tests with 8 assertions, covering a legacy message and an inherited fork. Simmis programs passed 18 tests with 235 assertions. The 24-target selection was checked separately. This checkpoint did not repeat the full desktop baseline.

### Native room effects

At this checkpoint the runtime selector had 26 targets, including the [adapter](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/room/effect_test.clj) and original Run ownership. The [intake checks](../runtime/test/is/simm/intake/room_test.clj) exercise funded replay without live fallback, controller refusal before debit, payer cancellation while native work holds the grant and isolated SMC. Keep the optional live subscription test separate. The desktop still uses its pinned stack.

With Dvergr `807e7d8b` and Spindel `0.2.212`, the focused Dvergr checks passed 72 tests with 427 assertions. Simmis passed 21 program tests with 271 assertions. Separate restart exercises covered intake recovery across two JVMs and coordinator replacement across three. The optional synthetic Luna check passed 13 assertions with one live dispatch before the final cancellation guard change. The offline checks were repeated after that change.

### Passive observation and supervised delivery

Against Dvergr `557fc0ca`, the programs group passed 25 tests with 340 assertions. The [observation checks](../runtime/test/is/simm/desktop/observation_test.clj) now run in `programs`. They cover read-only reconstruction and listing, startup before the first client, an unrelated workflow, a new party with no journal and a failed debit-backed assessment across reopen. The [process checks](../runtime/test/is/simm/intake/process_test.clj) hold a native handler open during shutdown, verify exclusive ownership and recover its answer without another debit. The earlier synchronous desktop loop is removed. Reverting to `1fd9c14` restores the original observation defect.

### Bounded producer cancellation

On Spindel `f65db947` a registered writer could never join after cancellation, even after processor shutdown. At `1f773352` the [bounded work tests](https://github.com/replikativ/spindel/blob/v0.2.214/test/org/replikativ/spindel/tests/work_test.cljc) cover cancellation while full, another producer waiting on bytes, and readiness or close claiming the notification first. The remover settles the registration once. Cancelling a producer does not release an accepted job's capacity.

The local `spindel` group passed 38 tests with 195 assertions. The work and await-op namespaces with Rule R enabled passed 22 tests with 120 assertions. The Node release suite passed 613 tests with 6,857 assertions. These checks exercise the bounded-work branch. Dvergr still uses its published Spindel version and its own SCI work controller.

All three Phase A probes now run under their owners in `spindel`, `runtime` and `programs`. The temporary gap runner has been retired. This promotion does not establish durable multi-owner recovery or desktop parity.

### Shared serial delivery

Dvergr `7f3ee41d` owns the [stream lifecycle](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/src/dvergr/room/delivery.clj) for intake and invoice policy. The runtime group includes the [delivery tests](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/room/delivery_test.clj). The focused Dvergr run covered delivery, room effects, native cancellation, Runs and wallet closure (70 tests, 478 assertions). The Simmis programs group passed 28 tests with 392 assertions. The separate invoice suite on the default runtime dependency passed 6 tests with 60 assertions.

The [invoice checks](../runtime/test/is/simm/rooms/programs_test.clj) admit another request while a company experiment waits, hold that experiment open during cancellation and verify that a replacement cannot retry an uncertain debit. They also reject changed evidence for the same proposal and exercise a lost acknowledgement on both sides of the result write. A failed write requires reopening the workflow. The process-local claim and separate company store still preclude a general multi-owner guarantee.

### Durable replacement

Dvergr `964712a6` passed 46 focused tests with 402 assertions across ownership, delivery, effects, Datahike participants and wallet closure. Simmis passed 32 program tests with 443 assertions. The restart check passed 8 seed and 23 restore assertions. Both processes passed the [takeover probe](../runtime/test/is/simm/rooms/ownership_probe.clj) on a shared local file store. See [replacement boundaries](room-programs.md#replacing-a-worker) for what requires manual reconciliation.

### Architecture checkpoint

See the [RP1–RP6 assessment](room-programs.md#architecture-checkpoint).
The programs suite passed 35 tests with 482 assertions on the sibling
Dvergr `964712a6`. The [nested fork](../runtime/test/is/simm/intake/room_test.clj)
checks a superseded endpoint. [Process tests](../runtime/test/is/simm/intake/process_test.clj)
exercise actual Foerster resampling inside one admitted assessment, replacement
before the answer returns, replay with missing or conflicting evidence and a
late answer racing abandonment. Synthetic scoring uses log potentials.
No external provider or training update is involved.

The intake restart now checks 8 assertions at seed, 10 at interruption and
16 after recovery. The coordinator passed 22, 23 and 23 assertions, ending
with only `:done`. The optional JDK 27 Raster group passed 2 tests and 11
assertions. This checkpoint did not exercise the browser or a live provider.

### Decision receipts and recovery

Dvergr `8061361a` pairs Spindel 0.2.214 with Foerster 0.2.154. The
resident aliases resolve both released jars. The original desktop remains
on its existing dependencies. The focused Dvergr inference, steering,
SCI and room checks passed 51 tests with 230 assertions. The Raster group
passed 2 tests with 11 assertions on JDK 27.

With [cross-store commands](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/src/dvergr/room/commit.clj) at
Dvergr `38c6004b`, the runtime group passed 345 tests and 2,247 assertions.
The programs suite passed 36 tests and 511 assertions.
The three intake JVMs passed 10, 14 and 16 assertions. The first leaves a
committed archive cut with control completion interrupted. The next checks
that takeover remains blocked until reconciliation, then replays the same
command and verifies exactly one cut. These are controlled interruptions.
The synthetic adapter trusts the authenticated RPC to supply the actor.
No signed-in browser or live provider was exercised at this checkpoint.

The capacity cancellation regression fails twice on both stock Spindel
0.2.212 and 0.2.214. Loading only the local work controller from
`1f773352` over the 0.2.214 engine passed 9 tests and 76 assertions.
Keep this as a separate upstream fix before adopting that controller.

### Delegated evolution

With sibling Dvergr `38c6004b`, the programs suite passed 38 tests and 510 assertions.
The [campaign checks](../runtime/test/is/simm/rooms/programs_test.clj)
delegate 8 of a manager's 10 units, spend 4 and 2 across two generations,
then return unused funds through the manager. Replay under a successor
checks the original charge and retained results. Cancellation holds both
wallets until scoring exits. An unresolved charge blocks another draw.

The team JVMs passed 26, 26 and 25 checks. The lead resumed the same
assignment after installing the auditor and finished without a new grant.
Standalone search passed 3 tests and 57 assertions against the pinned
runtime. These exercises use synthetic scores. Independent child-room
settlement, takeover after a campaign owner crashes and recovery of missing
meter evidence remain open.

### Shared SCI runner

With Dvergr `aa914c46` on JDK 22, the serial `runtime programs` run passed
350 tests with 2,271 assertions and 38 tests with 510 assertions respectively.
The separate team exercise passed 26, 26 and 25 checks. The runner owns
dedicated worlds, including failed startup and timed-out result waits.
Intake keeps its caller-owned inference world and application-specific effects.
No signed-in desktop session or live provider was used.

### Listening turns and paid operations

On JDK 22 the expanded runtime suite passed 401 tests with 2,571 assertions
for Dvergr `2d7aba8f` and the runner in Simmis `8b68803`. The listener
uses one control path during and between calls. Check cancellation after a
tool round, silent budget waits and typed memory probes without paid turns.

Dvergr `3820a8fa` passed the focused effect, ownership and funded operation
checks (7 tests, 64 assertions). These cover expired and inherited bindings,
invalid prices and schemas before reservation, a successor replaying the
original debit and a lost answer requiring reconciliation. The Simmis
meter implementation was removed. Keep desk journal encoding and domain
reconciliation in Simmis. The stored operation keys and answer rows are
unchanged. Revert the host migration before rolling back Dvergr.

The migrated program suite passed 38 tests with 510 assertions before
and after the stricter meter validation. Intake restart passed 10, 14
and 16 checks across JVMs. Team startup, replacement and verification
passed 26, 26 and 25 checks. These exercises used synthetic work.

### Speaking agents and resumed hires

Dvergr `3ea8c248` on JDK 22 passed the expanded `runtime` group with
410 tests and 2,707 assertions. A separate overlapping run of program,
resume, evaluation spend, listener and budget suites passed 134 tests
with 863 assertions. These used scripted model calls.

The listener previously published partial text after an error. A resumed
hire also attributed a restored tool call to the successor. The checks
now require failure without a conversational reply and one activity row
per original tool call, attributed to its own Run. Later context overflow
must wait for a racing summary and recheck fit before enabling synchronous
compaction. The bounded hire and the evaluation protocol share the step
ceiling and dispatch scope.

### Funded SCI speaker

With Dvergr `7468d073` on JDK 22 the `runtime` group passed 412 tests
with 2,807 assertions. The [speaker exercise](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/resource/wallet_closure_test.clj)
uses a Datahike listener Run, gateway dispatch units and real reply settlement
with a scripted transport and tool. It checks late usage after cancellation,
the return of unused authority, denied duplicate steps, forged completion,
silent and failed publication, and pausing before and after tool use.
A separate test covers a late compaction charge during pause.

### Continuous listener sessions

With Dvergr `724dec50` on JDK 22 the `runtime` group passed 416 tests
with 2,891 assertions. The listener can apply corrections between exchanges.
Changing the model may replace the SCI world while preserving the Run's
grant and step ceiling. Cleanup must finish before a reply is published.
Cancellation exercises the same cleanup after the owned task joins.

The [funding adapter](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/test/dvergr/room/speaker_support.clj)
remains test-only. Two queued messages received separate Runs. After an
orderly reopen against the same Datahike connection in one JVM, restoring
history spent nothing. A new message used a fresh grant and saw each prior
exchange once. This leaves paid compaction, monetary settlement and a crash
during an unacknowledged provider call unverified. No live provider was used.

### Paid summaries and incomplete usage

With Dvergr `5932f29a` and Spindel `1f773352` on JDK 22, the expanded
`runtime` group passed 473 tests with 3,281 assertions. See the
[exchange cost contract](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/doc/room-cookbook.md#what-did-an-exchange-cost).
The offline speaker tests send synthetic streams through the OpenAI
adapter. At the fixture's registry rates a summary and an answer each
cost 23 microdollars for 50 uncached input, 50 cached input and 10 output
tokens. The same usage without a cache hit would cost 32 per call.
The ledger returns unused reservations and retains the bound for a lost
attempt. A definite refusal after a lost attempt cannot make the earlier
usage known. Tool calls and judge reports preserve that distinction.

For Simmis, show the amount held, the known cost and whether the total
is complete separately. The local harness comparison informed this guidance.

* OpenCode `d58ab5d7`, `packages/core/src/session/usage.ts`, prefers an
  explicit provider charge, including zero, to a catalog estimate.
* Codex `dcfcefa`, `codex-rs/protocol/src/protocol.rs`, distinguishes cached
  and uncached input from the full context size.
* Hermes `0505d2b4`, `persistence/conversation/usage.py`, retains estimated
  and actual cost, source and pricing version separately.

Dvergr still uses catalog prices. The next useful comparison is the
amount held and the rate of denied calls at different enforced output
limits, alongside answer quality and truncation. The tests do not
measure production cache hit rates, invoice accuracy or crash recovery
during a remote call. No provider credentials were used.

### Programmable continuation

On JDK 22 with Spindel `1f773352`, the runtime sweep during development
passed 478 tests with 3,462 assertions. After the final review the expanded
`harness` group passed 20 tests with 205 assertions against Dvergr
`174d44d4`. The full checkpoint, resume and room program namespaces also
passed 21 tests with 179 assertions. These suites overlap.

Dvergr `174d44d4` adds [two opt-in speaker programs](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/doc/room-cookbook.md#which-native-code-can-the-speaker-replace).
The host admits each exchange, owns money and controls publication.
The listener stays alive across corrections. A bounded hire runs a
finite decision at a saved gap. The paired listener exercise compares
activity, replies, usage and debits in independent rooms. The resume
exercise covers the absolute step ceiling, reviewed source identity,
the one-shot output reminder and explicit host authorization after a
failed decision. A paused evaluation cannot certify success.

Simmis should distinguish a waiting listener from a stopped hire.
For a stopped hire, show the checkpoint step and reason, and offer
resume only through a host that can supply the pinned source and fund
the successor. Opening a view must never resume a Run. The [recovery
contract](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/doc/runs.md#resuming-a-run) makes this an explicit
decision even if the prior program never answered. A new checkpoint
format after an output reminder requires an updated host.

The funding fixture uses scripted providers. The Simmis desktop still
needs an explicit product funding policy and recovery for ambiguous
provider outcomes before enabling paid speakers.

### Room communication

Dvergr `bd1e5c0b` adds [authorized SCI messaging](https://github.com/replikativ/dvergr/blob/baf15e13b0d4469541de490840410b5e39d133eb/doc/room-cookbook.md#communicating-on-the-room-bus).
Use the existing room thread projection for participant replies and
supervisor notifications. A message attributed to a Run can be an
intermediate update. Read the durable Run outcome for completion.
Sending across rooms begins a new thread. Access to a parent room
requires its own route and authority.

The runtime group includes the coordinator round trip, nested review,
membership revocation, reserved host identities and room effect filters.
Two overlapping focused runs on JDK 22 passed 20 tests with 152
assertions and 20 tests with 361 assertions. They include a funded
speaker notifying its manager with zero model calls, a correction
before a pause and refusal of a premature reply to the caller.

### Continuous room programs

The `runtime` group includes the Dvergr resident, continuation and capability
contracts. Run `./scripts/room-contracts.sh programs team restart` on JDK 22
for the Simmis examples using the published dependency.

* [Team](../runtime/resident/is/simm/rooms/team.clj) commits one assignment
  at a time. The host checks the admitted request and the lead's current
  request, and rejects acknowledgement before execution. The three JVMs
  interrupt replacement, recover the same assignment and verify completion.
* [Evolution](../runtime/resident/is/simm/rooms/evolution.clj) commits selected
  parents after each generation. The host limits evaluation to the admitted
  generation and checks the committed state against funded trial evidence.
  The reviewed source is part of the campaign identity. Use a fresh campaign
  UUID for the new source and preserve the previous revision for old replays.
* [Intake](../runtime/test/is/simm/intake/process_test.clj) checks that
  seeded Foerster inference and the live desk use the same program digest.
  A successor recovers the funded handler's evidence after replacement.
  The desk keeps its existing journal and reviewed source.

On JDK 22 with Dvergr `fa43dbee` and this integration based on Simmis
`cf78bcc`, the `runtime` group passed 501 tests and 3,682 assertions.
The team JVMs passed 26, 26 and 25 checks. Intake passed 10, 14 and 16
checks across seed, interruption and restore. Both restart scripts exited
successfully on a clean rerun. The `programs` group passed 40 tests and
521 assertions.

## Checkpoint discipline

Before changing an owner, name the relevant contract, run the affected groups and record revision, failures and unknowns. At handoff, use an independent review to challenge the schedule, crash window, authority and evidence. Require the same checks on the candidate plus a regression for the specific bug. Identify the old path removed and the rollback point. Keep a single writer for a real operation.

Business products can specialize Simmis rooms, forms, policy, roles and delivery adapters. Test fixtures stay synthetic. Training experiments should reuse recorded execution identity, grader revision, score, ancestry and costs. A workflow decision does not authorize training on its data. The current evidence covers simulated scoring, resampling, numerical gradients and trajectory export separately. It does not demonstrate agent training, improved policy quality, production tenant isolation, durable multi-owner fencing or cross-store atomicity.

## Release rehearsal · 2026-12-22

With Dvergr 0.2.425 and the bundled starter, the optimized build completed
without warnings. The offline experiments passed 29 tests (526 assertions),
the coding fixture passed 1 (32 assertions) and desktop logic passed 63
(364 assertions). The resident suite passed 146 tests (2,748 assertions).

The [browser test](../desktop/test/browser.cjs) used a disposable profile.
It verified independent users, lost approval acknowledgments, withdrawal of
a pinned view, and a local SCI assistant replying in the transcript. After
restarting the host it dropped the response to a successful note adoption.
MCP replayed the execution command and the desktop retried it. Both observed
the same published revision. Navigation previews are excluded from message
assertions.

These checks use separate fixtures. The [S7 case](simmis-spec.md#s7-reference-scenario)
still needs to connect a charged Run, the review decision, delayed delivery
after regrant and a rejected benchmark fork to one source revision.
