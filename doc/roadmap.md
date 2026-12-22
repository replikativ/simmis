# Simmis roadmap

**Active phase 1 · Release and architectural consolidation.** The next decision is whether the resident desktop can replace the alpha for fictional development work. Customer deployment has separate [rollout gates](rollout.md). Keep this page as the ordered backlog. The [system specification](simmis-spec.md) owns behavior, the [component map](simmis-map.md) owns boundaries and the [reference review](reference-review.md) records parity decisions.

Advance in order. At each checkpoint record the scenario, commands, observed result, unresolved risks and next decision in the relevant evidence document. Update the active phase here only when its exit test passes. Carry deferred work forward explicitly. Address performance or upstream defects when a scenario exposes them.

## 1. Release and architectural consolidation

- [x] Start from the verified alpha tree at `522c1faf`. Retire the old application and keep its source reachable for comparison. Recheck the 44 legacy view names with `python3 scripts/review-reference.py`. This checks the inventory only.
- [x] Resolve Dvergr and its coding benchmarks from release 0.2.425. Rebuild the offline starter from sandbox commit `54a45e0` and check the manifest.
- [ ] Pass the [release and browser checks](room-contracts.md) from a clean checkout, including host restart. Check the final revision in CI.
- [ ] Complete the [S7 exercise](simmis-spec.md#s7-reference-scenario) on one case across the desktop and MCP. Keep proof of one publication, decision and charge, withdrawal during reload, rejection of delayed packets after regrant, and an isolated rejected experiment with retained ancestry.
- [ ] Review ownership and remaining gaps against the alpha. Document intentional omissions, including media and external integrations. Before cutover verify that [archive/alpha](https://github.com/replikativ/simmis/tree/archive/alpha) still matches the old main tip. Publish the verified release tree as a single root commit with a lease against that tip. Close the comparison PR with the root ID.

### First review findings

* [Operations](../runtime/resident/is/simm/desktop/operations.clj) is the shared admission point for [MCP](../runtime/resident/is/simm/desktop/mcp.clj) and the desktop. It also assembles agent workspaces, reviews and projections. Keep one operation catalog. Extract domain functions behind it only with equivalent authorization and replay tests.
* [Session recovery](../desktop/src/is/simm/desktop/session.cljc) distinguishes draft adoption, proposal decisions and ordinary commands. Verify each receipt through the other client. Preserve those distinct decisions when simplifying the UI.
* [Composite review](../runtime/test/is/simm/desktop/model_turn_test.clj) can adopt one Memory and reject another in one Run. Expose the independent decisions and heads. Do not imply an atomic organization-wide merge.
* [Directory replicas](browser-replica.md) are opt-in. Exercise ordinary projections and replicas separately. The [book demo](temporal-navigation.md#accounting-recovery) resets on startup. Keep its ledger separate from agent resource settlement.

## 2. Reproducible company scenarios

Start with [Juniper House](shop-experiment.md). Use a disposable profile, fictional people, rooms, supplier and stock records, dated sales evidence, a campaign question and a fixed clock. Seed through ordinary authorized commands. Record stable input IDs, model fixtures, starting revisions and expected outcomes. Reuse [experiment replay](experiment-replay.md) for recorded evidence. Do not replay live effects.

**Exit** — create two independent profiles, repeat setup without duplicates, advance time, restart one and compare observable results through UI and MCP. Keep accepted and rejected branches inspectable. Add immigration, research and software-team scenarios against the same mechanism.

## 3. Collaboration, permissions and harness

Exercise independent teams, invitations, private assistants, shared Memories, suspended calls, replicas and reconnects under [relationship changes](relationship-access.md). Include active Run trees, streaming, approvals, cancellation, recovery and per-user unread state. Review proposal conflicts and revisions, previews, keyboard navigation, scrolling and incremental rendering. Track uploads, screen sharing and Jitsi separately.

Carry forward two requirements from the alpha review.

* [Model transitions (#8)](https://github.com/replikativ/simmis/issues/8). Show configured, active and pending routes separately. Dvergr must finish the entire tool-using turn on the original provider, model and adapter. Test next-turn activation, restart, incompatible contexts, failed transitions and cost attribution. Today a busy room refuses model changes.
* [Room loading (#10)](https://github.com/replikativ/simmis/issues/10). Test unavailable projections and incompatible schemas in supported profiles. Show a diagnosable error and retry instead of an indefinite loading state. The retired alpha store has no migration path.

**Exit** — two users and an agent complete the same case. Withdraw one path during work, retain the other and verify the same authority, evidence and settlement across clients.

## 4. Long-term Memory and workflow evaluations

Extend [wiki maintenance](wiki-graph.md) and [reviewed summaries](temporal-navigation.md#reviewed-recursive-summaries). Extract entities, link sources, build aggregate pages and reconcile details against them. Test corrections, disambiguation, stale summaries, disputes and missing days. Use reviewed external identifiers where useful.

**Exit** — compare two policies on pinned [development and held-out cases](workflow-evaluation.md). Report citation validity, factual retention, link preservation, edit volume and cost by case. Keep failures accessible and navigation free of model calls.

## 5. Self-programmable applications and interfaces

Use [semantic interfaces](semantic-interfaces.md) to build from Markdown records and typed properties to forms, saved views, chat cards and reviewed SCI/Spindel components. Provide a trusted fallback. Separate public sites and form submissions from private room data.

**Exit** — an agent proposes a CRM extension. A human inspects, installs and rolls it back. The same operations work headlessly and a custom renderer cannot grant authority.

## 6. General simulations and self-improvement

Generalize Juniper experiments to other workflows. Pin datasets, graders, seeds, code and model routes. Dvergr owns execution, delegation, costs and attempt evidence. Foerster owns inference. Simmis owns organizational context, visible comparisons and adoption. Retain nested alternatives and evaluate calibration on later observations. Preserve trajectories for future Raster training.

**Exit** — an agent revises a simulator and a workflow, compares each with a baseline on unseen evidence and explains regressions. Only explicit adoption changes live behavior.

## 7. Business infrastructure and first integrations

Add durable Kontor books with authorized, balanced, replayable postings and historical corrections. Separate appointments from scheduler wakeups. Cover time zones, recurrence and Google Calendar reconciliation. Distinguish actionable Inbox notifications from Feed discovery. Start with one identity provider and one read-only source such as Briefkasten mail or a scoped document mirror.

Recover [wallet presentation (#192)](https://github.com/replikativ/simmis/pull/192) when exposing resource books. Preserve signed amounts down to one microdollar, show whole model-call counts and offer the full account path behind a short label. Distinguish an empty book from unavailable data. Keep business postings and agent funding separate.

**Exit** — demonstrate duplicate delivery, correction, withdrawal, restore and an ambiguous outbound result without a second posting or send.

## 8. Customer deployments and federation

Package immigration intake and case knowledge, marketing and operations, and research environments as optional applications. Follow the [customer stages](rollout.md#staging-inside-one-customer). Test Git and Obsidian interoperability, cross-organization rooms and Memory sharing through authenticated transports before enabling remote writes. Keep additional chat bridges and federated recommendations optional.

**Exit** — two installations reconcile permitted data and revocations, recover from disconnect and demonstrate rollback. Obtain customer-specific approval before handling real data or enabling external effects.

## Scale checks throughout

Measure cold and warm reads, updates, rebuilds, storage and browser responsiveness against growing histories. Include [100,000 pages and millions of blocks](memory-identity.md#subsequent-work-for-discussion), Scriptum search, bounded interests, IndexedDB caching and remote query execution before making scale claims. Keep a readable small scenario for every stress test.
