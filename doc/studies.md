# A study in Simmis

A dispatcher wants to know whether one more delivery will fit. Give them
the answer, its assumptions and a way to try another schedule. They can
use the warehouse without joining a city research project.

This guide describes a working example and proposes how to repeat the
exercise across places. The example runs at the REPL. There is no new
service, automatic publication or requirement for ordinary business rooms.

## Try the Vancouver example

Open [freight.model.clj](../examples/worlds/freight.model.clj) and
[freight.scene.js](../examples/worlds/freight.scene.js) together in a
Memory as in [Worlds](worlds.md). Everything is synthetic. No business
records are involved. Choose **Before dispatch**, then **After dispatch**.
Both days start and end with eight pallets. Receiving six before shipping
six needs fourteen positions at the peak. A daily count misses the
overflow at ten positions. Both estimates are computed on the same day.
One seed represents one day. Changing capacity keeps the arrival draw.

For the inference example, start `clojure -M:test` from `examples/`.
The [study](../examples/src/is/simm/freight.clj) runs that same model file
through the playtest interpreter. The host forces each possible order
once and reuses those conditional results.

```clojure
(require '[is.simm.freight :as freight] 'clojure.edn)
(def prediction (freight/forecast freight/training))
(select-keys prediction [:id :study :probability :expected-difference :expected-extra-positions :inference])
;; Record the prediction before opening later evidence.
(def recorded (pr-str prediction))
(freight/evaluate (clojure.edn/read-string recorded) {:source :synthetic/receiving :days {4 true 5 false}})
```

Each observation says whether the event peak exceeded capacity. Assume
days are independent given one unknown probability of receiving first.
The prior gives equal mass to 0.25 and 0.75. Two hits in three days make
the second value three times as likely as the first. The next day's event
overflow probability is 0.625 and expected extra space is 2.5 positions.
The daily model gives zero risk for either order, even with the same
posterior. Fitting only against closing inventory could never distinguish
these schedules.

The host uses `dynamics/model` and Foerster enumeration. The normalizer
is exact for this finite model. Neither the prior nor the observations
describe a real warehouse. At the default 0.5 the scene shows an
illustrative prior prediction. To replay the fitted one-day risk in a
batch, supply this input with the pinned pair and sample arrival order.

```json
[{"at":0,"value":{"type":"probability","value":0.625}}]
```

Read `event`, `daily`, and their paired difference `missed`. This shortcut
works for a one-day mean because it is linear in the probability. For a
multi-day risk draw one rate for the entire trajectory. Resampling the
rate each day loses dependence. A zero estimated sampling error for the
daily model can coexist with a large error about the warehouse.

The forecast records the evidence, assumptions, content identifiers,
forced inputs, seed, computation and returned inference contract. The
score links the forecast to later evidence and reports mean squared
probability error (Brier score, lower is better). It rejects overlapping
days and changed forecasts. A content identifier cannot authenticate a
source, establish when a prediction was made, or keep a holdout secret.
The example's exposed days are test fixtures. A real evaluator must keep
future answers out of the builder's Memory and record the forecast on a
separate authority before admitting outcomes.

## Review a forecast in a Memory

Use two ordinary file proposals. The example compares two probabilities
on days 4 and 5. Days 1–3 belong to calibration. A different experiment
can use `evaluation/freeze` with a result ID, calibration ID, cutoff,
source, unit, ordered model names and rows of
`[period series [prediction ...]]`. Periods are positive integer indices
on one clock. Choose `:mae` for numeric outcomes or `:brier` for boolean
events. Each case has equal weight. Avoid pooling unlike units.

```clojure
(require '[is.simm.simulation.evaluation :as evaluation]
         '[is.simm.desktop.study-review :as review])
(def plan (freight/plan prediction))
(println (evaluation/forecast-page plan))
(defn later-days []
  (freight/observations {:source :synthetic/receiving :days {4 true 5 false}}))
;; The arithmetic alone also works for retrospective comparisons.
(evaluation/score plan (later-days))
```

For a prospective study, keep the plan and the original result. Propose
the exact forecast page in the study Memory. After a person accepts it,
record `:memory`, `:proposal`, `:version`, `:tip` and `:path` as
`forecast-pin`. On a host with an authorized reader, run the following.
Pass a function that retrieves only evidence approved for this audience.
It must check current access before every read. The comparison page
includes every observed value and becomes part of the Memory's history.

```clojure
(def comparison (review/evaluate! host actor forecast-pin plan later-days))
;; Propose (:page comparison) in a second file. Record its pin after review.
(review/checked! host actor forecast-pin review-pin plan later-days)
```

The host reads both decisions with the actor's ordinary proposal access
and recomputes the comparison. A missing case, duplicate, extra case,
changed source or altered page fails the check. Acceptance records that
somebody reviewed these errors. It can be appropriate to accept a report
that shows the model failed. Revising a forecast starts another comparison.
The host checks decision ordering by server timestamp, so decisions in the
same millisecond cannot establish precedence. A reviewer still has to check
the release history, assumptions, measurement definitions and independence
of cases. An accepted page cannot grant rights to replay a private source.

## Declare assumptions and compare two resolutions

The optional `simmis-study` definition belongs in the model file. A draft
trial with `simmis_world` returns the declaration under `:rules :study`
and its content ID under `:rules :study-id`. Compare that ID with the
`:study-id` on a [completed replay check](worlds.md#check-that-a-batch-repeats).
The batch receipt omits the declaration itself. Matching IDs only show
that the model declared the same assumptions and comparisons.

The freight forecast keeps a copy with the rules' content ID. Anyone
who can read that version of the file can read the declaration.

```clojure
(def simmis-study
  {:assumptions
   {:capacity {:value 10 :range [0 100] :unit "pallet positions"
               :source {:kind :synthetic :id "Receiving day" :revision "1"}}}
   :comparisons
   {:missed {:coarse :daily :fine :event :unit "overflow indicator"
             :omits "Closing inventory misses the peak between two events."}}})
```

Read the default from the declaration in `init`. Record the inputs that
override it. The range gives allowed values, so a fixed value can use
`[8 8]`. Give each source a short identifier and a revision. Use
`:synthetic` for a constructed example, `:judgment` for an expert estimate,
and `:published` for a published source. These are the author's claims.
The host checks the shape of the data and the numeric bounds. Reviewers
check the citation and whether the rules actually use it.

A study has 1–32 numeric assumptions and up to eight optional comparisons.
Use simple keyword names of at most 80 characters. Keep each text field
within 160 characters. For each comparison the model supplies both finite
numeric metrics in the same view. Give the difference a fresh name.
A scene waiting for evidence may omit the whole metrics map. A partial
pair fails the comparison. A batch needs complete metrics at the final
tick. Use quantities with the same units, time window and population.

In the freight example `:missed` is the event indicator minus the daily
indicator on the same day. The estimate of the mean difference is 0.625
under the fitted model. Taking the difference before averaging also lets
a sampled batch measure its variation with the pairing intact. This measures
disagreement between resolutions. Either resolution can be wrong about
a real warehouse.

## Read a result

In the synthetic freight forecast, look at `:basis :calibration` for the three
days used to fit the model. The two runs in `:basis :trial` force the two
possible schedules at seed 14. Replaying both schedules checks the computation.
It adds no observations. The posterior has two possible values of the arrival
probability. These counts answer different questions.

Keep `:inference :contract` with its `:explanation`. Foerster specifies how to
read the draws, what the model evidence means, and any qualifications about
weights, adaptation or approximation. Model evidence here means the probability
the model assigns to the observed data, averaged over its prior. Enumeration
computes this quantity exactly for this finite model. An unbiased estimate
would concern evidence on its natural scale. The log of that estimate can
still be biased. Neither claim measures how well a later prediction will fare.

The shop example records its program ID, input ID, seed, requested particles
and actual path count. The agent sandbox returns paths and weights without a
host inference contract. The summary says so even if the program includes a
claim of its own. An effective sample size describes the weights. It cannot
supply a missing guarantee.

For [background batches](worlds.md#repeat-a-playtest-in-the-background),
the host averages final metrics across seeds. No inference contract is implied
by using Foerster to draw random numbers. Keep the result ID and explanation
with the sample count and the figures when reporting them in the room.

## What a stored result can establish

A citation is data in a file. It never opens the source. Keep private
messages, credentials and revocable evidence out of study declarations,
inputs and results in ordinary file Memories. Use synthetic material or
information independently approved for that Memory and its history.

For future studies with controlled sources, answer these questions separately.

| Question | What would justify it |
|---|---|
| What happened during computation? | A receipt identifies the model, inputs, seeds, engine and any comparison actually run. A historical match describes only those executions. |
| Can this person replay it now? | Check current access to the pinned inputs, including each source version and attachment. Expired access stops replay. A new grant needs a new authorization. |
| Can this person still see or use the result? | Check the output audience and retention independently. If only a history entry may remain, show only that permitted history. If derived outputs are withdrawn, suppress them too. |
| Was the prediction checked against reality? | Compare a forecast frozen before observation with independent outcomes under a predeclared scoring rule and review the comparison. |

The controlled-source path is planned. A previous successful computation,
a local discussion, or a proposal decision cannot confer source access.
A missing observation stays missing. Never replace it with zero or a newer
message to make a replay succeed.

## A proposed agreement for collaborators

Start with the decision and the quantity a person could actually observe.
Use ordinary versioned files in a Memory. A proposal changes a method.
A copy tries different actions. Neither should post a real receipt or
send an offer to a customer. Keep real actions under the room's authority.

| What to pin | Vancouver freight example |
|---|---|
| Question and loss | Overflow tomorrow at one site. Score the probability before using it to price capacity. |
| Place and scale | Region, facility, receiving window. Record boundary and calendar revisions, time zone and the rule for a pallet position. |
| Inputs | Source, revision or content ID, observation window, units, transformation, licence and who may read the input and derived evidence. |
| Alternatives | Daily and event peaks. Record what is omitted, valid ranges, common random choices, and how detailed output maps to the measured quantity. |
| Inference | Prior, measurement model, fit evidence, algorithm, seeds, implementation versions and the guarantee returned by Foerster. |
| Forecast and evaluation | Immutable predictions, loss, protected evaluation window, actual outcomes, cost, failures, version compared and review decision. |

**Compose only where a question requires it.** A place supplies geography,
a clock and data bindings. A model supplies pure init, step and view.
Project its public view into a named observable. For multiple clocks use
the [existing composition rules](../runtime/src/is/simm/simulation/coupled.clj).
Specify transfers between scales. Flows can sum over disjoint windows,
stocks require a common instant, and an aggregate peak generally cannot
be recovered from closing balances. Reconstructing a finer population
from marginals requires additional assumptions and uncertainty.

**Separate computation from evidence.** First try exact reductions. Here
two conditional runs suffice. For larger models, use paired pilots to
measure cost and disagreement by observable and place. Record independent
seed blocks and estimate the uncertainty of the paired difference itself.
Reserve detailed evaluations even where the cheap model looks confident.
When selecting expensive runs adaptively, record selection probabilities
and use an estimator appropriate to the target. Screening and then fitting
only promising runs can bias inference. If a likelihood is unavailable,
specify summaries, distance, observation noise and approximation target
before adding a likelihood-free method in Foerster. Test it against a
finite reference. Keep simulator discrepancy, measurement error, parameter
uncertainty and Monte Carlo error separate.

**Iterate through reviews.** An approved room program can record the
current question, request bounded work and wait for evidence. Let
separate proposals improve inputs, models and measurement. A reviewer
compares accuracy, uncertainty and cost on reserved cases before deciding.
Retain the previous prediction. A revised model and data produce a new
one. For a coding agent the analogous unit is a task at a pinned revision
with a separate checker. Retire evaluation cases used in training.

**Keep shared and private work separate.** A city project might publish
terminal totals and their provenance. An operator can use those as context
in its own room while keeping orders, rates and storage records private.
An importer listing alone does not imply a route or a volume. Keep
unallocated cargo explicit. A warehouse forecast can be evaluated locally
without publishing customer data. A contribution back to the city needs
its own review, including derived data and history. A single operator's
results do not validate regional flows.
