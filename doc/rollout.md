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
