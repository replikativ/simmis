# A room that improves its own simulation

A simulator is a program a room can develop, test and propose. The same
loop can improve a wiki editor, an agent's instructions or its search
strategy. A change to the evaluator itself needs separate review. Keep
the old evaluator and examples fixed when comparing two candidates.

## One execution model

* Simmis supplies authorized Memory snapshots, source files, the review
  surface and the decision to adopt. Pin the source of the builder as
  well as its product. Use the existing Geschichte proposal path.
* Dvergr runs the resident, builder and isolated children. It owns
  delegation, resource settlement, the host evaluator and Attempt
  evidence. Reuse the nested repair pattern in Dvergr's
  `agent/sci_program_test.clj` and `doc/trajectory-semantics.md`.
* Foerster represents uncertainty over edits or over the modeled world.
  A posterior over demand and a search over programs answer different
  questions. Sampling an edit carries no authority to install it.
  Enumerate small finite choices. For larger search, retain Attempt IDs
  when resampling, as in Dvergr's `benchmarks/coding_foerster.clj`.

Earlier Simmis knowledge batches and benchmark resolutions distinguished
claims from verified artifacts. Preserve that distinction through Dvergr's
episode export. The Simmis simulation and room evolution examples already
cover populations and generations. This example adds no scheduler, score
store or inference engine.

## Reproduce the repair without a provider

From `runtime/` with the sibling Dvergr checkout and JDK 22, run

```sh
clojure -M:test -e "(require 'is.simm.shop-test) (let [r (clojure.test/run-tests 'is.simm.shop-test)] (System/exit (if (clojure.test/successful? r) 0 1)))"
```

The [test](../runtime/test/is/simm/shop_test.clj) uses a disposable room
and file-backed Memory. [The monitor](../runtime/resident/is/simm/shop/watch.sci)
records a forecast before accepting a later observation. The host is
responsible for authenticating and ordering the evidence. A hit resets
the miss count. Two consecutive misses hold the monitor for review.
This threshold is a test policy, not a statistical drift test.

The host feeds the signal to [investigate!](../runtime/resident/is/simm/shop/experiment.clj).
A change to the Memory head invalidates the signal. The
[builder](../runtime/resident/is/simm/shop/repair.sci) evaluates the
original shipping function, uses its failed checks to choose an edit
space and enumerates two alternatives. The original ignores capacity
and backlog. The partial repair caps arrivals. Only the third version
also ships waiting orders. Each candidate passing the five development examples runs again on six
different examples. All child worlds are discarded.

The builder returns two Attempt IDs. The host checks parentage, settlement,
program, verifier, inputs and checks before taking source from the
matching certified episodes. A freshly authorized grant and unchanged basis are
required to stage the edit. The test explicitly adopts the proposal,
then shows that a second evaluation leaves the passing model alone.

The default path uses deterministic edits. A passing candidate can still overfit. The observations trigger
investigation, they do not train the simulator. The fixture neither
subscribes to real sales nor refits on a timer. A live supervisor must
persist the observation cursor and deduplicate review requests before
spending, resolve grants again and register proposals for human review.

## Let a model write the alternatives

The same SCI builder can ask an explicitly granted model to write both
alternatives. Foerster enumerates two coding strategies. Calls happen
after enumeration so replaying a search branch cannot itself dispatch
a model. The first passing candidate in enumeration order wins the tie.
The order says nothing about which implementation is more efficient.

For a synthetic pilot in a runtime test REPL, the following call spends
provider quota. Use an unused directory with an existing parent.

```clojure
(require '[is.simm.shop-test :as shop])
(def result (shop/pilot! "shop-pilot-01" "codex-subscription-luna-6"))
(select-keys result [:room :run :status :balance :unchanged? :value])
(get-in result [:proposal :notes 0 :after])
```

The pilot pays 100,000 microdollars into a new disposable room. Dvergr
allocates that amount to the builder and returns the remainder. Two calls
are the experiment design. The host grants only that model and charges
subscriptions at list price. The simulator children have no model or
tool grant. The pilot returns the archived proposal to the REPL without
posting it to the desktop or changing the original Memory. Save the
returned evidence separately if you need to inspect it later.

The supplied builder sends source and development checks to the model.
It sees the validation inputs itself, so they are a generalization check,
not a secret test set. Only grant a model to reviewed builder code.
The automated test substitutes a priced local model and verifies that
a memorized answer passes development but fails validation. A live Luna
pilot produced two passing patches and spent 190 microdollars at list
price. This exercise measures a narrow function repair, not autonomous
discovery of a shop model.

## Wiki evidence

The [synthetic history](../runtime/resident/is/simm/shop/history.edn)
compiles to twelve independent wiki tasks, four per split. Disputes,
corrections and repeated evidence test citations, protected content,
cross-page consistency and when to leave the files alone. The dates
order the examples. They are not a continuous shop ledger.

From the [workflow evaluation REPL](workflow-evaluation.md#running-a-comparison)
reuse the scripted options with a fresh home and a budget for four cases.

```clojure
(require '[is.simm.shop.dataset :as shop])
(def pack (shop/bundle))
(ev/selection pack {:split "validation" :cases ["invoice" "delivery"]})
(def development
  (ev/evaluate! pack (assoc opts :home "target/shop-replay"
                           :amount-dollars 1.0 :max-total-dollars 1.0
                           :top-up {:dollars 1.0 :who "local" :why "Shop replay"})))
```

The scripted control exercised all development cases. In a separate
one-repetition pilot, Haiku and Luna each passed invoice correction and
delivery revisit. Four attempts are insufficient to rank providers.
Only checker controls ran on the held-out split. Keep the split outside
the builder's input when tuning. To inspect both comparisons, export a
vector of paired reports as described in the workflow guide.

## Independent warehouse study

Use the sibling foerster-marketing checkout at
`6214db991e8e29512cb7fe85174d25f1eddef5c2`, JDK 25 and Python with NumPy.
The Raster build used here requires a newer JDK than the desktop.
Run from that checkout with a fresh output directory.

```sh
set -e
out=$(mktemp -d)
study() {
  clojure -J-Xmx3g -J-Xss4m -J--enable-native-access=ALL-UNNAMED \
    -J--add-modules=jdk.incubator.vector -M:examples -m kettle-and-pine.core "$@"
}
study fit calibrated "$out/model"
study warehouse "$out/model" "$out/warehouse"
python3 study/warehouse_check.py check examples/kettle_and_pine/data/warehouse.json \
  "$out/warehouse" examples/kettle_and_pine/data/calibrated.json
```

This synthetic study uses its own calibrated data. It does not infer sales
from the wiki cases. The desktop still shows its recorded projection.
Keep the fresh posterior and paired draws outside Git. Before connecting
this to a room, preserve the input revisions, fitted posterior, diagnostics,
seeds and comparison as reviewable evidence under the same Run.

## Monday at Juniper House

Juniper House is a fictional kitchenware shop in Victoria, BC. In the
[fixture](../runtime/resident/is/simm/shop/company.edn), one accepted
order needs one parcel. There are no cancellations or stockouts.
Returns from previous orders do not enter this queue. The final four
weeks of the order book have two versions. In one, demand falls below
capacity. In the other, the team has 681 orders waiting by Monday.

The [analyst](../runtime/resident/is/simm/shop/diagnose.sci) sees the
brief and order book at a pinned Memory revision. It picks a question
within a small taxonomy. The alternative history is a control. Only a
dispatch diagnosis on the main history can commission a shipping repair.
Another diagnosis ends the exercise with the question and evidence.
The analyst does not see the other history or the implementation.
The program is still responsible for the choice of available models.

In a trusted runtime test REPL, this exercise uses provider quota.

```clojure
(require '[is.simm.shop-test :as shop])
(def study (shop/company-pilot! "juniper-01" "codex-subscription-luna-6"))
(select-keys study [:baseline :quiet :selected :balance])
```

Each Run can temporarily reserve up to 90,000 microdollars from the same
100,000 microdollar room grant. An earlier 25,000 allocation was too small
for the provider's dispatch reservation. The remainder returns on settlement.
Never rerun a paid experiment to reopen its display.

For a successful repair set `SIMMIS_SHOP_STUDY` to the absolute path of
the retained `juniper-01/reported-study.edn` before desktop startup.
The host creates a private **Juniper House** room with Mira and its own
Memory. It does not turn on a model or transfer the pilot's wallet.
Open **Simulations → Juniper House** or call `simmis_shop-study` with
the new room ID. A recording without a report (`study.edn`) remains
available as an interactive view in Research studio.

The proposed SCI function runs inside a new discarded Dvergr world.
It computes shipments each week and the next week starts with the
unfilled orders. The host checks all 72 transitions against conservation
and capacity before displaying them. Pick a weekly order count, number of
additional shifts and newsletter setting. The comparison holds underlying
demand constant and removes both interventions. The estimate of 100 new
orders per newsletter is untested. All amounts for the shop are Canadian
dollars. Costs omit existing payroll and do not imply profitability.
This is a deterministic stress test. No probability is assigned to a
demand level, and nothing in the viewer books shifts or buys advertising.

### From the Run to chat

A successful company pilot asks the analyst for a Markdown note about
one fixed comparison (700 weekly orders). The analyst sees the six
matching outcomes and simulator source. The host appends the exact
source as fenced Clojure and archives a proposed Memory note using
the normal Geschichte draft path. The parent Memory stays unchanged.
The proposal is an archived change with a revision and digest. It is
not an adopted page or a durable live branch.

The host posts a summary in the isolated pilot room with a stable
message ID derived from the room and report Run. In a closed pilot,
`(shop/report! "juniper-01" "codex-subscription-luna-6")` resumes from
`study.edn`. When `report.edn` already exists, the host reuses it.
A crash between provider completion and saving the draft can still
require reconciliation. Inspect the original Run before retrying.

### Reviewing the recorded work

The desktop uses the report Run ID to identify the demo room. It commits
the synthetic inputs, starter and experiment drivers to the native Memory
once. The host stages the recorded simulator and report together in a
temporary fork and archives a single ordinary proposal under the installer’s
identity. The original pilot and its two unmerged proposals remain separate.
The local proposal has its own base, submitted revision and decision.
Only accepting it publishes both files. Reopening the demo reuses the
receipt, including after a rejection or adoption.

The summary is a durable room post. The room administrator can expand
**View source** for the exact submitted `Experiments/Shop/ship.clj`,
**View report** for the Markdown note and **View Run** for the original
pilot IDs, evaluation checks and aggregate list price. **Review changes**
opens the room’s normal comparison. **Explore simulation** pins the
recorded report. Editing the live code or changing scenario controls
does not alter the recorded results. The answer is model output.

The trusted export is still required at startup to render the interactive
card. It supplies historical evidence, not a resumable local Run. Without
it the message, proposal and Memory persist. No Markdown or code block
in the card launches work.

### Probabilistic demand and a room inside inference

The desktop gives ordinary chat assignments the existing Dvergr
`:foerster/inference` extension. Wiki maintenance does not request it.
A scripted provider test exercises `infer/run` through the actual
`clojure_eval` tool. The recorded Luna call was a separate, budgeted
SCI author Run in a synthetic pilot. It received the shop brief, five
order counts and an interface for a four-week forecast. It received
no later counts. [Its answer](../runtime/resident/is/simm/shop/demand.sci)
is kept verbatim. The host provides imports, the runner, the staffing
policy, the evaluation and the view.

Reproduce the experiment without an LLM from a runtime test REPL.
Choose a fresh directory. Use the original author receipt in place of
the local candidate map if recording attribution for a live demo.

```clojure
(require '[is.simm.shop-test :as shop]
         '[is.simm.shop.benchmark :as bench]
         '[is.simm.shop.forecast :as forecast])

(def result
  (shop/with-shop! "forecast-01"
    (fn [room _]
      (bench/study! room {:text (forecast/source "demand")
                          :model "Recorded source"}))))
(spit "forecast-01/forecast.edn" (pr-str result))
```

For a **paid** new candidate install the synthetic inputs with
`(shop/install! conn false)` and call
`(is.simm.shop.company/author-demand! room @conn {:model "codex-subscription-luna-6" :microdollars 90000})`.
Inspect the returned source and retain the receipt before running it.
The author call stays outside all particle loops. Evaluate candidates
in a discarded SCI hire without tool or model grants. Only the trusted
dispatch program runs through Dvergr's host-side `room.program/prepare`.

The holdout Run fits weeks 1–5 and scores weeks 6–8 using the continuous
ranked probability score. The point baselines repeat the last observation
or extrapolate the average weekly increase. For a point forecast this
score equals absolute error. Then two fits use all eight weeks with
256 SMC particles each. For each fit Foerster samples 128 complete paths
from its weighted posterior. Each particle runs a finite dispatch room.
A nested eight-draw predictive calculation estimates demand before the
room consumes each week's actual orders. Its seed is shared across rooms
for each week. It does not update the demand model from simulated orders.
All fixed policies replay the same realized paths. The 1,000-order
threshold is an illustrative stress test, not a service commitment.
The illustrative policy uses the sixth ordered draw and caps staffing at
two extra shifts. It can lose to a fixed schedule. There is no newsletter
or estimate of profit in this comparison.

The model centers its level prior on the first observation and also
uses it in the likelihood. The fixed noise scale, continued linear growth
and this reuse of data deserve comparison against alternatives. Three
holdouts cannot demonstrate calibration. Terminal effective sample size
does not count distinct ancestors after resampling.

Set `SIMMIS_SHOP_FORECAST` to the trusted local forecast EDN alongside
`SIMMIS_SHOP_STUDY` for the reported Juniper pilot. **Explore forecast**
opens the recorded results. **Review forecast code** opens a separate
two-file proposal. The driver uses a host implementation of the dispatch
effects. Adopting the files never schedules execution. The export links
the author, holdout and forecast Runs. The nested predictive calculations
are internal particles and the outer policy comparison is an offline
driver. Neither incurs a new provider charge or acquires writable Memory
from a savepoint. This is not a fleet of independently funded live rooms.

## An agent designs the forecast and the decision rule

In **Juniper House**, choose **Compare staffing**. Switch **Demand model**
to see how the same staffing rule behaves under continued growth. Each
row faces the same 128 four-week demand paths within a model and seed.
The holdout panel always scores the candidate forecast. **Review strategy
and memo** opens the proposed code and interpretation together. Set
`SIMMIS_SHOP_DESIGN` to the trusted local design recording alongside the
reported pilot and forecast to enable this walkthrough.

Luna received the brief, five weeks of training data, planning constraints
and a function contract. It wrote the forecast, shift decision, dispatch
transition and self-tests. A booked but idle shift initially had the wrong
expected cost in a test. After feedback Luna corrected that test. The
host independently checks dispatch probes, capacity, queue conservation,
cost, demand order and agreement on identical observed prefixes. This
last check catches some lookahead errors and cannot prove noninterference.

The host keeps the inference and scoring machinery. Foerster's outer SMC
runs a finite Dvergr dispatch program per trajectory. Each weekly planning
effect uses a nested Foerster importance sampler for the adaptive baseline.
The candidate runs separately in a discarded Dvergr SCI Run with the
Foerster capability, no tools and no providers. Its decision function gets
past orders and the current queue. The replay harness passes this week's
arrivals to dispatch after the decision. No particle hires a live analyst.

The candidate samples a decaying trend and noise without observations.
This gives forward uncertainty without learning a posterior over the trend.
All three withheld weeks exceeded its 90th percentiles. Its average CRPS
was 51.45 orders against 19.67 for a simple drift baseline (lower is better).
Three weeks are insufficient to establish calibration. With seeds 17 and
97 it met the final queue target on 38 and 32 of 128 paths under its own
model and on zero paths under continued growth. Treat the suggested pilot
as an agent opinion requiring review. The experiment does not authorize
a change to staffing.

For an offline replay with the synthetic fixture and an isolated test room,
run the `recorded-strategy-under-two-demand-models` test in
`is.simm.shop-test`. It uses the corrected source and verifies unchanged
room funds. To commission a new design, use `is.simm.shop.design/commission!`
with a room, fixture Memory snapshot and funded author. Run `study!` on
the returned candidate, then `report!` with the study and funded author.
Only commissioning, optional model-assisted correction and memo generation
call a provider. Review the text against the recorded scores before adoption.

## Letting the room build the experiment

Open **Explore simulation → Agent experiment** in Juniper House. The
**Review experiment and results** action opens the complete SCI source
and a host-generated summary together. The desktop accepts a trusted local
`SIMMIS_SHOP_INDEPENDENT` EDN recording alongside the reported study.
Opening this tab or proposal makes no provider calls. Neither action
installs a running workflow.

The development driver is [autonomous.sci](../runtime/resident/is/simm/shop/autonomous.sci).
It receives the synthetic brief, planning constraints and first five
weeks from one pinned Memory. It calls the granted model, evaluates the
proposed program in a disposable child through Dvergr's `agent/evaluate`
and can request one revision after a failed test. The program owns its
Foerster inference call, choice of forward model, weekly decisions,
dispatch logic, checks and aggregation. The host supplies imports, the
output contract, particle settings, budget and verifier. Candidate Runs
receive inference capability without tools or provider access.

The host calls `is.simm.shop.autonomous/build!` with an authorized fixture
room, Memory snapshot and author grant. Pass that result to `confirm!`
in the same room. The verifier checks the selected Dvergr Episode against
the exact source, parent, development task and settlement. It then runs
fresh disposable evaluations on new seeds. Three withheld observations
test the forecast. For the operational test the program sees all eight
weeks. A second run forces the same continued-growth paths used in the
earlier comparison for seed 97. Four additional hand-picked trajectories
share prefixes to exercise decisions before future arrivals are known.
Those checks cannot prove that arbitrary code never looks ahead.

In the recorded Luna run the first program failed a known-case self-test.
The second passed. The agent used the latest three observations as a
stationary demand distribution. It paid for both shifts every week in
both 128-path comparisons. The different outcomes therefore reflect
demand assumptions. All three withheld observations exceeded the 90th
percentiles. The program is useful as a reproducible counterexample to
trusting in-model success alone.

The offline test `autonomous-experiment` uses a deliberately failing
first response and the actual corrected source for the second. It checks
accounting, discarded children, source identity, independent confirmation
and an unchanged Memory head. The recording remains a synthetic benchmark.
The agent did not choose the evaluation criteria or obtain authority to
promote the result.

## Letting an agent choose how to compare forecasts

In Juniper House open **Explore simulation → Forecast workflow**. Expand
**How did the planner choose?** to see the trial sequence and executable
selection rule. **Review workflow and results** opens a separate proposal
with the planner, the exact selected experiment and the independent
report. The trusted local recording is supplied in `SIMMIS_SHOP_WORKFLOW`
alongside the original independent experiment.

The planner implements `(step orders history)`. It can request a trial
with `{:train n :forecast source}`, use nil for the original forecast,
or select an existing attempt with `{:select i :reason text}`. The
history contains observed outcomes of development trials. The generated
step runs in a fresh, discarded SCI child. The driver admits at most six
trials, fits on prefixes of three through five weeks and offers only
Foerster inference to the simulator. Dvergr certifies the selected
five-week attempt against the same verifier as the previous experiment.
Offline search and confirmation receive no model allocation.

The planner chose two validation windows, mean absolute error of the
sample means, a stationary model and a model that extrapolates the last
weekly change. It refitted both on five weeks and selected the trend
model in trial five. The selected file preserves the original preamble
comment about a fixed mean. Its replacement forecast actually adds the
latest change at each horizon. Check the forecast function when reviewing
these assumptions.

On three withheld weeks mean CRPS improved from 99.8 to 24.0 orders.
Continuing average growth scored 19.7. The short validation windows
overlap, the trend relies on a single increment and this is one synthetic
series. Both experiments booked two shifts every week and met the queue
target in only 5 of 128 continued-growth paths. No staffing recommendation
should be inferred from the improved forecast alone.

The initial development session used one model call to write the planner
and three additional model calls to correct syntax and numeric
conversion errors. The operator relayed the failed Runs and helped locate
the embedded forecast error. The six-trial search ran without intervention.
To reproduce it offline run `planner-selects-a-certified-refit` in
`is.simm.shop-test`. It uses the corrected planner and original simulator.

## Debugging the planner inside the room

The funded entry point is `is.simm.shop.workflow/develop!`. Supply the
fixture room, authorized Memory snapshot, baseline simulator source, author
grant and either a raw planner defining `step` or nil to commission one.
This replaces separate host calls for commissioning and repairing a planner.
The driver is a single Dvergr Run with one wallet. Only the trusted driver
calls the model. Children execute proposed code without provider grants.

The driver stops after four model calls, twelve simulation trials in total
or six trials in one version. Each new version starts with empty history.
The driver supplies only the synthetic brief, five training weeks, baseline
forecast, previous source and development diagnostics to the author.
A failed forecast never supplies an empty sample to the planner for scoring.
The driver retains failed versions and their trial references in
`:revisions`. A planner that cannot select a passing refit within these
limits returns `:status :unresolved`. Provider, wallet or execution failures
can also terminate the Run with an error. Neither outcome advances to review.

Use `is.simm.shop.autonomous/confirm!` on a successful builder in the same
room. It checks the selected Episode, then executes fresh independent
trials. Only the confirmed result can be exported for review. The desktop
reads trusted local recordings and does not execute their code. The source
splice is specific to the Juniper fixture. Review the generated programs
and their validation assumptions before reuse.

### Recorded repair exercise

With both trusted recordings loaded (`SIMMIS_SHOP_WORKFLOW` and
`SIMMIS_SHOP_REPAIR`), open **Forecast workflow → Workflow version →
Automatic repair**. Expand **Development history** to see the failed
versions. The repaired workflow uses separate proposal paths so a reviewer
can inspect it alongside the earlier workflow. Neither becomes active by
opening the report.

The driver started with the original planner containing a mismatched
delimiter. Four model calls and eleven simulation attempts produced a
passing workflow without manual feedback. The builder used 2,553 of
100,000 microdollars at list price. The original Memory head was unchanged.

The final version divided the most recent weekly increase by the number
of prior intervals. This changed the forecast while fixing the program.
On the same held-out observations the mean CRPS worsened from 24.0 to
71.0 orders. Earlier development had already used these observations for
comparison, so they provide a regression check rather than fresh evidence
of generalization. Both workflows spent C$1,680 and met the target on
5 of the 128 continued-growth paths. Keep the repaired version under
review. Its successful execution does not establish a better decision.

### Regression checks against retained experiments

Run the selected simulator sources from two retained workflow studies in
an isolated shop room. The replay skips the authoring loop. Each case gets
a fresh discarded Dvergr Run without provider access.

```clojure
(require '[is.simm.shop.regression :as regression])
(let [{:keys [report evidence]} (regression/assess! room original repaired)]
  (spit "proof.edn" (pr-str evidence))
  report)
```

Set SIMMIS_SHOP_REGRESSION to the trusted local proof file alongside
SIMMIS_SHOP_WORKFLOW and SIMMIS_SHOP_REPAIR. The desktop checks the source
and attempt identities, matching conditions, case coverage, distinct Run
IDs and scores before recomputing the recommendation. Opening Forecast
workflow displays the comparison without rerunning the experiment.

Both simulators see five weeks of sales. Only the host sees the next
three observations. For each history we average the continuous ranked
probability score (CRPS, lower is better) across those observations and
three seeds (17, 97, 193), with 128 paths per seed. The seeds measure
sampling variation on the same history. They do not add independent shops.

| Check | Earlier workflow | Automatic repair |
|---|---:|---:|
| Rising orders, mean CRPS | 22.2 | 71.4 |
| Quiet weeks, mean CRPS | 136.9 | 48.3 |
| Continued growth, paths meeting target | 5/128 | 5/128 |
| Continued growth, staffing cost | C$1,680 | C$1,680 |
| Handpicked challenges, cases meeting target | 3/4 | 3/4 |
| Handpicked challenges, staffing cost | C$1,627.50 | C$1,627.50 |

Both versions receive the same external demand paths and challenges.
Any increase in a history's mean error, higher staffing cost or fewer
cases meeting the target recommends keeping the earlier workflow. This
strict rule uses unrounded scores without a statistical significance
threshold. Here, pooling the two histories would hide the deterioration
on rising orders. Passing only recommends human review. Neither outcome
adopts a proposal or prevents a deliberate human decision.
