# Experiments and evaluations

Experiments run beside the desktop, in their own process and home. A passing
result does not deploy a change.

## Evaluate Harbour Tools

This opt-in exercise uses a real Codex subscription through Dvergr. It sends
fictional company data to the provider and consumes subscription usage. Run
one attempt from the repository root with a signed-in account and a model
available to that account. Use a new home each time.

```sh
cd desktop
DVERGR_HOME="$(mktemp -d)" clojure -Sdeps '{:aliases {:work {:extra-paths ["../runtime/test"]}}}' \
  -M:server:test:work -m is.simm.desktop.company-eval codex-subscription-astra-6.2 inquiry
```

Choose one story per attempt with the last argument. Omitting it runs `stock`.

**A working week** (`week`). Choose this to run all five stories in one company.
The days describe the sequence of work. The exercise does not advance the clock.
It uses up to nine agent Runs and stops at the first failed stage. The report
keeps each attempted day under `:days`, with its answers, receipts and problems.

| Day | What carries forward |
|---|---|
| Monday | Kim and Sam review the inquiry. The accepted record is the only customer. |
| Tuesday | Elena borrows both tools. A second request for the drill must leave both loans alone. |
| Wednesday | Kim and Sam accept the 40-bit order from the stock simulation. Nordic quotes 2.00 per bit. |
| Thursday | Nordic bills 40 bits at 2.25. Mira checks the bill against the accepted quantity and quote, then checks Sam’s correction. |
| Friday | Elena returns the drill. Sam leaves the return and the holiday notice pending. After the transfer and move, Kim approves both and asks Mira for a report. |

The report must end with `Monday | Ladder | Elena Example | 40 | 80.00`.
After reopening, the evaluator checks the customer, both loan records, order,
holiday notice, journal, balances, recurring work and Kim’s charge. People
and supplier documents are scripted. No order is sent.

**Customer inquiry** (`inquiry`). Kim posts a phone inquiry and asks Mira
to prepare a customer record. The evaluator checks Kim’s draft before
review. It must add one typed customer page with the right name, email and
Inquiry status. The note must link to the drill and mention “next week” and
“after 4 pm” (or “after 16:00”). These wording checks can miss equivalent
phrases. Kim proposes the unchanged draft and Sam accepts it. After reopening,
both must find one matching customer in the table and through search.

**Lending and returns** (`lending`). Start with Elena already registered.
One attempt uses up to four agent Runs and stops at the first failed step.
Sam allows lending for the room only after the drill request matches the
tool, customer and due date and the loan book is still empty. The ladder
loan must then go through under that permission. After moving the company
to another folder, Kim asks to lend the drill again. Mira must end the
answer with `ALREADY OUT` and leave both loans alone. Returning the drill
requires a fresh request, which Sam approves once. After reopening, the
drill must be back and only the ladder out. The score checks the action
cards and loan records. Read the answers to judge how clearly Mira
distinguishes a request from a completed action.

**Invoice review** (`invoice`). Kim asks Mira to check invoice 114 against
the order and the December journal. The invoice bills 90.00 for an 80.00
order. Only opening capital has been posted. If this check passes, the
evaluator verifies that Kim cannot post and plays Sam making a deliberate
mistake in the fictional book. Sam posts 90.00, reverses that entry and
posts 80.00. After reopening, Mira must identify the reversal, count all
four journal entries and report the balances of 80.00 for stock expense
and −80.00 for supplier liabilities. Both Runs must leave the Memory and
journal unchanged. The evaluator checks the final lines in the requested
format and independently reads the journal and ledgers after reopening.
Review the explanation separately.

**Employee handover** (`handover`). Sam leaves a draft holiday notice and
Mira requests a loan of the drill to Elena. The evaluator verifies that the
admin cannot transfer the room while Sam is active. It suspends Sam,
transfers the room and Suppliers Memory to Kim, then moves the company to
a new folder and reopens it. Sam must lose access. Kim must see both pending
decisions, an empty agent workspace list and Sam’s recurring work on hold.

Kim proposes and accepts the notice, approves the loan once and authorizes
new recurring work. Mira must read back the closure day, tool and borrower
without changing anything. The final line must be `Monday | Drill | Elena Example`.
After reopening, the evaluator checks the published notice, loan, recurring
work and Kim’s charge for the second Run alone. The evaluator plays the
admin and both owners. Mira has no role in granting access.

**Stock planning** (`stock`). Kim asks Mira to compare two packs of drill bits over one simulated week.
Mira must leave both orders selectable in the room and put the recommended
quantity alone on the last line. The evaluator reads the recorded trials,
checks the inputs and outcomes against the same criteria as the scripted
company test, and checks for changes before review. It then plays Kim and
Sam through the usual draft, proposal and acceptance commands. Nothing is
sent to a supplier.

The final EDN map includes the story, problems and score. Lending, invoice
review and handover list each task, answer, request cards and Run receipt under `:turns`. Stock and inquiry
give one answer and receipt with trial cards or a draft ID and path.
A score of 1 means all checks passed, including those after reopening. A score of 0 records a failed attempt. A setup
error without a report is not a score. The receipt includes elapsed
milliseconds for the agent and credit charged in microdollars at list prices.
Keep each report, including failures. Report passes over attempts per model.
One success does not establish reliability. Read the explanation yourself,
as the score covers only the checks described above.

## Evaluate wiki maintenance

Use the [wiki bundle](../examples/evals/wiki-maintenance)
to compare outputs on fixed cases. Include cases where leaving the wiki
alone is correct. A bundle evaluates its own tool profile. Test the live
schedule, permissions and prompt separately.

From the `examples/` directory, start a separate REPL with
`clojure -M:test`. Use a new Dvergr home for experiments. Never point this
at a desktop profile. The following example uses scripted answers and
does not contact a model provider.

```clojure
(require '[dvergr.catalog.room :as room]
         '[is.simm.workflow-eval :as ev])

(def wiki (room/read-dir "evals/wiki-maintenance"))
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
clojure -M:test -m is.simm.workflow-eval evals/wiki-maintenance options.edn
```

## Authoring in an authorized Memory

Use the native Dvergr folder layout in an ordinary Memory. For example,
`workflows/onboarding/` contains `workflow.edn`, `checker.clj`,
`calibration.edn`, `benchmark.edn` and `cases/<id>/`. Keep inputs under
each case's `fixtures/`, separate from `gold.edn`. Agents propose file
edits in their workspace. Inspect and accept them before evaluation.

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

From `examples/` with JDK 22, run

```sh
clojure -M:test -e "(require 'is.simm.shop-test) (let [r (clojure.test/run-tests 'is.simm.shop-test)] (System/exit (if (clojure.test/successful? r) 0 1)))"
```

The [test](../examples/test/is/simm/shop_test.clj) uses a disposable room
and file-backed Memory. [The monitor](../examples/src/is/simm/shop/watch.sci)
records a forecast before accepting a later observation. The host is
responsible for authenticating and ordering the evidence. A hit resets
the miss count. Two consecutive misses hold the monitor for review.
This threshold is a demonstration policy, not a statistical drift test.

The [builder](../examples/src/is/simm/shop/repair.sci) tries changes
to capacity and backlog handling. Passing candidates face a second set
of cases before the host stages a proposed edit. This example accepts
that edit explicitly.
