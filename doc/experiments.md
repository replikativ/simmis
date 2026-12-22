# Simulations and evaluations

Open **Simulations** and choose an experiment by name and room. For Team
room, **Results** shows the comparison and **Scenarios** shows retained
alternatives. Access depends on the room. Inspect the source revision,
inputs and verifier before interpreting a result. A passing result does
not deploy a change.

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
and file-backed Memory. [The monitor](../runtime/resident/is/simm/shop/watch.sci)
records a forecast before accepting a later observation. The host is
responsible for authenticating and ordering the evidence. A hit resets
the miss count. Two consecutive misses hold the monitor for review.
This threshold is a demonstration policy, not a statistical drift test.

The [builder](../runtime/resident/is/simm/shop/repair.sci) tries changes
to capacity and backlog handling. Passing candidates face a second set
of cases before the host stages a proposed edit. This example adopts
that edit explicitly.

## Campaigns

Use the [optional examples](desktop.md#optional-examples) as the reviewer.

In **Campaigns**, **Run comparison** starts an offline Studio experiment.
Open a case to inspect its Attempt, parent Run, worker and settlement.
Select an earlier comparison by date, download the summary or start a
Research studio draft. Review the draft before posting. Three cases
cannot establish a winner. The recorded warehouse study is independent.

### Review a workflow in Campaigns

The editable part of this simulation is a nested screening worker. Its SCI
entry point receives a synthetic contact and returns a boolean.

```clojure
(defn main [{:keys [signed-up withdrawn]}]
  (and signed-up (not withdrawn)))
```

**Test a variation** forks the selected comparison. Edit the worker, or
supply a revision citation for a `.clj` file from Studio's native Memory.
For agent-authored code, first review the file proposal. Publishing the
file neither runs it nor changes the installed worker. A citation pins the
published bytes, revision, access generation and digest at admission.

The separate Kettle & Pine example compares weekly budgets in EUR under
different warehouse conditions. Saving a candidate doesn't buy ads.

The [study fixture](../runtime/resident/is/simm/desktop/warehouse.json)
extracts scenarios and demand draw count from
[Foerster Marketing's recorded report](https://github.com/replikativ/foerster-marketing/blob/6214db991e8e29512cb7fe85174d25f1eddef5c2/results/kettle-and-pine/warehouse/report.json)
under the [Apache 2.0 license](../LICENSES/Apache-2.0.txt). Simmis adds
the source commit and report digest. Run `python3 runtime/examples/campaign/warehouse-fixture.py`
with that repository adjacent to verify the projection. The comparison uses
four weeks of spending and five of carryover. The upstream study pairs the
1,000 demand draws with capacity samples in 4,000 simulations per state
(seed 101). This desktop does not refit the model.
