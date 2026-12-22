# Evaluating a workflow change

Treat the workflow revision, activation, Run, proposal and publication
as separate records. A benchmark selects a revision and an isolated
environment. A passing scorecard never installs code, starts an
automation, publishes a Memory or grants a provider access.

## Two separate questions

1. **Would the automation run at the right time with the right inputs?**
   Exercise the production transition with a controlled clock or an explicit
   tick, a disposable room and a scripted model. Assert effects, cursor,
   recovery, permissions, costs and review outcomes. A correct answer on a
   forbidden input is still a failed automation.
2. **What would it do on those inputs?** Freeze the input files, original
   evidence, gold, grader and budgets. Run the competing model IDs, SCI
   candidates or task revisions through Dvergr. Keep the certified Attempts
   and native Scorecard. Check changed cases, costs and latency before
   considering deployment. Include cases where doing nothing is correct.

A Dvergr model comparison runs in disposable workflow worlds with the
bundle's tool profile. It does not exercise the Simmis clock, UI, live
permissions or exact agent prompt. Cover those independently. The
[wiki activity tests](../runtime/test/is/simm/desktop/model_turn_test.clj)
exercise the first question. The [wiki bundle](../runtime/resident/is/simm/evals/wiki-maintenance)
exercises the second. Its shared editorial policy also goes into live
maintenance requests. The grading criteria stay outside the agent's files.

## Authoring in an authorized Memory

Use the native Dvergr folder layout in an ordinary Memory. For example,
`workflows/onboarding/` contains `workflow.edn`, `checker.clj`,
`calibration.edn`, `benchmark.edn` and `cases/<id>/`. Keep inputs under
each case's `fixtures/`, separate from `gold.edn`. Agents propose file
edits in their workspace. Inspect and adopt them before evaluation.

In a trusted host REPL with an already authorized project connection,
prepare an offline experiment as follows.

```clojure
(require '[is.simm.workflow-eval :as ev])
(def published (ev/from-memory @conn "onboarding"))
(select-keys published [:memory-revision :id])
(ev/selection published {:split "development"})
```

The reader uses one immutable snapshot, enumerates the tree and reads only
that workflow folder (up to 200 files and 16 MiB). It calls Dvergr's
`catalog.room/bundle`. The same files also work with
`is.simm.simulation/prepare` and an explicitly supplied supervisor roster.
For tabular outcomes use Dvergr's `catalog.casepack/case-pack`. There is no
new evaluator registry or job queue. This host adapter has no independent
authorization. Do not expose raw connections or checker source to candidates.
A split controls selection, not secrecy from authors who can read that
Memory. Keep genuinely hidden evaluation material in a separately controlled
store. Only reviewed synthetic data belongs in provider experiments.

## Running a comparison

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

The simulation and offline paths both call `benchmark-dataset/select-cases`
before running anything. The wiki bundle declares three development cases
and two validation cases. For the latter, select `"validation"` in a fresh
home. It checks an ambiguous name that warrants no edit and a correction
requiring attribution, preservation of a block anchor and an overview update.
Use a separate temporary `DVERGR_HOME` per concurrent test process. Dvergr
enforces exclusive ownership even when individual rooms use temporary stores.

For an authorized live comparison of the three synthetic development cases, replace the
models with `["codex-subscription-luna-6" "claude-code-haiku"]`, omit
`:fake-models?`, use a separate home and fund six cells at $0.20 each.
Use exact registry IDs. For SCI workflows use Dvergr's `:candidates`
instead, naming candidate programs from workflow.edn. Keep their source
files under `candidates/`. Pin all fixtures, grants and environment limits.
Use multiple repetitions and unseen cases for a release decision.

```clojure
;; In a two-candidate scorecard, choose direction explicitly.
(keys (:arms result))
(ev/compare-arms result :workflow/claude-code-haiku-1
                 result :workflow/codex-subscription-luna-6-0)

;; Across revisions, select a candidate from each retained EDN result.
(ev/compare-arms baseline left-id revised right-id)
```

The comparison pairs case ID and repetition, never row position. Each
pair includes both attempt IDs, model, agent hash, failed checks,
reward, elapsed milliseconds and Dvergr spend. A changed checker, gold,
fixture, tool profile, run limit or missing cell invalidates the comparison.
Task, prompt and named candidate code may vary. Change one factor at a time
for attribution. A model alias or provider may change over time. The
comparison reports the retained evidence, without certifying causality.
A new rubric requires rerunning both candidates.

## Retrieval probes

```clojure
(require '[is.simm.wiki-eval :as wiki]
         '[dvergr.catalog.wiki-gen :as gen]
         '[is.simm.desktop.wiki-context :as context])
(def probes (wiki/evaluate (gen/seeds :dev 10) {:scale 2 :noise 1}
                           {:graph context/reading-list}))
(wiki/totals probes :graph)
```

The probes use the Dvergr v4 reference wiki and verifier, Simmis Markdown
projection and an isolated Datahike database. Each asks about one atom by
its exact human title. On 2026-12-21 all 100 probes included the expected
page. 90 led to its overview. Ten ambiguous titles were left for review.
These are synthetic retrieval checks on reference pages. They measure
neither free-form entity recognition nor an LLM's accuracy at editing.
The five scripted cases also passed the native experiment runner in
separate development and validation jobs without paid model calls.

## What remains

Record the deployed resident program and tool contract as an exportable
candidate, add replay of multi-day event traces including grant changes,
and discover reports from room experiments without operator import. Keep private
room content out of synthetic fixtures. External reference lookup and
agent-authored views need their own authorization and evaluation.

## Inspect a paired run in Research studio

From the runtime REPL, select two arms explicitly. Either argument can be
a snapshot read back with `clojure.edn/read-string`. To compare two
revisions pass their respective snapshots and keys.

```clojure
(spit "target/studio.edn"
      (pr-str (ev/report "Wiki maintenance · synthetic pilot"
                         result :workflow/claude-code-haiku-1
                         result :workflow/codex-subscription-luna-6-0)))
```

Set `SIMMIS_STUDIO_COMPARISON` to the absolute path of this trusted export
when starting the local desktop. Supply one report or a vector of up to 32.
The first is the default. Pass a returned `:report` ID to select another.
The ID identifies the display export, not the source Run. New reports include
dataset and split metadata. See the [shop experiment](shop-experiment.md).
Research studio administrators can open
**Simulations → Workflow benchmark** and expand a result to inspect its
attempt, failed checks, elapsed time and ledger charge. The workspace
advertises availability and links there from Activity. The authorized
`:evaluation-report` operation reads the paired projection on demand.
The report includes up to 32 pairs with regressions first. A is the baseline,
B is the candidate. The export deliberately omits raw evidence and prompts.
Changing it never changes the active agent, budget or workflow. This is a
local report viewer. Retain the native experiment to inspect full results.

## Replay production behavior

From the runtime directory run the following in its own process. The second
argument sets the repetition count. The scripted provider replaces model
dispatch process-wide for the duration of each fixture.

```sh
DVERGR_HOME="$(mktemp -d)" clojure -M:test -m is.simm.automation-eval /tmp/simmis-traces.edn 1
```

The [trace runner](../runtime/test/is/simm/automation_eval.clj) reuses the
integration tests for clock admission, review and rejection, no-change
delivery, alias swaps, pause and resume, room recovery, citation checks,
adoption, historical links, typed alignments and isolated reference lookup.
It records test counters and elapsed time including fixture setup. Any
failure returns a nonzero exit. These traces check runtime behavior with
explicit ticks. They do not estimate model quality or production latency.

## Journal comparison

Use the [room-journal bundle](../runtime/resident/is/simm/evals/room-journal)
in the same runner. The development case corrects a measurement. Validation
retains conflicting dates without inventing a resolution. Each split has
one case. The fake scripts are positive controls. Calibration also tests
damaged citations, outdated rollups, missing history and broken links.
The rubric checks literal text and links. It cannot establish truth or
judge prose quality. A synthetic run has no access to a customer's room.

The [room integration tests](../runtime/test/is/simm/desktop/model_turn_test.clj)
exercise the real parser, a second batch on the same day, the shared proposal,
approval, rejection and restart. The [graph probes](../runtime/examples/is/simm/wiki_eval.clj)
separately exercise graph discovery on Dvergr-generated organizations.

### Synthetic Luna 6 probe, 2026-12-21

One attempt per case per prompt, unchanged checker and ten model steps.
The first correction linked a derivative copy. The first dispute exhausted
its steps before writing the annual page. With clearer instructions the
correction lost the day and month links and the dispute omitted the case ID
on the daily page. None of four attempts passed every check. Dvergr recorded
3,986 notional microdollars and zero direct charges across the four attempts.

This tests isolated file generation. The fixture distinguishes original
reports from decoys. The live journal must trace every supplied room post,
including repeats, without treating repeats as independent confirmation.
Keep human review. A useful next comparison would have the host construct
the required paths and citations and the model supply the synthesis.

### Recursive synthesis pilot

Use the [wiki-rollup bundle](../runtime/resident/is/simm/evals/wiki-rollup)
with the runner above. Replay the development correction and validation
dispute separately. The scripted controls and real models require separate
scorecards. For the live validation pilot we used one repetition each of
`codex-subscription-luna-6` and `claude-code-haiku`, $0.20 per cell and a
$0.40 job limit, with synthetic evidence only.

On 2026-12-21 Luna passed all checks on the dispute. Haiku failed the copy,
evidence and recent-pair checks. Dvergr recorded 439 and 3,138 microdollars
respectively. These are ledger charges. Subscription billing is separate.
One paired observation cannot rank models. The checks are literal, including
specified status words. Inspect the attempt before interpreting a failure.

The case exposes all four fictional batches in one task so both intermediate
pairs can be graded independently. It tests text synthesis. The separate
desktop integration test exercises incremental delivery, an unchanged
ancestor, two decisions, source navigation and approved-only reuse through
the real Memory fork. Neither establishes long-horizon factual accuracy.

## Developing simulations in a room

An experiment is the primary object. Its program, scenarios, scoring
rules and notes belong together in the room's project Memory by default.
An attached Memory can be the source when authorized. The room owns the
execution and budget even when multiple rooms use the same source.

The current workflow loader reads a single `workflows/<name>/` folder
from an authorized snapshot. Each saved edit already has a Geschichte
revision. A workflow's content ID can stay the same across unrelated edits
in that Memory. A Run fixes the version it used. New paired exports retain
each side's source revision when present. Disk-only studies have no such
revision. Old reports cannot recover missing provenance from today's head.

The global selector currently lists demo studies. For general discovery,
index the experiment's stable object identity in Memory and resolve its
current path there. Pin the source Memory identity and generation with
the revision at launch, including for external sources. Resolve access
again on inspection. A source reference does not confer access. Avoid
a second version counter or copying program files into a global catalogue.

The following authoring loop is the target for room-backed experiments.

1. Ask the room agent to model a decision, for example how to allocate a
   fixed ad budget across channels. The agent writes ordinary source,
   assumptions, fixture data and checks in a fork of the room's project
   Memory. Use the existing workflow loader for a pinned revision.
2. Exercise the proposed code in isolation before adoption. Pin each input
   Memory, the model and the seed. A room supervisor grants the Dvergr Run
   a resource budget and simulated effect handlers. The modeled ad spend
   is an input. It grants no authority to purchase ads.
3. Let Foerster sample and resample alternatives. Keep particle ancestry,
   scores and links to the Dvergr attempts. Reusing a scored attempt must
   not replay its effects. Compare variants on matched scenarios.
4. Post a result in the originating room with links to the exact source,
   assumptions, Run and comparison. Across rooms, project only results
   the viewer can still read. Opening one returns to its room. Reviewing
   the code, adopting it and acting on a recommendation are separate decisions.

## Confirming a frozen workflow

The resident runtime uses Dvergr's room dataset selection and native
scorecards. The older desktop still uses its pinned dependency and its own
legacy adapter. The current host reads a reviewed Memory with `ev/from-memory`
or a local fixture such as the Juniper wiki suite below.

```clojure
(require '[is.simm.shop.dataset :as shop]
         '[is.simm.workflow-eval :as ev])
(def suite (shop/bundle))
(def run-options {:home "target/juniper-confirmation"
                  :models ["fake/replay"] :fake-models? true
                  :source :development :budget-dollars 0.20
                  :amount-dollars 0.80 :max-total-dollars 0.80})
;; Fund an empty disposable home once. Omit the top-up on resume.
(def trial (ev/evaluate! suite (assoc run-options :split "development"
                                     :top-up {:dollars 1.60 :who "local"
                                              :why "Synthetic confirmation"})))
(def confirmation (ev/confirm! suite trial (assoc run-options :split "held-out")))
(= (:scorecard trial) (:confirmed-from confirmation))
```

Each Juniper split has four cases. The scripted agent exercises the
harness, including scoring and receipts. Its script already contains the
expected edits. Use a fresh home and a separately funded model for a
capability evaluation.

Use development for iteration and validation to compare revisions. Freeze
one complete development or validation result before explicitly requesting
confirmation. The host checks the workflow content, candidates, requested
settings and coverage before dispatch. It verifies the resolved agent
identities and actual dataset after execution, before exporting the link
to the previous scorecard. A provider alias may change between jobs, so
this last check can reject a result after spend. An agent identity cannot
detect silent provider changes behind an unchanged name.

This is a trusted host operation. The link records which earlier result
was tested. It does not certify a gain or install a workflow. Compare
two candidates on the same cases within a split. Do not pair development
rows against held-out rows. After using a result to tune the workflow,
treat those cases as regression examples and reserve new ones for the
next independent claim.

## Juniper House wiki revision

In the local demo, open Juniper House and choose **Compare wiki tasks**
on the simulation card. Alternatively, select **Workflow benchmark ·
Juniper House** in Simulations. Compare instructions, switch splits and
expand a cell to inspect checks, time, charge and Attempt ID. The
held-out evidence names both validation scorecards. Administrators see
this evaluation through the existing room-scoped report operation.

This experiment changes only the task string. A single authorized SCI
author Run receives the prior task and pass/fail checks from development.
Its host instructions also tell it to distinguish withdrawn from current
values. It receives no fixtures, answers or validation results. The host
serializes the new string into workflow.edn and leaves every other file
alone. Both versions use the same Luna model for the wiki work. Each
Attempt gets a disposable environment. A model dispatch refused by the
wallet produces an incomplete Run and cannot serve as editorial feedback.

**Review proposed task** opens a proposal for the exact revised task text in
`Experiments/Wiki/task.md`. Adoption would save an experiment artifact.
It would neither install the full benchmark nor change the live wiki
automation. The two task strings are deliberately exposed on this synthetic
report. Normal paired exports still omit prompts and private Attempt evidence.

### Reproducing the comparison

Start with the shop bundle and a funded, isolated benchmark home. Use a
registered author room with its own wallet. Supply `options` for one model,
with no top-up or case subset. Keep the funding decision outside the agent.
The following stages are separate so a host can inspect the proposal and
stop before spending on the next split.

```clojure
(require '[is.simm.shop.wiki-trial :as trial])
(def original (shop/bundle))
(defn measure [bundle split]
  (ev/completed-study! (ev/evaluate! bundle (assoc options :split split))))
(def initial (measure original "development"))
(def edit (trial/revise! author-room original initial author-grant))
(def revised (trial/revised original edit))
(def development [initial (measure revised "development")])
(def validation (mapv #(measure % "validation") [original revised]))
;; Only after freezing both candidates and deciding to run confirmation.
(def held (mapv #(ev/confirm! %1 %2 (assoc options :split "held-out"))
                [original revised] validation))
(def evidence {:original (:files original) :edit edit
               :pairs [development validation held]})
(trial/recording evidence)
(spit "wiki-trial.edn" (pr-str evidence))
```

Set `SIMMIS_SHOP_WIKI_TRIAL` to the absolute path of that trusted local
file alongside the Juniper study. The desktop validates and projects it
at startup. The file contains synthetic gold and fixtures. Keep it on the
host. Viewing results never starts model calls. The recording is a display
input derived from native attempts, not an independently signed attestation.

### First live rehearsal

Luna wrote one revision and executed each version once on all 12 fictional
cases. A separate initial run failed to reserve the dispatch bound and
made no provider calls. The table excludes that run. The successful
dispatches had a ceiling of 100,000 microdollars per case.

| Split | Original passed | Revised passed | Improved | Regressed |
|---|---:|---:|---|---|
| Development | 3/4 | 2/4 | supplier | refund, shift |
| Validation | 2/4 | 2/4 | none | none |
| Held-out | 1/4 | 2/4 | shipments | none |

The 24 scored attempts charged 13,357 ledger microdollars and the author
used 429. These are internal subscription valuations, not an invoice.

Keep the original. The revised task resolved a repeat case on shipments
but introduced the same mistake on refunds. Both failures copied the
quoted message and an unrelated order line into a page that should have
remained unchanged. In contrast, the revised returns overview explicitly
identified 23 orders as current and 32 as withdrawn. It failed because the
checker rejects any occurrence of the old value. Some outputs also called
a resolved correction disputed. One trial per case cannot establish a
reliable difference between the two prompts.

For a new study, separate prior files from incoming messages at the
fixture boundary, state the desired handling of superseded values in the
task and grade semantic correctness separately from presentation. Preserve
this run under the original grader. Use new confirmation cases once these
examples inform further edits.

### Regrading the same outputs

`is.simm.shop.wiki-trial/rescore` takes the original recording and a
trusted attempt lookup such as `#(episode/attempt control %)` in the
experiment room. It checks the split, workflow, case and attempt identities,
then runs the locally installed wiki checker on the original gold and
retained output files. Attach its result under `:rescore` to a copy of the
recording for the desktop. Keep the original recording unchanged. The
sidecar identifies the source recording, checker and attempt content IDs.
Like the recording, it requires trusted local storage. The desktop reads
the result without invoking the model or exposing the captured files.

The original scorecards still show 6/12 passes for each task. On these
same outputs the new rubric gave the following counts across all splits.

| Criterion | Original | Revised |
| --- | --- | --- |
| Factual checks | 4/9 | 8/9 |
| Page and scope preservation | 11/12 | 11/12 |
| Citations and attribution | 8/9 | 9/9 |
| Presentation | 5/9 | 4/9 |

Three revisits test only exact preservation. A clearly withdrawn old count
in the overview can fail presentation alone, as on revised returns. For
new runs a presentation-only miss earns 0.75, all checks earn 1 and other
misses earn 0. These are deterministic wording and structure checks. They
can penalize a valid paraphrase, especially a sentence mixing a withdrawn
and a current value, and cannot establish truth. Both tasks passed 2/3
held-out factual checks. Keep the original pending fresh confirmation.

New Juniper fixtures supply the two prior pages under `/prior/`, separate
from quoted chat. The task now spells out how to present corrections.
These changes have passed scripted calibration. The retained outputs were
generated before the changes and cannot measure their impact.

### Fresh Juniper confirmation

Use `(shop/followup)` as the original bundle in the reproduction above.
The twelve synthetic observations have fresh identifiers and values. The
case shapes deliberately stay the same. This tests another sample of the
same task. It says little about unseen task types or real client data.
Use a new benchmark home. We ran one repetition of each instruction set
on each case, serially for development and with parallelism four for both
sides of validation and confirmation. The editor got only the original
instructions and the four development verdicts.

| Split | Original | Revision | Improved | Regressed |
| --- | ---: | ---: | --- | --- |
| Development | 3/4 | 3/4 | dispatch | freight |
| Validation | 2/4 | 3/4 | repair | none |
| Held-out | 2/4 | 4/4 | kiln, waitlist | none |

The revision used explicit branches. Both versions preserved the pages
on all three revisits. On damage, the original treated a copied count
as evidence of an ongoing dispute. The revision correctly reported the
current value but still cited the copy. Freight showed the same citation
problem in the revision. Put the rule against citing summaries above all
branches in the next candidate and test it against new examples.

One original kiln attempt exhausted the ten model steps. We retained its
failed verdict and zero reward. The file checks describe what remained
on disk. Its overview also repeated the withdrawn count. The display
accepts a failed zero-reward step exhaustion identified by the Dvergr
receipt. It never retries the case. `completed-study!` still rejects it
for author feedback. For display, keep the direct results of `confirm!`
and let `confirmation-reports` validate the pairs. Budget refusals and
unexplained incomplete runs still block the comparison.

The 24 attempts charged 14,500 ledger microdollars and the separate
editor charged 497. The report shows the original checker breakdown
when the checker digest matches. A separate regrade appears only for
a changed checker. The comparison includes a small number of attempts,
so review the proposed task as an experiment before considering rollout.
