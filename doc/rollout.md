# Simmis rollout and acceptance agenda

[System contract](simmis-spec.md) · [Component map](simmis-map.md) · [Desktop inventory](desktop-migration.md)

Deliver one working decision from source to evidence before generalizing.
The same operation must work without the desktop. A person can always see
what was proposed, by whom, against which revision, at what cost and with
what result. Use fictional data until the deployment gates below pass.

## Delivery order

| Phase | Deliverable and exit test |
|---|---|
| A · Scope | Identify one owner per responsibility, source of authority and evidence for each application. Recheck this map before retiring code. |
| B · Runtime | One host operation catalog for desktop and MCP. Check subject, target, delegation, basis and retry identity. Lose an approval reply and recover its receipt from the other interface. |
| C · Collaboration | Two people share a room, conversation, Memory and task. Show activity across rooms. Withdraw a pinned view mid-read and reconnect. Run S7 against live sessions. |
| D · Intake | A fictional Canadian immigration enquiry arrives twice. Open the source, review missing information, edit and approve a draft exactly once. Show status and history. No real advice or delivery. |
| E · Marketing | Compare campaign budgets under a capacity constraint. Show assumptions, uncertainty, a baseline and evidence. Propose a plan separately from buying media. |
| F · Research | Reproduce a comparison from pinned data, code, model, grader and seed. Fork a candidate, inspect costs and keep a rejection. Adoption requires current permission. |
| G · Deployment | Integrate one approved identity provider and one scoped source. Exercise two installations, loss of access, restore, retention and operator intervention before enabling outbound effects. |

The earlier **B1–B6** in the component map are verification IDs across
these phases. S7 remains the joint release gate. Keep the existing desktop
available until its acceptance cases pass. Run independent reviews at the
authorization boundary and before enabling a real source or effect.

## Replacement work inside the rollout phases

At each substantial replacement checkpoint, use the [reference review](reference-review.md)
to trace the original behavior through its callers and tests. Review independent
slices in parallel where useful. Record differences before retiring an old path.
A matching view name alone cannot close an acceptance case.

1. **Domain model.** The [attachment model](simmis-spec.md#executable-attachment-model) tests
   selection and revalidation in isolation. Connect durable grants to the
   [independent entry points](simmis-spec.md#independent-use-and-composition).
   Exercise two rooms with distinct defaults and one shared reference.
   Share a default, change it during an edit and revoke one attachment.
   Confirm the other room still works. Check Clojure, MCP and UI parity.
2. **Storage.** The [browser probe](browser-replica.md) opens immutable snapshots and
   reads Geschichte content. Verify delayed transport and withdrawal before enabling a cache.
3. **Desktop.** Give Teams and Memories independent trees, restore the
   Accounting destination with real book data, and split the root projection
   into scoped Spindel signals. Test that typing does not re-evaluate an
   unrelated document, transcript or book. Preserve draft ownership and tabs.
4. **Collaboration and Memory.** Restore group conversation, agent runs,
   document editing, source history, links and proposals against those scopes.
5. **Accounting and applications.** Verify book drilldown, historical reporting
   and settlement. Reuse those operations in intake and marketing. Recover
   calls and screen sharing under the media lifetime contracts in S6.

## Staging inside one customer

1. **Observe** a permitted subset. Reconcile source versions, deletes and
   permissions. Make freshness and missing coverage visible.
2. **Assist** with private drafts, bounded assessments and comparisons.
   Imported text and model output convey no authority.
3. **Coordinate** assigned work and decisions. The client keeps its existing
   directory, document library and case management system.
4. **Operate** specific approved effects. Recheck access at dispatch and
   reconcile unknown outcomes with the destination before any retry.
5. **Optimize** using retained observations, test branches, held-out
   scenarios and a separate decision to install a change.

Start each stage with one team. Rollback disables new admissions, reconciles
in-flight work and preserves receipts. It cannot undo disclosures or sent mail.
Each organization selects its own stages per resource and action.

## Integration decisions

Keep local ReBAC checks in Datahike behind the existing party/action/resource
contract. Model direct and group relations explicitly, as in
[OpenFGA groups](https://openfga.dev/docs/modeling/user-groups). Borrow the
[Zanzibar](https://research.google/pubs/zanzibar-googles-consistent-global-authorization-system/)
and [SpiceDB consistency](https://authzed.com/docs/spicedb/concepts/consistency)
lesson that a permission check must be fresh enough for the content being
served. Keep the policy revision with every decision. A local revision alone
cannot attest to an upstream permission change. A separate policy service
would need an explicit freshness and failure protocol at each effect boundary.

Bind a directory identity by issuer, tenant and stable subject. Map membership
independently of login. [Entra SCIM provisioning](https://learn.microsoft.com/en-us/entra/identity/app-provisioning/use-scim-to-provision-users-and-groups)
is periodic. Specify a freshness limit, local emergency withdrawal and
reauthorization for sensitive actions. For SharePoint evaluate
[selected scopes](https://learn.microsoft.com/en-us/graph/permissions-selected-overview)
against [delta and permission tracking](https://learn.microsoft.com/en-us/graph/api/driveitem-delta).
Do not assume a selected read grant exposes complete effective ACLs. Restrict
the pilot to a dedicated approved partition or resolve access at the source.
Keep marketing experiments on synthetic aggregate data. Actual outreach needs
its own consent, suppression and dispatch controls.

## Explicitly deferred

Broad enterprise rollout, arbitrary bidirectional merges, a visual process
designer, public peer discovery and unrestricted programmable views. Revisit
Ansatz when a concrete cross-source freshness or delegation invariant can be
expressed and checked against a trace from the implementation.

## Local checkpoint on the collaborative branch

Use the [desktop and MCP rehearsal](desktop-port.md) to inspect this checkpoint.
The original desktop stays available. This branch uses a separate team profile.

| Phase | Evidence in this build | Still open |
|---|---|---|
| A | Ownership inventory, staged adoption and source authority contracts | Revalidate the map at every replacement |
| B | One operation catalog, server-bound identities, authorization on admission and response handoff, intake replay from MCP, ambiguous membership commit fencing | Delegated agent identity, resource-scoped ReBAC and installation changes |
| C | Two isolated stores, a two-person room and private studio, independent pane drafts, chat, open work, pinned withdrawal and fresh login | Per-room membership changes, assignment, full Memory, bounded interests, cross-room activity and S7 |
| D | Pinned fictional email, stable source identity, metered assessment, corrections and review history | Real mail ingestion, document access, editable outgoing drafts and delivery reconciliation |
| E | Compare recorded warehouse scenarios, inspect uncertainty and save plans without spending | Fresh model runs and a customer-approved dataset |
| F | Pinned report digest, parent IDs, retained evidence and rejection across restart | Re-executing the model, whole-room branches, nested inference, grader and installation review |
| G | Isolated profiles, local shutdown and restart tests | Approved directory and scoped source, two-site exercise and operational controls |

**Two-room checkpoint.** The colleague sees the team. The reviewer also
sees a private studio. Copies of a document share one room observation.
Private writes invalidate only the reviewer’s stream. The [browser read
probe](browser-replica.md) measures the remaining storage decision separately.

**Next checkpoint** is dynamic room membership within a live team session.
Delegate only proposal rights to an agent. Verify identical
visibility from MCP, pinned tabs, search and the global inbox. Revoke during a
read, restore membership, then replay the old request. Require fresh admission
and retain the original receipt. Compare the trace to S2–S4 before expanding
the connector surface. Use the same test for a second installation later.

**Limits of the current projection.** Intake uses a delta cursor. The team
journal position only orders team decisions and proposals. Chat is a tail of
up to 50 messages. Balance is a separate current read. The host sends these
together on invalidation without promising a shared atomic cut. The visible panes determine
which room snapshots to include. Only Campaigns requests the study fixture.
Enquiry updates still accompany every subscription. The history, proposals and
saved studies still assume a small fixture. Add bounded, separately versioned
interests before pointing this surface at a large or partially shared store.
