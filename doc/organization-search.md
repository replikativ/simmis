# Search over organizations

Start with [Programming a Dvergr team](programming-a-team.md) for the runnable example and a guide to the code.

The following standalone example uses a trusted room wallet. See [managed campaigns](#managed-campaigns) for the delegated resident path.

An agent proposes data. The host runs one generation. A reviewer decides whether to apply any change. The same [coupled transition](coupled-rooms.md) drives the forecast and each candidate.

~~~clojure
;; A proposal can keep the baseline or replace a component at a known path.
(def population
  [{:actor :control :changes {}}
   {:actor :planner :changes {board revised-policy}}])

;; The trusted host owns these bindings. Keep run-id stable across retries.
(def host
  {:control control-room :archive archive :base (:id captured-cut)
   :run run-id :seed 17 :rules rules-by-path
   :scenarios panel :objective :supply/v1 :score utility})

(def result (search/generation! host 0 population))
(def children
  (mapv (fn [parent] {:actor :planner :parent parent :changes {}})
        (:parents result)))
(search/generation! host 1 children)
~~~

Use `is.simm.simulation.search` as `search`. The [executable basin example](../runtime/test/is/simm/simulation/search_test.clj) includes host setup, a scripted SCI proposer and a Foerster forecast.

## What can change

Each replacement passes through `room/revise-network`. It can change a rule, schedule, speaker or subscription. Optional `:routes` maps existing destination ports to source ports, for example `{[board :east] [west :level]}`. Membership, state cells and room clocks stay fixed. Each design inherits declarations from its selected parent and starts from the common checkpoint. Numerical transitions run in isolation. Speaker declarations survive review without delivering messages or invoking a model.

The host must authenticate the proposer, authorize the batch and supply pure, versioned rules and scoring code. The actor keyword is attribution. Give a new run ID to a changed implementation because function bodies are outside the admission key. The host controls population size and which selected parents to reuse. Returned parent IDs repeat according to offspring counts. A child must cite a selected trial from the preceding generation of this campaign.

## What the score means

Supply a vector of scenarios with unique IDs, positive weights and equally long vectors of tick input maps. Or use `(search/scenarios (coupled/simulation checkpoint rules-by-path) horizon posterior)` to combine equal input trajectories and sum their normalized Foerster mass. Reuse only external draws whose law is unchanged by each policy. Simulate policy-dependent feedback inside the transition.

The scorer receives all views from the initial state through the last tick. Foerster normalizes the weighted mean utilities as log potentials and systematically resamples the population with a fixed seed. Utility scale controls selection pressure. Repeated designs share computation but retain separate selection weight per proposal.

The quota example rewards a council for feeding the west reading into both ports. Higher utility alone says nothing about the quality of evidence. Require independent sources where the institution needs them and check selected designs on held-out scenarios before deployment.

## Managed campaigns

The [resident host](../runtime/resident/is/simm/rooms/evolution_host.clj)
runs the same search algorithm with a Dvergr effect grant. The supervisor
supplies a live payer Run or explicitly requests `:replay`. The room program
receives proposals and selected parent IDs. It has no wallet operations.
The [team binding](../runtime/examples/is/simm/examples/team_host.clj) keeps
the grant through the independent review. Both stages use the same batch
admission and neither falls back to the room balance.

The workflow identifies a logical campaign by control room, base and
`:run` UUID. Its basis pins the evolution source, strategy, initial
campaign, scenario panel, seed, objective, engine and rules revisions.
Version the host functions explicitly when their behavior changes. Use a
new campaign UUID for a changed basis. The payer may change across retries.

A new batch reserves an attempt and charges the delegated wallet once
before scoring. Publication uses a fenced Datahike command and checks the
live Run on the archive writer. Replay verifies the original payer's debit,
the charge amount, ordered trial IDs and a digest of the retained results.
A released or changed body blocks replay. The meter stores references and
the digest, so releasing a trial cannot be undone through the meter.

Cancellation can interrupt scoring after payment. An unresolved attempt
requires reconciliation, even for deterministic scoring. Do not charge a
successor or reconstruct missing evidence automatically. A blocked archive
command can be [reconciled](room-programs.md#recovery-of-decisions-and-history-exports).
A committed archive without matching meter evidence still requires review.
The restart example closes its campaign owner before each JVM exits.
It exercises paid replay, not automatic takeover of a crashed worker.

## Standalone accounting

The host provisions whole `organization-evaluation` units on a separate Dvergr control wallet. Each admission consumes one unit per distinct design per panel entry. Ordinary forecasts have no such debit. These units measure admitted work. Provider bills and business entries stay separate.

1. Validate the designs and input ports before spending. Insufficient balance stops scoring.
2. Debit once via the governed wallet. The key binds the control room, run, base cut, seed, panel, objective, generation and ordered proposals. Changing proposal order creates another admission.
3. Archive trials and zero-offspring rejections together in Datahike. Use `history/graph`, `history/ancestry` and `history/read-cut` to review designs, inputs, outcomes and selection. Group by `:admission` when reconciling. Every trial repeats the **batch** amount in `:units`.
4. Retry with identical inputs. A completed batch returns stored results. The wallet and history have separate transactions. A failure between them leaves the debit in place. A retry can repeat pure work without another charge. Concurrent calls on one host can also repeat computation. Cross-process writer coordination and external effects are outside this guarantee.

Selection never approves or publishes a design. Apply a reviewed change through the owning room's authorization path.

## Restart check

From `runtime` with JDK 22, use two processes against disposable stores.

~~~bash
set -eu
root=$(mktemp -d)
trap 'rm -rf -- "$root"' EXIT
export DVERGR_HOME="$root/home"
for phase in seed reopen; do
  clojure -J-Djdk.virtualThreadScheduler.parallelism=32 -M:test -m is.simm.simulation.search-test "$phase" "$root/stores"
done
~~~

## Program a second opinion

The [basin reviewer](../runtime/examples/is/simm/examples/basin_review.clj) is a pure SCI program. Its `:next` function consumes observations and proposes an action. Its `:assess` and `:summarize` functions implement the institution's review policy. A [host adapter](../runtime/examples/is/simm/examples/review_host.clj) resolves trial IDs, authorizes evaluation against the selected population and returns a limited observation.

~~~clojure
;; The host loads an approved reviewer separately from the proposing agent.
(let [population (search/generation! host 0 proposals)
      request    ((:next reviewer) (select-keys population [:trials]))
      observed   (review/review! host population held-out reviewer (:evaluate request))]
  ((:next reviewer) (select-keys observed [:reviews])))
;; => {:refer [trial-id ...]}
~~~

Changing the review policy requires a fresh revision. The program can decide to evaluate a subset or refer nobody. Referral carries no authority. A host acting on a referral must verify the required evidence and permissions independently. This example invokes SCI callbacks locally. It does not install a persistent participant or schedule work autonomously.

Both search and review use the same budgeted simulation operation. Use `search/evaluate!` for another host program. Supply a request with a versioned `:revision` and any other parameters, an ordered vector of designs, a pure per-scenario function and a batch summary function. The latter gets one vector of assessments per position. It emits one history row per position with `:result`, optional `:evaluates` or `:parent` ancestry and optional `:rejection`. The operation binds the control room, base, panel, request and designs to the receipt. The search wrapper preserves its existing admission IDs for replay.

The example uses a wet search panel and a dry review panel. It refuses reuse of an exact input trajectory even under a different label. The review checks every tick against the prior authorized draw, rainfall, resulting stocks and reported levels. It also checks the declared source of each council input. Each evaluated design costs one unit per review scenario, including designs that fail. A review links to the trial through `:evaluates`. The original search weights and offspring stay intact.

These checks establish direct wiring and consistency with the simulated stocks. They cannot establish independent physical measurements, statistical independence of held-out data or honest upstream code. Repeated adaptive access can leak information about a test panel. Limit that access separately. The water balance is a domain invariant. Kontor independently governs the evaluation allowance.

## A resident reviewer

The [resident exercise](../runtime/test/is/simm/simulation/resident_test.clj) runs the same five trials using a Dvergr address backed by a Datahike journal. From `runtime`, run `./resident/run.sh` with JDK 22 and Clojure CLI. The [runtime](../runtime/deps.edn) pins Dvergr with the resident API.

The [reviewer](../runtime/examples/is/simm/examples/reviewer.clj) receives one selected trial ID per observation. The host asks for `:evaluate`, resolves the IDs against the authorized population, runs the approved basin assessment and returns each report ID, trial ID and pass flag. The reviewer answers `:refer`. The [auditor](../runtime/examples/is/simm/examples/auditor.clj) adds `:investigate` for failed report IDs. Neither program receives room handles, raw scenarios or ledger access.

1. Commit the reviewer to Geschichte and install its exact approved reference. Persist five trial observations. Close the process with the review already charged and archived but delivery outstanding.
2. Restore the binding and replay trial observations. Recover the existing receipt and reports. Deliver them and replace the reviewer with the newly approved auditor. Replaying the journal under the auditor computes its answers without another evaluation.
3. Restore the auditor and redeliver all ten observations. Check the referrals, investigation list, journal length, history and wallet.

The host keeps an approval manifest outside the candidate repository. Its saved report projection is a test oracle. Recovery reads the actual results from the evaluation archive. The resident's generation identifies an installation. The independent assessment revision identifies a scoring policy. Replacing a routing policy must not invalidate existing assessment receipts.

This fixture uses one population per address, an explicit recovery driver and clean process exits. A long-lived controller needs campaign-scoped queries and retention limits. Deliveries can repeat. Each accepted observation ID binds one payload. A failed delivery still requires host reconciliation. No shared transaction spans the ledger, review archive and resident journal.

## A team that changes its own review procedure

Run `./resident/run.sh team` from `runtime` with the same JDK. The [three-process exercise](../runtime/test/is/simm/simulation/team_test.clj) installs four durable addresses in one room. Each has its own journal. They share the room's evaluation allowance.

| Address | Program | Input and decision |
|---|---|---|
| Lead | [Coordinator](../runtime/examples/is/simm/examples/team/coordinator.clj) | Request work, compare ballots and propose a policy change when they differ |
| Evaluator | [Reviewer](../runtime/examples/is/simm/examples/reviewer.clj) | Return the assigned trial IDs for a single held-out evaluation |
| Water | [Stock reviewer](../runtime/examples/is/simm/examples/team/water.clj) | Check the report for depletion or unbalanced flows |
| Sources | [Source reviewer](../runtime/examples/is/simm/examples/team/sources.clj) | Compare actual and required reporting links |

The host asks the lead for `:next`. Its answer is an ordinary data request. The [host binding](../runtime/examples/is/simm/examples/team_host.clj) resolves the requested role, constrains the assignment to the selected population and records results as observations. The host sends each reviewer a projection of the same archived evidence. Neither sees the other's ballot. Their judgments share a simulation and its assumptions.

When both ballots agree the lead finishes. A disagreement triggers a request to replace the lead with the [consensus policy](../runtime/examples/is/simm/examples/team/consensus.clj). That policy requests a [source auditor](../runtime/examples/is/simm/examples/team/auditor.clj) that also checks for false readings. Dvergr replays the source address's existing observations. The auditor can therefore change its vote on inflated stock without asking for another simulation. The host retains both ballots with their program references. Referral requires affirmative votes from water and the auditor.

The test deliberately stops after the auditor is installed and before the lead receives confirmation. On restart the host compares the current committed reference with the requested target. If they match it acknowledges the installation without replacing it again. The final restart should produce only `[:done]`. The test also retries the earlier delegation and consultation to check receipt and journal idempotence.

This example uses deterministic SCI programs, one campaign per address and a bounded host loop. Ten evaluation units cover five search trials and five dry reviews. There is no charge for reinterpreting a stored report. Each replacement is limited to an approved reference for that address. The fixture permits no arbitrary code installation, billing changes or deployment.
