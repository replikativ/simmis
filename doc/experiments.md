# Experiments and evaluations

Experiments run beside the desktop, in their own process and home. A passing
result does not deploy a change.

## Replay a collaborative experiment

Run `./runtime/examples/experiment-replay.sh` with JDK 22, Clojure CLI and Python 3.
Open the printed file locally. No browser login, server, remote model or live
application profile is required. The run uses temporary storage and publishes
a self-contained report only after its assertions pass. Each successful run
replaces `target/experiment.html`. Save a copy to retain a particular run.

The report contains the **operator's** view of a synthetic case. It includes
records a withdrawn reader cannot fetch. Never distribute it as a participant
view or point the rehearsal at real client data.

## Evaluate wiki maintenance

Use the [wiki bundle](../runtime/resident/is/simm/evals/wiki-maintenance)
to compare outputs on fixed cases. Include cases where leaving the wiki
alone is correct. A bundle evaluates its own tool profile. Test the live
schedule, permissions and prompt separately.

From the Simmis runtime directory, start a separate REPL with
`clojure -M:test`. Use a new Dvergr home for experiments. Never point this
at a desktop profile. The following example uses scripted answers and
does not contact a model provider.

```clojure
(require '[dvergr.catalog.room :as room]
         '[is.simm.workflow-eval :as ev])

(def wiki (room/read-dir "resident/is/simm/evals/wiki-maintenance"))
(def opts {:home "target/wiki-replay"
           :models ["fake/replay"] :fake-models? true :split "development"
           :source :development :budget-dollars 0.20
           :amount-dollars 0.60 :max-total-dollars 0.60
           :top-up {:dollars 0.60 :who "local" :why "Synthetic replay"}})
(def baseline (ev/evaluate! wiki opts))
```

A top-up adds funds to the isolated ledger. Omit it when reusing a funded
home. The runner calibrates before executing, disables automatic fault
retries, requires a complete scorecard and writes EDN and Markdown beside
the retained experiment. The CLI accepts a bundle directory and an EDN
file holding the same options. It runs in a separate process.

```bash
clojure -M:test -m is.simm.workflow-eval resident/is/simm/evals/wiki-maintenance options.edn
```

## Authoring in an authorized Memory

Use the native Dvergr folder layout in an ordinary Memory. For example,
`workflows/onboarding/` contains `workflow.edn`, `checker.clj`,
`calibration.edn`, `benchmark.edn` and `cases/<id>/`. Keep inputs under
each case's `fixtures/`, separate from `gold.edn`. Agents propose file
edits in their workspace. Inspect and adopt them before evaluation.

In a trusted host REPL with an already authorized project connection,
read an installed workflow from the current snapshot.

```clojure
(require '[is.simm.workflow-eval :as ev])
(def published (ev/from-memory @conn "onboarding"))
(select-keys published [:memory-revision :id])
(ev/selection published {:split "development"})
```

Keep hidden answers outside any Memory available to candidates. A dataset
split alone provides no confidentiality. Use only reviewed synthetic
material when testing with a model provider.

## Reproduce a shipping forecast repair

From `runtime/` with JDK 22, run

```sh
clojure -M:test -e "(require 'is.simm.shop-test) (let [r (clojure.test/run-tests 'is.simm.shop-test)] (System/exit (if (clojure.test/successful? r) 0 1)))"
```

The [test](../runtime/test/is/simm/shop_test.clj) uses a disposable room
and file-backed Memory. [The monitor](../runtime/examples/is/simm/shop/watch.sci)
records a forecast before accepting a later observation. The host is
responsible for authenticating and ordering the evidence. A hit resets
the miss count. Two consecutive misses hold the monitor for review.
This threshold is a demonstration policy, not a statistical drift test.

The [builder](../runtime/examples/is/simm/shop/repair.sci) tries changes
to capacity and backlog handling. Passing candidates face a second set
of cases before the host stages a proposed edit. This example adopts
that edit explicitly.

## Try a fictional company in the desktop

Start a local desktop with a fresh profile. In a second terminal, use the
same `XDG_STATE_HOME` and `SIMMIS_DESKTOP_PORT` as the running host. Run one
of these commands from the project root with Node 22 or later.

```sh
node runtime/examples/scenarios.cjs juniper
node runtime/examples/scenarios.cjs immigration
node runtime/examples/scenarios.cjs research
```

Use `all` for all three. These commands use the local reviewer's MCP bridge.
They create private rooms, post fictional messages, write linked pages and
submit one proposal per room. They do not approve proposals, evaluate code,
enable providers or change access. Anyone later given access will see the
example content. Use an isolated profile for experiments.

| Room | Try it |
|---|---|
| Juniper House | Run the cell in Stock.md. Compare the cost of two trays with Forecast.xlsx and Supplier.md and inspect the proposed order. |
| Maple Law · Intake | Compare the proposed contact with Intake.md. Adopt it, then follow the backlink from Intake.md to the customer record. |
| Research · Wiki evaluation | Run Protocol.md and open Cases.md. Both editors score two out of three. Review the change that separates different mistakes. |

Open **Proposals** to inspect the changes. The example scripts make the
submissions as the reviewer. The scores and inputs are fictional. For a
measured evaluation use the wiki bundle above.

Rerunning a scenario resumes missing steps using command receipts. It leaves
edited files and previous decisions in place. To start over, use a new
profile. To test installation, review, lost acknowledgements and replay
across a host restart, run `./scripts/test-desktop.sh --built --scenarios`
after building the desktop. This test uses a temporary profile and Chromium.
