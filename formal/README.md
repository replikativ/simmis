# Simmis model checks

Run from this directory with Clojure CLI and JDK 22.

```sh
clojure -M:check
clojure -M:transport
```

The first checks [proofs](src/simmis/proof.clj) and [concrete traces](src/simmis/check.clj)
against the [executable definitions](src/simmis/model.clj). The second requires
a sibling spindel-distributed checkout and runs a JVM
[conformance probe](probe/simmis/transport.clj). Neither adds dependencies to the app.

## What the model answers

| Requirement | Statement and scope |
|---|---|
| Visibility | `observation-trace` preserves the invariant over arbitrary finite lists. If a value is visible, the observer is allowed and the accepted packet has the current epoch. Each replacement clears visibility and advances that epoch. |
| Ordering | `observed-progress` prevents the accepted basis moving backwards within an epoch. A delta also requires an exact predecessor. A new epoch can start from an earlier cut. |
| Room publication (V7) | `same-prefix` proves that a published position and a later room snapshot agree if its next slot is absent. Assumes contiguous slots, commit before publication and a monotone connection within one owner. The HTTP test `workspace-reads-an-acknowledged-prefix` exercises these assumptions and the wait on a gap. |
| Authorization | `dispatch-requires-authority` says a dispatch increment requires live mode, the effective right and a matching generation. |
| Fork isolation | `fork-isolated` says no finite sequence of policy changes, nested forks and dispatch attempts after a fork can increment its inherited count of live business admissions. |
| [Workflow admission](../doc/workflows.md) | For one occurrence initially at zero or one admission, `slot-at-most-once` bounds every finite trace by one. `claimed-stays-claimed` preserves a recorded admission across policy changes, retries and forks. |
| Accepting a [proposal](../doc/proposals.md) | `acceptance-requires-review` says that an attempt publishes only if the proposal is open, the person may still decide, the version is the one that they have seen, and the Memory is still in the state on which the merge was made. |

The [acceptance test](../runtime/test/is/simm/desktop/acceptance_test.clj)
asks this function in every attempt and compares its answer with what happens
to a real Memory. It varies the version, the right to decide and a change of the
Memory before or during the attempt. If the Memory moved meanwhile, the merge is
made again on its new state, which is a new attempt. The model does not say what
a merge contains. It assumes serialized publication, and excludes who the person
is and the durability of a transaction.

Each occurrence needs a stable key and persistent, serialized receipt. The
slot proofs assume both. They do not cover selecting keys or moving a cursor.
The feedback examples use a finite test allowance outside the proof.

A single observer represents a fixed principal, interest and branch until
replacement. A host represents one action on one target along one lineage.
Events are serialized at the gate where their consequences become visible.
Epochs are natural numbers in the model. Implementations need a fresh namespace
across restarts. The regrant example deliberately reuses an epoch to show how a
late packet would get through. A new transport connection alone cannot cover
an in-session permission change.

The transport probe runs two real Spindel signals through the receiving
Kabel strategy. It holds a merge open, withdraws and regrants one view while
the other advances, then resumes the old merge. The strategy must recheck the
new state before publishing. It compares every field of the observed projection
metadata with the model and checks payloads and callbacks separately.
No WebSocket, browser, authentication or domain store participates in this probe.

The check named `desktop-observation` compares the desktop reducer with the
interest model for delayed packets, a missing predecessor and a new grant.
It exercises the same CLJC function the browser calls. HTTP tests in
`server_test.clj` cover how the server checks grants and edits. Neither
check proves network delivery or browser scheduling.

## Assumptions and limits

The host supplies correct effective rights and binds packet origin, payload
and basis. A client learns of withdrawal through a trusted control event. The
model excludes data already disclosed, confidentiality of packets, policy
derivation, durable transactions, simultaneous writers, gap repair, liveness,
memory bounds and physical I/O. Dispatch counts admissions, not external
successes. Compute costs are outside the business dispatch counter.
[Memory limits](../doc/contracts.md#money-and-memory) rest on estimates of the
JVM and are tested, not proved.

These are independent interface models. There is no composed theorem about the
three implementations. Dvergr's
[delivery model](https://github.com/replikativ/dvergr/blob/b35535c7/formal/src/dvergr/formal/room/delivery.clj)
takes permission and matching evidence as inputs. Its
[ledger model](https://github.com/replikativ/dvergr/blob/b35535c7/formal/README.md)
covers conservation under separate premises. Spindel's
[fork model](https://github.com/replikativ/spindel/blob/1f773352/formal/README.md)
addresses state at a cut. None alone establishes that the application chose
the correct principal, projection or payer. Check those at the host boundary.
