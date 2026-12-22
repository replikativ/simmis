# Maintaining a room wiki

## A · What survives from the earlier workflow

The [v6 instructions](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/resources/is/simm/workflows/maintain-wiki/v6/workflow.edn)
and [ground, reconcile, synthesize](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/conversation-digests-and-knowledge.md#default-wiki-program-ground-reconcile-synthesize)
already describe the two directions of maintenance. Keep the following
contracts for unattended runs. Automatic capture requires a separate opt-in.

| Earlier implementation | Decision for the new runtime |
|---|---|
| [Room evidence](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/ops/room_evidence.clj) | Preserve the exact source, speaker, role, thread, timestamp, store and content revision. Use a bounded indexed cursor. An agent quoting a source supplies no independent corroboration. |
| [Discovery](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/knowledge_streams.clj) | Enqueue versions and advance the cursor together. An edited source supersedes its predecessor. Keep discovery independent of inference, summaries and cadence. |
| [Coverage](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/ops/knowledge_coverage.clj) | Account for every original source and changed target. Deferred input holds the batch. A digest can help find evidence but cannot replace it. |
| [Processing](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/knowledge_processing.clj) | A proposal is pending. Only adoption or a certified no-op counts as processed. Rejection records a skip. Retain the evidence. |
| [Retained sources](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/ops/retained_knowledge_sources.clj) | Recheck authorization before disclosing old evidence. An unavailable revision stays unavailable. A current URL or newer file is a different source. |

Use the [daily exercise](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/test/is/simm/ops/shipped_wiki_v6_daily_test.clj)
as the next acceptance case. Reuse Dvergr for activation, Run ownership,
forks and budgets. Simmis owns eligibility, destinations and publication.

## B · What is implemented

The managed Markdown file, page ID and logical row ID share a UUID.
A relationship has one stored direction. The desktop and wiki API use
the reference attribute's AVET index to walk back from the target.
An ordinary wiki mention, an explicitly typed relationship and a claim
about that relationship convey different information. The older page
forms still have path references. No automatic conversion is performed.

An administrator can add the optional evidence vocabulary to a Memory
with an installed managed schema. For example, in a trusted server REPL
with the current route and published revision, use the same command
through `ops/invoke!` or MCP's `simmis_install-evidence`.

```clojure
(def request (assoc route :path "Schema/managed.edn" :basis revision
                          :command (str (random-uuid))))
(ops/invoke! host actor :install-evidence request)
```

Keep existing field IDs. A name collision or incompatible schema fails
installation. No existing room is upgraded on startup.

| Role | Required values | Meaning |
|---|---|---|
| evidence | evidence/locator, evidence/revision | Identify an original message, document or dataset version. |
| claim | claim/statement, claim/status, claim/sources | A separately addressable assertion with at least one evidence reference. |
| alignment | all claim requirements and alignment/iri | A proposed link to an external resource, such as a DBpedia IRI or Wikidata entity. |

The installer creates many-valued subject references for existing root
types. For example, `claim/party` accepts a company, person or customer.
Use `claim/matter` to scope an assertion to a case. Optional `claim/as-of`
qualifies its time and `claim/supersedes` relates earlier assertions.
Statuses, IRIs and locators are text. They do not establish truth, validate
a source, grant access or trigger requests. Reviewers should check the
subject and evidence. Keep a disputed match as a claim. Never merge two
records simply because they share an external name or identifier.

**Read.** Pass a managed path to `simmis_wiki` to get named values,
typed outgoing edges and up to 100 incoming edges. Check `more-incoming?`.
For high-degree targets, query by source type, property and target UUID,
then page with `after-path` and the returned revision. MCP supports a
Geschichte revision, Datahike commit or as-of time for the initial cut.
Single-record historical backlinks use the publication transaction.
Historical tables still reconstruct the selected tree because using
temporal seek directly failed the 51-record pagination regression.

**Propose.** The in-room agent tool `simmis_wiki` accepts kind `batch`,
Memory, revision and a JSON array encoded as text. Each item contains
`path`, `kind` (create or patch) and an `edit` object. Choose UUIDs up
front. Validate all records together before writing any returned Markdown
to the mounted fork. Independent edits to the same record must be composed
before preparation. The host validates the actual submitted set again.
Review covers at most eight files in one Memory and 65,536 characters
across old and new text. A preview alone publishes nothing.

**Query.** With the evidence vocabulary installed, the same Memory rules
work in an assignment and on the host. This example assumes a separate
reference Memory with a custom vocabulary. Match both the external IRI
stored as the evidence locator and its dataset edition. Equal labels do
not establish identity. This example finds a cited source. To ask for
a proposed identity match as well, add
`(property ?claim ?fields :alignment/iri ?iri)` to the query.

```clojure
(require '[datahike.api :as d] '[simmis.memory :as mem]
         '[is.simm.memory-query :as wiki])
(let [{:keys [db fields]} (mem/open "team")
      reference (:db (mem/open "studio"))]
  (d/q '[:find ?party-id ?claim-id ?label
         :in $ $ref % ?fields
         :where
         (property ?claim ?fields :claim/party ?party)
         [?party :simmis.row/id ?party-id]
         [?claim :simmis.row/id ?claim-id]
         (claim-evidence ?claim ?fields ?source ?iri ?version)
         [$ref ?entry :ref/iri ?iri]
         [$ref ?entry :ref/version ?version]
         [$ref ?entry :ref/label ?label]]
       db reference wiki/rules fields))
```

The [graph regression](../runtime/test/is/simm/desktop/wiki_test.clj)
changes the subject of a claim and repeats this join on the historical and
current database values. The two publications share a schema. If a schema
changes, derive the field map from its own publication. Each Memory has
its own commit and opening two sources does not guarantee a simultaneous
cut. The [assignment test](../runtime/test/is/simm/desktop/model_turn_test.clj)
also joins a customer UUID across two authorized Memories through SCI.
These tests use synthetic data and require no network lookup.

## C–D · Discovery and synthesis

Open **Participants → Activity → Automations → Wiki maintenance**.
[Follow new evidence](#following-new-evidence) for normal use. For recovery
choose **Review earlier posts** if no plan exists and expand **Revisit
earlier posts** to inspect the current chat window. Load earlier messages in the chat for older evidence. Sources
may predate activation. Only the activating administrator can submit their own
room posts. Generated maintenance requests, other authors and private traffic are
excluded. The administrator can either quote one post locally or select up
to six posts (12,000 characters total) and confirm a proposal with a configured
assignment. Use Room settings to give that assignment a direct reply route.

For a rehearsal, post two fictional reports as ordinary messages. One says
the register gives March, the other says the interview gives May. Ask for
the dated letter before resolving the discrepancy. Select both messages.
The local rehearsal provider exercises the path without editing. A live
model may propose Markdown in the room project. Check the citations and
the unresolved discrepancy before adopting from Proposals.

The same operation is available to Clojure and MCP via `model-context` and
`ask-model`. Supply the activation ID from the workspace automation plan,
the current route, and space-separated message UUIDs in display order.
Use the preview's context digest to pin the request, and a stable command
UUID for retries.

```clojure
(let [request {:room "studio" :agent assignment-id :route current-route
               :activation activation-id :messages (clojure.string/join " " ids)}
      preview (call :model-context request)]
  (when-let [digest (get-in preview [:context :digest])]
    (call :ask-model (assoc request :command command-id :context-digest digest))))
```

The journal claims selected IDs at admission. The Run starts in a fresh
Dvergr workspace under the room allowance. It gets the quoted posts, the
assignment prompt and access to the native project Memory only. There is
no prior conversation, history tool, shell, eval or automation tool.
The agent can read and write files and prepare typed edits with
`simmis_wiki`. One pass should reconcile identities, update the relevant
overview and revisit linked details. The shared policy is in
[policy.md](../runtime/resident/is/simm/evals/wiki-maintenance/fixtures/docs/policy.md).

The host checks the destination, revision and up to eight nonempty Markdown
files. Newly introduced message links must cover exactly the selected set.
The Markdown parser ignores code, images and comments. Existing page IDs,
explicit block IDs and message citations must survive. A reviewer still
checks attribution, preservation of unrelated text and meaning. The room gets
a summary. The Run receipt records source IDs and the archived comparison
survives disposal of the temporary fork. Submitted posts stay reserved even
after rejection. Failure, a withheld draft or no change releases the selection
for an explicit retry. No outcome automatically rewrites published Memory.

### Following new evidence

In a non-personal room with one active contextual agent inheriting the
room model and no prior wiki plan in view, the first room model selection
offers hourly maintenance by default. Uncheck the option for direct replies
alone. The confirmation names the agent and data scope. The same command
records both choices atomically. For MCP, add `agent`, `coverage "room"`
and `monitor-basis` to `set-room-model` to request the combined grant.

In existing rooms choose **Follow room** in Room settings or Activity →
Automations. Automatic prompt excerpts are independent. Through MCP use `set-monitor` with action
`wiki`, the current basis, agent, route, `coverage "room"` and a fresh
command ID. To enroll an on-demand plan use `follow` with its activation
ID and the same explicit coverage. Omit agent and route on `wiki` for
manual review only. Older authorizations never expand automatically.

All future transcript posts qualify, including **Post only**, replies from
other participants and public agent replies. The selected provider can
receive these and project Memory. Private tool traces and the workflow's
own requests and replies are excluded from automatic evidence. The shared minute clock drives an hourly check. **Run now** requests an
early check with the existing grant, cursor and review rules. Opening the
room never triggers inference. An idle check uses no model. A scheduled
batch contains at most 48 posts and 12,000 characters from one UTC day.
Manual synthesis still accepts up to six selected posts. Busy rooms may
accumulate a backlog. An idle wake time is local and restart may check
sooner. A successful admission durably schedules the next hourly check.
The admission record stores the cursor and Run together. An automatic
proposal blocks the next batch until review. A settled run without edits
stays quiet in chat and remains visible in Activity. This is a record of
an attempt, not proof that every claim was handled correctly.

A published wiki result carries its activation ID. Its inline controls
and Activity operate on the same live plan. A stopped activation cannot
control its replacement. Only administrators see schedule controls.
Manual review has no running state or Pause action.

Pause stops new admissions. Resume starts at the latest room post, so
use manual selection for your own skipped posts. A failed or uncertain Run needs
inspection. Stop and re-enable to change the model or assignment,
then confirm Follow again. Neither the timer nor the agent can publish
into the project's main branch.

### Room journals

Automatic maintenance uses one Run for original evidence, durable subjects
and chronological summaries. A batch ends at the first UTC day boundary
or the existing post or character limit. The review includes the journal
in the same project fork as any edited subjects. For example, the adopted
Memory can contain these ordinary Markdown pages.

- `Journal/studio/2026/12/21.md` cites original messages and links edited subjects.
- `Journal/studio/2026/12.md` summarizes developments and links daily pages.
- `Journal/studio/2026.md` summarizes broader themes and links monthly pages.

After a successful Run, the host appends missing batch references to
the edited daily page and missing calendar links to edited overviews in
the disposable workspace. The archived comparison includes these exact
bytes. Batch membership does not establish attribution. The agent must
still write the summaries, link subjects and cite claims in context.

An unchanged overview that already links the child can stay untouched.
The verifier reads those paths at the fork basis. It checks actual parsed
links, prior journal targets, exact new source coverage on the day and a
link to at least one changed subject when subjects change. It withholds
incomplete proposals. A reviewer still assesses accuracy and omissions.
A no-change result creates no journal entry. Manual selections and literal
quotation remain separate operations.

Use the ordinary Memory tree, backlinks and full-text search. Open the
source link to return to the message. The Run receipt exposes the intended
paths under `:wiki-basis :journal`. Publication requires adoption. The
Memory's audience can differ from the room's, so review disclosure as well
as accuracy. Turning on automatic processing never enables auto-merge.

This first hierarchy uses calendar periods and incremental edits within
the existing eight-file, 65,536-character combined before/after review
limit. A very busy day can outgrow that bound. Hierarchical chunking within
a day, timezone settings, automatic repair of stale higher-level summaries
and navigation by digest remain open. The cursor records attempted work,
including rejected proposals. It does not certify complete coverage.

## G · Evaluation pilot

The [Dvergr bundle](../runtime/resident/is/simm/evals/wiki-maintenance)
uses invented intake and research reports. It exercises file synthesis in a
Dvergr experiment. The [Simmis integration tests](../runtime/test/is/simm/desktop/model_turn_test.clj)
separately exercise the actual room grants, fork, typed edits, review and adoption.
Use the [Simmis runner](workflow-evaluation.md#running-a-comparison)
with an explicit split. Plain Dvergr room-run does not enforce the Simmis
split manifest.

On 2026-12-21 with local Dvergr `86e6f078`, the initial four attempts
yielded one strict pass. Inspecting the files showed that mentioning an
excluded identifier, linking a derivative while discounting it and omitting
a literal label triggered failures. The revised task makes those output
requirements explicit. Its checker separates them and tests attribution
by pairing each original with its value on a separate line. Calibration
includes seven damaged submissions, including swapped sources.
Both replay cases and all four revised live attempts passed. Approximate
list-price charges were $0.0063 and $0.0049 for the two live rounds.
These are development fixtures tuned after inspection. They cannot establish
generalization, factual accuracy, legal suitability or a model ranking.
Add held-out cases and structural preservation checks from the
[earlier eval](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/examples/workflows/wiki-maintenance-named-eval-v2/checker.clj)
before expanding automatic capture.

The [paired comparison](workflow-evaluation.md) adds a third case.
A derivative reminder must leave both prior pages byte-identical. In one
fresh three-case run per model on 2026-12-21, Haiku passed all three.
Luna passed research, shortened a source UUID in intake and copied the
reminder into the overview on revisit. All three scripted replays passed.
The experiment tests replacement files. A live no-edit Run instead submits
no proposal. The benchmark does not yet measure timer delivery or adoption.

## Reviewing a proposed graph

Use `simmis_knowledge` with an authorized Memory route and `:alias` to
look up a basename or frontmatter alias using the Datahike name index.
For full text, use `:query` in place of alias, path or explicit identity.
The UI and agent use the same Scriptum search over the current publication,
including snippets and explicit block IDs. A stale search fails instead of
reading later text. For graph reads select one of alias, path or identity. A lookup is exact
and case sensitive. It returns at most 20 candidates and a `:more?` flag.
A provisional path never substitutes for a stable identity.

During maintenance, `simmis_memory_knowledge` and `simmis_wiki` are scoped
to the project at the Run's basis. Read candidate details and backlinks,
follow relevant overviews and return to linked details to resolve gaps.
Treat any unresolved identity as a question. The model decides which
pages merit an edit. The host does not certify semantic correctness.

For each new maintenance proposal, **Wiki links and evidence** in the
review shows the selected sources cited on each changed page. Open a
source to revisit the conversation. The host compares wiki destinations
before and after projecting all edits together. Each page shows up to 32
changed bindings and ten other referring pages. Related pages may refer to
the base or proposed version. Inspect the file diff for ordinary Markdown
URLs, repeated occurrences and typed properties. Unresolved links are
review warnings. This frozen comparison does not follow later edits to main.

## Local reference experiment

The [reference example](../runtime/examples/is/simm/reference_memory.clj)
accepts a curated vector of up to 100 records of the form
`{:iri "https://dbpedia.org/resource/Synthetic_One" :labels ["Example"]}`.
Use `install!` on a fresh, isolated reference Memory, then `lookup` with
its returned cut and a label. It writes one publication of Markdown
pages, each with a stable ID derived from the IRI. It performs no HTTP
requests. Only a restricted subset of resource names is supported.
The synthetic test keeps equal labels distinct and leaves the project
untouched. No external data is included with the demo.

A later reviewed alignment can reference this IRI and the exact
reference revision through the evidence vocabulary. A separate grant
will be needed to expose a reference Memory to a maintenance Run. The
current experiment gives it no such access.

## Experiment boundary for graph discovery

Ordinary [assignment queries](room-agents.md#querying-published-memories-from-an-assignment)
now accept multiple authorized Memories. Scheduled maintenance still runs on
the project alone, without general SCI evaluation. Giving it the ordinary
assignment prompt would advertise a capability it cannot use.

Each batch carries bounded, untrusted hints assembled before inference.
Explicit wiki links use normal resolution. Exact name, alias and H1 matches
use Datahike indexes. H1 matches never change link resolution. At most 96
phrase lookups plus 12 explicit targets feed six matches and four backlink
groups within 1,800 printed characters. For other names the agent can ask
for full text on demand. A negative result does not prove absence.
Only adopted facts inform later batches. This is a single reconciliation
pass with human review. A rejected suggestion is not a negative fact.

Use the [retrieval probes](workflow-evaluation.md#retrieval-probes) to
measure discovery independently of how the model edits a page. A model
comparison still needs the same evidence, scoped tools, revision and budget.

## Next checkpoints

1. **Discovery** — preview the eligible source set and the destination
   audience together. Keep automatic backfill and other authors out of
   scope without independent consent.
2. **Maintenance** — test how well the model traverses linked pages
   on larger graphs. Measure false merges, unsupported claims and missed
   updates before adding more inference passes.
3. **Review** — surface disputed claims and typed relationships across
   files in addition to the existing per-file comparison. Keep destructive
   identity merges separate.
4. **Recurrence** — export the entire deployed program and tool contract
   as a versioned candidate for the experiment runner.
5. **References** — evaluate a real, curated local extract. Keep legal
   reference data and private matter evidence separately authorized.
