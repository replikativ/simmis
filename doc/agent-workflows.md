# Agent workflows that keep running

Design and acceptance cases for [A1–A10](spec.md#agents). The [review program](../runtime/resident/is/simm/rooms/review.clj)
runs from Clojure. The [Dvergr specification](https://github.com/replikativ/dvergr/blob/v0.2.455/doc/spec-v2.md)
describes live Run messages in R12 and review of a helper's files in F12.

## One project, many bounded Runs

Consider the caption “The new shop brought three new customers to the area.”
The editor knows three people chose the shop. The auditor sees two switches from
existing shops and a third from a category that includes people who bought nothing.
The auditor needs the previous and current totals for the same population. A
coordinator can answer immediately. Getting a city data partner to approve a
new source might take a week. These waits have different owners.

| Lifetime | Owner | What can change it |
|---|---|---|
| The maintained simulation and evidence | Simmis Memory and its reviewers | A proposal, under the normal publication rules |
| Which revision still needs review | An approved room program | An authorized event and a committed state transition |
| This period of paid work | One Simmis assignment admitted by `model_turn/command!` | A person or approved activity, with a payer and current rights |
| One helper and its work | Dvergr Run family | A bounded hire, live question, completion, settlement or cancellation |
| One language model call | The selected provider through Dvergr | A reservation, dispatch and reconciliation |
| A simulated shopper | The simulation | Its rules and recorded inputs alone |

Keep one active coordinator per room (A3). It can run helpers concurrently.
A waiting room program consumes no language model turns. The paid family can
finish. On the next event, the program may request a fresh admission through
the normal gate. Never persist a Run handle as the identity of a project.
A suggestion is not permission to start a recurring activity (A4, A5).

## Fund parallel work

On `simmis_ask-model`, the room owner can include `helper-reserve` in microdollars.
The usual opening hold covers a coordinator call. The optional amount adds room for
overlapping child wallets. For example, six independent tasks with a grant of
7,000,000 microdollars each request an extra 42,000,000. Size each grant for
the provider’s dispatch bound, which can exceed the eventual charge. Each hire
still needs an explicit resource grant and access policy.
In SCI, `(simmis.runs/call-reserve model-id)` returns the room’s usual opening
hold in microdollars, or nil for an unknown model. It spends nothing. Use it
as an estimate, then check `:run/status` and any error before using `:run/value`.
A coordinator may finish even if every helper failed to secure a reservation.

Keep each handle as soon as a hire succeeds. A later hire can throw before
returning a handle. At the top level in SCI, inspect the result with
`(select-keys @(a/result h) [:run/status :run/reason :run/error :run/value])`
where `a` names `dvergr.agent`. A UUID identifies the Run for later inspection.
Only the handle works with `a/result`. Keep error details private. For a failed
helper, the owner's Run tree shows a short explanation when the ledger provides
a recognized reason. A resource refusal and a failure preparing a model session
need different investigations. “Workspace discarded” describes what happened
to the helper’s working copy. A completed read-only review can return an
answer and discard its workspace.

The hold is capped by available credit and the monthly room limit. A request
can start with a smaller hold. Check individual Run outcomes before using the
results. The hold does not increase the spending limit or guarantee a provider
slot. Later refills cover the coordinator. Settlement releases unused credit.

## What parity means

These are workflow behaviors to test. The named products expose different subsets.

| Reference behavior | Native mechanism | Acceptance boundary |
|---|---|---|
| [Codex delegation](https://developers.openai.com/codex/subagents/) and [active turn steering](https://developers.openai.com/codex/app-server/) | Roster, hire, inspect, cancel, follow-up and Simmis steering | See the actual child and its limits. A steering receipt cannot certify the next answer incorporated it. |
| [Claude Code subagents](https://code.claude.com/docs/en/sub-agents) and [experimental teams](https://code.claude.com/docs/en/agent-teams) | Private working context and explicit grants. Dvergr R12 adds live parent and child messages. | A blocked helper can ask and resume. Direct teammate chat and shared task claiming remain open. |
| [OpenCode child sessions](https://opencode.ai/docs/agents/) | Completion delivered to the coordinator, then a follow-up using the completed handle | A second round retains context while the handle lives. A later room activation needs durable evidence. |
| Continuous monitoring | One Spindel task for a reviewed room program, with a durable cursor and state | Reopening an acknowledged request recovers it without a second dispatch. Unknown paid work needs reconciliation. |
| Team review | A reviewer sees a particular revision and names it in the verdict | A later edit invalidates that verdict. Human publication remains separate. |

The [Codex control interface](https://github.com/openai/codex/blob/dcfcefa/codex-rs/core/src/agent/api.rs)
separates sending, taking messages, watching for changes and interrupting
work. Dvergr can expose equivalent observations from its log and tasks.
A new provider should pass the same tests. Record separately which features the
native harness supplies and which a remote session can actually perform.

## A small live protocol

Dvergr owns the durable control Room, Run family, effect boundary and model
step. Under Dvergr R12 an SCI or model helper can
send progress to its immediate parent or ask one outstanding question.
An SCI program awaits a position in its inbox or a child result. Model
helpers suspend between calls for up to 30 seconds. The parent can send to a live direct child by handle. A question has
a UUID. Only a matching reply from the parent satisfies it. An ordinary note
does not. A coordinator expecting questions should yield its turn. Blocking
inside a tool on the helper's terminal result prevents it answering.

A bounded wait ends with a reply, timeout or owner cancellation. The host
does not inject a tool result into an in-flight provider request. If the
helper has finished, use a follow-up or a new assignment. Room history
retains the messages. A cold start does not reanimate an interrupted Run,
assume that text was acted upon, or replay a paid request (A2).

Treat messages as data. Never derive identity, permissions, payer, approval,
or an instruction to execute code from a model's text. An authorized sender
can still disclose information by quoting it. Give helpers only the evidence
needed for the job and restrict destinations to approved routes. Use a
Memory reference including generation and revision for large artifacts.
Apply existing visibility checks to every observation. A UI should display
who is waiting on whom and the current revision without exposing a private
model conversation.

## Follow the work in the desktop

The owner's recent Runs carry the same bounded family as `model-run` with
`family` requested. Chat and Activity count descendants by execution status.
Settlement is separate. Only same-room parent edges connect the tree. A
helper in another room or a causal reference grants no access. Neither tool
arguments nor messages travel with the tree. Live events trigger refreshes,
and reopening the desk reconstructs the view from recorded Runs. See
[Follow and steer a Run](room-agents.md#follow-and-steer-a-run).

## Hand a Run to a room agent

One Simmis instance owns the profile. A signed-in person can start work in the
desktop, inspect it over MCP and steer it from the system REPL. Every surface
uses the same operations, room, principal and Run ID. Do not open the profile
again in another JVM. A system REPL has host privileges. Give an external
supervisor a scoped MCP session and keep the host REPL local.

| Operation | MCP name | What to check |
|---|---|---|
| Preview the request | `simmis_model-context` | Pin the context digest and choose an offered model. |
| Assign the work | `simmis_ask-model` | Save the command ID before sending. Record the Run ID when it arrives. |
| Recover the Run ID | `simmis_receipt` | Use the original room and command ID. A recorded assignment returns `run` to the asker. |
| Inspect | `simmis_model-run` | An owner can request `family` to see the Run tree. Check the limit flag, status, guidance and settlement. |
| Correct | `simmis_steer-model` | Only the original asker can steer. Keep the command ID and verify the step, then check the actual answer. |
| Stop | `simmis_stop-model` | The owner or asker requests a stop. Confirm terminal status and settlement. |

In the system REPL, use the running instance's host and the authenticated actor.
For example, with a room ID, agent ID and configured route, an owner can write

```clojure
(require '[is.simm.desktop.operations :as ops])
(defn call [op args]
  (let [result (ops/invoke! host actor op (assoc args :room room))]
    (when (:error result) (throw (ex-info "Room refused" result)))
    result))
(def brief {:agent agent :route route :text "Check the simulation evidence."})
(def digest (get-in (call :model-context brief) [:context :digest]))
(def request (assoc brief :command (str (random-uuid)) :context-digest digest))
(def id (get-in (call :ask-model request) [:receipt :run]))
(call :model-run {:run id :family true})
(def correction {:run id :command (str (random-uuid)) :text "Use the paired sample."})
(call :steer-model correction)
```

`:waiting-for-helpers?` appears on the live receipt
when the coordinator parks. A newly journaled steering command signals that
Run. Its ordinary host callback supplies any unread guidance before the next
model call. Waking neither interrupts provider work nor overrides limits.
The flag can disappear at any time. Retry the same command to resolve an
uncertain acknowledgement. Giving a new command ID means new input.

The Vancouver REPL exercise used an Astra subscription coordinator and two
nested, pinned SCI Runs. The counter asked the analyst for a baseline. The
analyst asked Astra and both programs waited with `agent/message-at`.
An owner-side supervisor committed the outstanding question, used
`resident/replace!` to change the evidence rule, rejected a mismatched
revision and computed a correction from paired data. It sent that correction
via the in-process MCP handler. Retrying the same command from the REPL
produced one guidance entry. The replies carried the new code through both
levels. All three Runs completed and settled. The supervisor was local to
the exercise. This tested neither a remote transport nor autonomous changes
to an active model's code.

## One thread, two decisions

For a Vancouver project, keep a plan in a Memory. Link to a milestone such as
“Check whether Broadway riders switched routes” by its block identity (B4–B5).
Give the milestone a room thread. A plan can span many threads and proposals.
Use [the usual proposal controls](proposals.md#discuss-and-ask-for-changes).

1. Ask the coordinator to compare the same riders in two scenarios. Give a
   counter read access to the inputs. Let a writer change the analysis in its
   own fork. A helper that only returns a count can discard its files.
2. The coordinator reviews the writer's work while both branches exist.
   It can discard it or merge the reviewed changes **into its own fork**.
   Resolve the helpers before finishing. Keep their working notes and logs
   private. The room needs the evidence, unresolved questions and proposal.
3. A successful Run can produce one proposal per changed Memory. When a
   top-level request creates a single new proposal, it uses the request's
   thread. If the agent continues its open proposal in the same Memory,
   the next version keeps the original thread, even when you started a
   new conversation. Keep the proposal ID, version and tip with each
   request. Check the whole version before deciding. A thread gives no
   additional access.
4. **Comment** discusses the evidence without hiring anyone. **Request changes**
   asks for another version. **Build on this** could add a map that needs
   the analysis and can be accepted separately after it. Only a person with
   D2 rights can accept a version into the shared Memory (D3). A helper's
   merge and the coordinator's verdict confer no such right.

The coordinator can use these SCI forms for a writer that needs no
conversation. Here `folder` is the absolute
mount of the analysis Memory. A conversational helper needs the live message
loop above instead of waiting inside a tool.

```clojure
(require '[dvergr.agent :as agent] '[dvergr.room :as room])
(def h (agent/hire! team :writer {:task brief :access {folder :fork}
                                  :settlement :review}))
(def result @(agent/result h))
;; Continue only on :completed with :run/settlement-status :review.
(def fork (:run/world result))
(def reviewed (room/review fork))
(agent/read-file h (str folder "/Rules.md"))
;; After checking the diff, pending edits and evidence, choose one.
(if approved?
  (room/merge! (agent/room-id) fork (:state reviewed))
  (room/discard! fork))
(agent/observe (agent/run-id h))
```

The optional third argument pins the helper's state. Keep the token from
**before** inspection. A refusal requires another review. Check the actual
settlement. Pending mounted edits appear as counts by repository. Inspect
known paths with the hirer's current grants. If the review cannot account for
every change, discard or ask for a narrower attempt. This policy belongs to
the coordinator. A general two-argument merge remains available.

### Two writers in one Memory

A merge can move the parent of a sibling fork, even if the two writers changed
different files. A reviewable diff alone cannot guarantee the merge. Check
the settlement even after a fresh inspection. Before hiring either writer, record **all** the small text
files each depends on, including the files it may create. For example, the writer
reads Inputs.md and produces Summary.md.

```clojure
(require '[simmis.review :as review])
(def base (review/snapshot folder ["Inputs.md" "Summary.md"]))
;; Hire as above. After the first merge, inspect the second writer's
;; original review and text. Select only the edits you want to carry over.
(def job (review/prepare! h folder base ["Summary.md"]))
```

* `:conflict` lists changed paths, including inputs. Reconsider the work or
  commission a revision. Taking another snapshot now would hide the conflict.
* `:unchanged` needs no new fork.
* `:started` gives the source Run id and a new `:handle`. Await its result.
  Require a completed Run, a reviewable fork, the expected diff and the exact
  text. Merge with its own reviewed state. Discard the original fork only when
  satisfied. A later parent change can make this review stale too.

The program checks the snapshot again inside the fresh fork before writing.
It copies selected text as data within the SCI argument limit. It does not
discover read dependencies, resolve overlapping edits, copy binaries or
replay deletions. The coordinator supplies the dependency list and assesses
whether previous reasoning still applies. Inspect the program with
`(simmis.library/source 'simmis.review)`.

For work that takes days, finish a coherent proposal before commissioning
expensive checks. If a revision runs out of credit, its own edits disappear.
The previous proposal is still there after restart (A9). A retained helper
fork is temporary (Dvergr F6a and F11). Drafts let a person and
an agent edit the same page across Runs (C6). Only a person proposes the draft.

For continuous work, let the approved room program below track which
milestone needs review. Bind the assignment to the proposal ID and tip, input
versions, scenario, seed and check revision. Supersede the assignment when
any of those change. Admit a fresh bounded Run for the next authorized
request. Never replay an uncertain paid call (A2). Propose simulation source
and reproducible evidence. Alternative simulated histories stay separate
(S3–S4).

### Continue a draft after interruption

Keep the request command ID, the assignment and its inputs outside the
agent's temporary workspace. After reconnecting, call `:receipt` with the
room and command ID as the original asker. For a recorded `:ask-model`,
use the returned `:run` with `:model-run`. A receipt proves admission only.
Check execution, settlement and the actual draft separately. A missing
receipt alone cannot rule out a request still in transit. Never create
another command to retry an uncertain dispatch.

To commission the next piece of work, first read the saved draft. Decide
whether to continue from that version. Preview a fresh request with
`:review` set to the draft ID and compare the preview with that decision.

```clojure
(def revision {:agent agent :route route :review (:id draft)
               :text "Check the saved model and add the missing comparisons."})
(def context (:context (call :model-context revision)))
(when-not (= {:status :draft :tip (:tip draft)} (:review-basis context))
  (throw (ex-info "Review the current draft before continuing" {})))
(def next-request (assoc revision :command (str (random-uuid))
                         :context-digest (:digest context)))
;; Save next-request before sending it.
(call :ask-model next-request)
```

If the file changes or the draft becomes a proposal between preview and
admission, the pinned request is stale. Return to review. The preview
does not lock the file or grant permission to work on it.

## Continuous review in the REPL

The [test](../runtime/test/is/simm/rooms/review_test.clj) opens a resident on a
Datahike store, supersedes an assignment, closes the resident and reopens it.
The event ID belongs to the host. A duplicate returns the saved result. The
current state may have advanced since that receipt. Consult the current state
before acting. An assignment names a reviewer Run and an opaque basis. In
production bind that basis to the reviewed artifact, scenario, input data,
rules, seed and evaluation revision. The example has no dispatch or publication
capability and trusts its host to supply authorized events.

| Input | Precondition | Committed result |
|---|---|---|
| Assign | Names the current request, or none for the first assignment | New request ID, Run and basis. Prior acknowledgement and verdict cleared. |
| Acknowledge | Current request, Run and basis, still assigned | Reviewer acknowledged this revision |
| Verdict | Same triple and acknowledged | Pass or revise |
| Cancel | Host authorized the stop | Closed to later work |

Acknowledge is a distinct action. In the production adapter the host must
associate it with the actual reviewer Run and the delivered revision.
A provider's successful HTTP response proves neither acknowledgement nor approval.
The example models one review per workflow. It does not adjudicate competing
reviewers, process access revocation or automatically retire an active Run.

### Choose a check for the next draft

On the latest draft, the room owner can choose a file and check alongside
the revision agent, then use **Request changes**. **No check** is the
default. See **Activity → Runs** for the version and number of cases that
matched. The draft stays open. For a changed `.model.clj` file, replay
starts twice from seed 7 with no inputs for one simulated second in fresh
interpreters. Agreement covers the study declaration, state sequence and
metrics on this one trajectory. A constant model can pass. To assess
predictions, use observations withheld from the builder.

The same operations are available through MCP and the host REPL. With
`call` bound to the owner's operations, first read `:read-proposal` with
`:memory` and `:proposal`. Pick one entry from `[:proposal :evaluations]`
by its path and label. The offered ID pins the draft and checker together.

```clojure
(def request {:room room :review proposal :agent agent
              :text instruction :evaluation (:id choice)})
(def preview (:context (call :model-context request)))
;; Inspect the preview before sending. Keep this command for recovery.
(def command (str (random-uuid)))
(def reply (call :ask-model (assoc request :command command
                                  :context-digest (:digest preview))))
(def run (get-in reply [:receipt :run]))
(get-in (call :model-run {:room room :run run}) [:run :measurement])
```

Use the same command with `:receipt` after a lost response. A selected
check excludes stacking and automatic repair. The Run's journal records
the choice and the result. A shutdown between them can leave the check
interrupted. Reading the Run starts neither a check nor another hire.

For additional checks, pass a registry to the instance. A coordinator can
propose an expectation as data in a Memory. The host controls which
expectations are offered and on which paths.

```clojure
(require '[is.simm.desktop.draft-evaluation :as evaluation])
{:draft-checks
 {[room memory "Outcome.txt"]
  [(evaluation/text-check "Delivery decision" {:equals "dispatch"})
   {:label "Held-out stops" :cases 12
    :basis [checker-revision input-revision seed]
    :check count-passing-stops}]}}
```

Use distinct labels. Change the basis whenever the implementation, data
or settings change. Use opaque version IDs for confidential references.
The choice ID is a content hash. Reserve `text-check` for public examples.
Supply a bounded, local function from bytes to a count. It runs outside
the room lock on the worker finishing the Run. An expensive simulation or
paid judge needs its own admitted work and evidence.

### A coordinator can design a different experiment

Inside a Simmis Run, a coordinator can use `clojure_eval` to build a
Dvergr roster, generate environments with tasks and `:checks/expect`
judges, make a dataset and call `agent/run-experiment!`. The
[integration test](../runtime/test/is/simm/desktop/draft_evaluation_test.clj)
uses a scripted coordinator and a sandboxed carrier program with capacity
two. Two parallel cases ask for one and three deliveries. The coordinator
gets one success and one miss. Both child worlds are discarded. Generate
IDs that survive EDN round trips, such as `:delivery/case-1`. Check the
scorecard for every expected case. A completed job can have incomplete
evidence.

The inner experiment can guide another edit. Keep its task generator,
candidate and judge revisions with the proposal. To make an independent
claim, freeze the candidate before running separately controlled cases.
Each further agent call needs the caller's available tools, authority and
budget. Keep effectful calls in managed Runs. To replay a model that uses
their answers, record the answers as versioned inputs. Replaying a
simulation step grants no new spending authority.

### Measure one agent revision from a private journal

The [evaluation adapter](../runtime/resident/is/simm/rooms/review_host.clj)
runs the same review program with a private journal.
Use it from a trusted Simmis host. Give each exercise a fresh
workflow UUID. Keep that ID and the Datahike store across restarts.

The host approves a draft, the exact context preview and a checker. The
checker takes the requested file as bytes and returns the number of cases
that passed. Use the same checker for scripted and real agents. Keep the
reference inputs outside the agent's reach. Treat the file as untrusted
data. For a model, use the simulation interpreter. Never load an agent's
source into the host REPL.

```clojure
(require '[is.simm.rooms.review-host :as review]
         '[is.simm.desktop.operations :as ops])
(def exercise
  (review/open!
    {:invoke! (partial ops/invoke! host) :room room :actor owner
     :storage {:conn private-conn :workflow workflow-id}
     :evaluation {:checker checker-id :inputs inputs-id :seed seed}
     :cases 12 :check count-passing-cases}))

;; Once, after comparing the preview with the draft you chose.
(review/start! exercise
  {:memory memory :proposal (:id draft) :path "Plan.md"
   :agent agent :route route :text instruction :context context})
```

Only the explicit start can spend credit. The program first commits a
command ID and the approved basis. If the response disappears, reopen
with the same options and call `review/advance!`. It checks the asker's
receipt and the admitted Run. Inspect an unknown outcome before doing
anything else. A pending journal delivery requires Dvergr reconciliation.
The host must supply the same trusted checker when reopening. Identify
its implementation, reference data and settings in `:evaluation`.

Run `(review/follow! exercise await-change!)` on a separate worker. Supply
a function that takes a buffered notification from the instance's
`:wake!` callback and returns false on timeout or shutdown. Subscribe
before starting the worker so a completion during inspection stays queued.
Keep the callback itself nonblocking. A timeout pauses observation. Use
the ordinary stop operation to stop a Run. Call `review/close!` after the
worker returns. Closing the observer leaves the assignment in its journal.

A completed, published and settled Run must have produced the immediate
next version of this draft. The host reads the pinned file and checks the
version again after scoring. A change yields `:stale`. A valid count yields
`:matched` or `:mismatch`. An invalid count or checker failure is reported
separately. The recorded result describes only that revision and those
cases. The program cannot promote a draft or accept a proposal. Keep its
private state behind the same access checks as the Run.

### Let the agent design an experiment

Start with a draft of `Shop.model.clj` and a matching `Shop.scene.js` in
the same Memory. Ask the coordinator to use the model's seeded `random`
in `init` to generate a case, compare two policies on the same case and
return numeric `:metrics` in `view`. For example, a shop could compare
two reorder rules by counting unfilled orders. Give the model a way to
take a specified case in `step` so the host can check both policies on
independent inputs. Agree on units and tie breaking before the Run.

Use the private journal above with these additional settings. The owner
chooses the limits and supplies the checker. The draft provides the code.

```clojure
(def experiment {:generation generation :seed 27 :seconds 1
                 :repetitions 24 :workers 2 :max-microdollars 16000000})
(def request {:review (:id draft) :agent agent :route route :text instruction
              :max-microdollars (:max-microdollars experiment)})
(def context (:context (ops/invoke! host owner :model-context
                                    (assoc request :room room))))
;; Inspect the context before starting. Keep the options and workflow ID.
(def exercise (review/open! (assoc options :experiment experiment)))
(review/start! exercise
  {:memory memory :proposal (:id draft) :path "Shop.model.clj"
   :agent agent :route route :text instruction :context context})
```

The owner can also give `max-microdollars` to `model-context` and
`ask-model` for a revision without a batch. This covers the coordinator
and helpers together at Simmis accounting prices. Available credit and
the room budget still apply. Leave out `helper-reserve` and `repair`.
The limit must cover the reservation for a call before it can run.

Use `advance!` after reopening, or drive `follow!` with bounded waits
that also wake periodically for batch progress. At `:batch-ready` the next
advance requests the usual verified batch on the exact successor. If workers
are busy, `:batch-busy` pauses observation until you advance again. During
`:sampling` the observer checks the recorded batch ID. At `:batch-stopped`
inspect the attempt. An authorized person can explicitly resume an eligible
attempt through `simulation-job`. Advancing the journal only checks its
status. A repeatability failure blocks scoring.

Inspect `:job` for measurements and `:score` for the independent result.
The checker still receives only the pinned model bytes. Keep it deterministic
and safe to repeat. A match establishes only what the checker tested.
The model runs in the simulation interpreter. Agent hires belong to the
authoring Run and require its permissions and funds.

### Run a coordinator program from a draft

An owner can commission an agent to write a workflow and inspect the
submitted version before running it. The authoring Run ends first. In the
next Run, Dvergr executes the approved Clojure source in its SCI sandbox.
Use this when the procedure itself matters, for example to give two
implementations the same inputs, apply a judge and stop after one round.

Start with the private exercise and `experiment` above. Put the model and
scene in the Memory. Have the author submit `Team.clj` as a changed file in
a draft. A minimal program could copy one of two candidate models.

```clojure
(ns workflow)
(defn run [{:keys [folder text]}]
  (let [candidate (if (= text "Use the small shop") "Small.clj" "Large.clj")]
    (spit (str folder "/Shop.model.clj") (slurp (str folder "/" candidate)))
    (str "Selected " candidate)))
```

The argument includes the mounted Memory folder, request text and the
route's provider and model. No conversation is passed as input. Return
a short nonempty string for the Run reply. Use `dvergr.agent` for helpers.
The [working example](../runtime/test/is/simm/rooms/review_host_test.clj)
hires two sandboxed agents before waiting for either, compares their
results and writes a model. The program chooses the roles, inputs, judge
and stopping rule. A child that needs no files can use `:access {}` and
`:settlement :discard`.

```clojure
;; In the trusted host, with an exercise opened using :experiment.
(def proposed
  (review/preview-workflow exercise
    {:memory memory :proposal (:id draft) :path "Shop.model.clj"
     :agent agent :route route :text "Use the small shop"}
    "Team.clj" 60000))
(select-keys proposed [:source :context :text :measurement])
;; Only after inspecting the code, inputs, permissions and limits.
(review/start! exercise proposed)
```

Review the entire draft, including any files the program loads. The code
gets the agent's workspace rights. It may hire helpers, which can cost
money. Keep private evaluation inputs in the host. The source limit is
64 KiB. The deadline for the program is 1 to 600000 milliseconds and
excludes the simulation batch and independent checker. The owner can
stop the Run. A change of instructions needs a fresh preview.

### Running a proposed workflow in a room

As the room owner, open the latest draft in **Proposals**. Beside the changed
Clojure file that defines `(ns workflow)`, choose **Review and run**. Read the
complete source shown for this version. **Open proposed file** opens an
editable Memory page which can include newer changes from the Memory.
Select the coordinator, route, task, expected output,
spending limit and timeout. The task appears in the proposal thread.
Rehearsal works for deterministic programs. The room needs available credit
even when execution ultimately costs nothing.

**Preview permissions and checks** shows the file access of the assignment.
The output path tells an optional check which file to measure. It does not
restrict what the program can edit. Choosing a check refreshes the preview.
Only **Run once** starts work. In the room, open **Participants → Activity →
Runs** for the helper tree and result. Open the proposal to compare versions.
Review and acceptance stay separate. A repeatable model can still be wrong.

An owner using full-account MCP has the same authority. Read
`simmis_read-proposal` with the draft version, path and `side="after"`.
Inspect the decoded bytes and use `document.source-id` (the string form of
`hasch/uuid` of those bytes). Send `simmis_model-context` the usual revision
request including `max-microdollars` and a `workflow` object with `path`,
`source-id`, `timeout-ms` and optionally `output`. Check the draft tip,
`access` and `evaluations`. To measure the output, repeat the preview with
the chosen top-level `evaluation` ID. Pass the unchanged request and final
`context.digest` as `context-digest` to `simmis_ask-model` with one new
command ID. Reuse it on retry. The host verifies the seeded source before
execution. A fresh command can start fresh work.

### Follow a simulation after the coordinator finishes

For a `.model.clj` output, choose a check and open **Optional simulation
batch before scoring**. Set the first seed, seed count, duration and worker
count. Choose **Add batch to preview** and confirm the number of simulations
with **Run once with batch**. To measure the next draft directly, omit the batch.
The program timeout and spending limit cover the coordinator and helpers.
The simulation and trusted checker run separately on the instance.

Through MCP include these fields inside `workflow` along with the reviewed
source, timeout and output. Keep the selected `evaluation` at the top level.

```clojure
:batch {:seed 27 :repetitions 8 :seconds 1 :workers 2}
```

The instance follows the published Run using the same review program as the
private exercise. It waits for capacity and runs the exact successor twice
per seed from initialization with no inputs. The thread and Runs show
progress. Read `run.measurement` in `simmis_model-run` for the output version,
job, metric means and separate score. A checker must be safe to repeat if
the process exits before recording the result. Keep its reference data and
basis stable across restarts.

On restart Simmis follows the recorded batch ID. Before the ID was recorded,
the same settings on the same version identify the existing job. Changing the
draft, engine or authority invalidates continued sampling. For an interrupted
or cancelled batch, use `simmis_simulation-job` with the same room, Memory,
generation, proposal, output version, tip and path, `batch="resume"`, and
the recorded `batch_id` and `attempt`. A replay mismatch cannot be resumed.
No recovery step starts another coordinator. A terminated program needs a
new approval. For a separately opened private journal use `advance!` as above.

## Two execution modes, independent of how calls are paid for

**Dvergr owns the loop.** This is the first path to ship. Dvergr chooses
a model per agent, presents permitted tools and accounts for each step.
A coordinator on a personal Codex subscription and a helper on a direct
API can use exactly the same Run protocol. The model must implement the
required tools reliably. Use a full model ID for an explicitly registered
OpenAI-compatible service. Dvergr also has direct Anthropic, OpenAI and
Fireworks adapters. The Simmis [route catalog](../runtime/resident/is/simm/desktop/models.clj)
filters provider-wide offerings for tool support and positive output pricing.
Explicit IDs still require actual model and provider resolution. Establish a
compute allowance for zero-price local models before offering them unattended.
Subscription list-price accounting is a budget convention, separate from
an invoice or a provider's quota.

**An external harness owns a session.** Dvergr already distinguishes
[Claude Code text mode and MCP relay mode](https://github.com/replikativ/dvergr/blob/7f875110/doc/agent-harness.md#who-runs-the-tool-loop).
In relay mode a single invocation can do several model steps. The new wait
starts when control returns to Dvergr. Test that boundary separately before
promising live steering inside a CLI invocation.

For full session integration, treat the worker as a bounded session with
an external ID, capability declaration, allowed tools, cancellation contract
and artifact return. A Codex app server, an unmodified Claude Code session
or an OpenCode instance could implement that proposed interface. A CLI
used as a model transport alone does not provide session parity. An external worker's private subtasks cannot be counted as native
Runs unless the host actually admits them. Refuse recursive delegation when
its effects or cost cannot be contained. Integrate a future Antigravity
adapter on demonstrated capabilities only.

**Admission policy.** Pin the provider, exact model, execution mode, authority
and price basis before a hire. The effective set must be the intersection of
instance, payer, assignment and parent grants. Dvergr already has provider,
tool and program restrictions. Simmis's visible model menu by itself does
not establish a per-child model allowlist. Prove enforcement on the child
dispatch path before exposing mixed teams to customers. A route change
requires a fresh admission. Never silently switch a subscription to a paid API.
Keep credentials with the authorized provider client. Distinguish individual
sign-in from service-funded deployment. Check [OpenAI authentication](https://developers.openai.com/codex/auth/)
and [Anthropic's integration terms](https://code.claude.com/docs/en/legal-and-compliance)
for each deployment.

## What still needs testing

The room bus and Run ledger hold the durable message and execution histories.
The Simmis integration test for A10 checks refusal of a stale review, a successful
merge, a discard and the separate decision to accept the proposal.

1. Exercise the subscription coordinator and
   direct API helper in the same instance. Reject unapproved child routes
   before spending. Test a tool-capable open-weight model and Claude Code
   separately, including missing usage, rejection and cancellation.
2. Bind reviewed room programs to approved activities. Admit each new
   occurrence once through A1. Stop on changed authority, exhausted credit,
   deadline, unanswered review or unknown dispatch. Recover through receipts.
3. Expose the same scoped controls through operations, MCP and Room Activity.
   Test a second user, revoked access, a crash during delivery and stale
   evidence before inviting collaborators. Consider explicit sibling routes
   only when the coordinator relay is a measured bottleneck.

The release test is a single Vancouver revision. Ask for missing denominators,
change the evidence while work is outstanding, restart the room, reject the
old verdict, and accept the new one only after acknowledgement. Check the
actual Run IDs, published result, settlement, credit and absence of work after
cancellation. A caption passing this exercise still needs a scientifically
credible simulation and human review before it is sold.
