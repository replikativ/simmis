# Room settings and relationship-based access

Design proposal for [S2](simmis-spec.md#s2-authority-and-effects), following
[project names and settings](navigation.md#project-names-and-settings-d55).
The desktop implements the [local subset](#local-implementation) below.
The remaining sections describe the target contract and its acceptance tests.

## Local implementation

One local installation has one organization and a fixed roster of accounts.
The shared team participates in **Team room**. Enrollment supplies an initial
direct room path for each configured demo account. Other rooms still use
private ownership. New independent teams, invitations, role editors and
sharing private rooms are future work. Provisioning real accounts must
require explicit paths instead of using this fixture's initial grants.

* Each settings tab has a separate scope. The account button opens personal
  preferences. The sidebar footer opens organization membership or system
  policy when authorized. A room's header opens assignments, model choices,
  direct access and attachment management. Room context shows status.
  Memory settings show reachable rooms and lead back to the appropriate
  room for attachment changes. Only an authorized project or standalone
  path offers renaming.
* The local owner can use `simmis_link-memory` with command UUID, directory
  basis, destination room, Memory and mode (`attach`, `permission`, `default`
  or `detach`). The server checks management of the destination and ownership
  or administration of the source. Personal projects are excluded. Grant
  `read` (default), `propose` or `write` on main. A new grant generation
  invalidates the old path. Changing the navigation default preserves it.
  Membership in the destination opens only the mounted files and history.
  The source conversation and room administration require separate authority.
* `simmis_propose-file` takes a command UUID, room, Memory, generation,
  path, file basis and replacement text. Members may submit ordinary
  Markdown edits on a path allowing proposals. The server records a fork
  for owner review and checks the original grant again at decision time.
  Agent edits always go through review, even on Write paths.
* Directory flags `manage-room?`, `manage-links?` and Memory `rename?` guide
  navigation. Each refresh reconciles restored tabs and pins against current
  authority. Commands still require independent server admission and basis checks.
* [Access](../runtime/resident/is/simm/desktop/access.clj) evaluates organization
  status and direct or team access. Membership changes are durable journal
  events. The same fenced Datahike transaction projects each edited edge as
  `:simmis.edge/id`, subject, relation, active flag, revision and grantor.
  The journal supplies history and reconstructs the in-memory decisions.
  The edge index alone excludes untouched fixture defaults.
* [Operations](../runtime/resident/is/simm/desktop/operations.clj) admission
  precedes command execution for desktop, scoped Clojure and MCP. Read
  `simmis_rooms` to obtain the authorized settings projection. The owner
  receives `settings.memberships`. `simmis_membership` takes a command UUID,
  subject, relation (`direct`, `team` or `organization`), enabled flag and
  the row's basis. The subject is the target of the edit. The actor comes
  from the authenticated session. The local owner cannot be removed.
* Only the host's explicit operator may call `simmis_grant-policy` with a
  command UUID, frozen flag and the basis from `settings.system.grant-policy`.
  A pause affects membership additions and account restorations. Existing
  grants, withdrawals, Memory mounts, model and budget rules are unchanged.
  Policy changes use the same serialized admission as membership.
* The [local server](../desktop/src/is/simm/desktop/server.clj) checks the
  account epoch at login and delivery. Room changes invalidate projections
  and remove lost paths while preserving the account session. The client
  keeps drafts for an unchanged private room, cancels outstanding requests
  and obtains a fresh snapshot. Organization suspension ends the session.
* Run `./scripts/room-contracts.sh resident resident-browser`. From
  `runtime/`, run `clojure -M:test:distributed-test` with the sibling
  Spindel Distributed checkout. The latter uses two in-process middleware
  endpoints with a fixture principal. It exercises suspension and withdrawal
  on a single workspace read. It does not enable a network service or test
  JWT authentication, remote mutations or replication.

### Current enforcement map

| Surface | Decision point | Boundary still to cover |
|---|---|---|
| Local session | Account epoch at login and response, separate membership revision at observation | Bind an external identity provider and tenant before accepting non-local sessions |
| HTTP commands, MCP, Clojure | Operation action, resolved room or directory owner, domain checks before the journal or effect | Fine-grained grants for additional managers and accountable service principals |
| HTTP observation | Rebuild authorized room set and resolve each requested view. Recheck the directory and membership revision after encoding | Apply the same checks at each remote stream or blob delivery |
| Memory and history | Exact attachment, branch, generation and current action via Memory admission | Test revocation against tiered client caches and historical exports |
| Agent tools and publication | Initiator and assignment access, fork and proposal checks, Dvergr effect and wallet admission | Revoke while a model call is running and with a proposal awaiting review |
| Spindel Distributed | In-process receiver checks a fixed world, principal, endpoint and action. The resumed operation compares the captured membership revision under the host lock | Bind verified peer sessions and control outbound delivery before any production endpoint |

The [catalog tests](../runtime/test/is/simm/desktop/access_test.clj) cover
the policy vocabulary, discovery, unknown subjects and operation refusal.
The [membership tests](../runtime/test/is/simm/desktop/intake_test.clj)
cover actual writes, replay, concurrent authority changes through stale
revisions and recovery. The [browser exercise](../desktop/test/browser.cjs)
uses separate accounts. A lost final room path closes both the pinned
Memory and its conversation. A retained personal draft survives regrant.

## Start with the action a person means

A reviewer removes Alex from the Intake room. Alex also belongs to the
Intake team, which participates in that room. Removing the direct membership
leaves the team path intact. Show **Still has access via Intake team** before
confirmation. Never silently remove Alex from the team. If this was the last
path, close Intake and its dependent views for Alex while leaving My assistants
and other authorized rooms open. Suspending Alex in the organization is a
separate, explicitly named action in organization settings.

| Entry | What opens | What changes here |
|---|---|---|
| Room header | Small labeled icons for participants, project or default Memory, proposals when present, and settings | Navigation only. Keep the destination in the tooltip and accessible name. Offer calls, workflows and apps only when installed and admitted. |
| Participants | Live people, agents and activity in context | Inspect a participant or jump to the relevant settings row |
| Room gear | A room-specific settings tab, scoped to the stable room ID | People and teams, agent assignments, Memory mounts, budget and model policy. Keep personal room notifications separate. |
| Memory settings | Sharing and branches for one Memory | Inspect rooms and ceilings, grant a branch to a room or withdraw that grant |
| Account settings | Personal preferences | Visible only to the account holder |
| Organization settings | Organization membership and team management | Organization administrator |
| System settings | Installation policy | Explicit system operator |

Use one access list for rooms and Memories. Each row shows the subject, effective
actions and a short origin such as **Direct**, **Via Intake team** or **Via
Research studio · main**. Expand to see allowed explanations and permitted
edits. A participant can inspect their own access. Inspecting another person's
access requires a separate right. Suppress inaccessible names and paths.
If the editor cannot inspect all paths, report only the change to the selected
relationship and avoid claiming that all access ends. Do not send a hidden
graph to the browser. Keep the neutral palette and reserve blue for selection.

## What to carry forward

The old [header](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/columns.cljc) opened
[room settings](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/room_settings.cljc)
separately. Its [authority model](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/authority.md) distinguishes fork writes,
conversation authorship, grants and irreversible effects. The
[receiver](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/runtimes/web.clj) installed
[authorize-remote](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/model/access.clj) before remote handlers
and checked subscriptions and publications separately. Retain the shared
decision and the resource checks inside handlers. Avoid a second list mapping
RPC names to policies independently of the operation definitions.

Today [HTTP](../desktop/src/is/simm/desktop/server.clj) binds a session to an
actor. Commands and [MCP](../runtime/resident/is/simm/desktop/mcp.clj)
converge on [invoke!](../runtime/resident/is/simm/desktop/operations.clj).
The team-wide enabled flag and generation gate login and every non-owner
session. The access command takes no subject. The owner is also the directory
manager in this profile. Tool discovery is captured when MCP starts. None
of these shortcuts should define multi-user room policy. The existing
[Memory path checks](../runtime/src/is/simm/memory.clj) and
[agent discovery](../runtime/resident/is/simm/desktop/discovery.clj) remain
the boundaries for exact mounts and delegated reads.

## Datahike relationships

Use the organization's authoritative control database outside room forks.
Keep the source relationships and decision history there. Derive effective
actions at a database basis. Avoid duplicating an ACL into every room, agent
workspace or file. Start with explicit paths and indexed lookups.

| Relationship | Meaning |
|---|---|
| Organization → principal | Active membership and separately granted administrative functions |
| Team → principal | Team membership, with its own generation |
| Room → principal or team | Participation with named actions, independent of the navigation parent |
| Room → agent assignment | Room-specific identity, responsible principal, template and permitted actions |
| Memory branch → room | Owner-authorized ceiling on the exact mount and generation |
| Memory branch → principal | Optional direct access, which does not enroll the principal in any room |

Give each mutable relationship an ID, organization, revision and grantor.
A removal followed by regrant creates a fresh identity. Keep owner transfer
atomic and protect the last owner. A role is a named set of actions. Changing
an organization-wide role definition must invalidate decisions derived from it.
Begin with one level of teams. Defer nested groups and cross-organization trust.

For example, this proposed Datalog query finds an access explanation for
a team path. Inputs are server-resolved entity IDs. The evaluator must also
check active organization membership and the target action.

```clojure
[:find ?team ?membership ?participation
 :in $ ?org ?person ?room
 :where
 [?membership :edge/org ?org]
 [?membership :edge/kind :team/member]
 [?membership :edge/subject ?person]
 [?membership :edge/target ?team]
 [?membership :edge/active? true]
 [?participation :edge/org ?org]
 [?participation :edge/kind :room/participant]
 [?participation :edge/subject ?team]
 [?participation :edge/target ?room]
 [?participation :edge/active? true]]
```

A request needs one complete path for its action. Never combine the right
to propose in room A with a read-only attachment in room B. Within a path
intersect the current membership, role, mount ceiling, policy and delegation.
An explicit room route stays on that route. A direct Memory grant does not
silently rescue a denied agent path. A second valid path can support a new
request after reauthorization. A revoked receipt or draft cannot follow it.

System administrators set installation ceilings for enabled integrations,
allowed providers, trusted templates, external sharing and execution modes.
Organization administrators can narrow these and manage membership. Room
managers choose defaults within policy. Personal preferences apply last.
A default selects among allowed options. A cap restricts choices. Neither
creates an entitlement, grants content access or transfers money. Policy
edits require a distinct action, impact preview, version check and audit
receipt. Recheck running work at the next effect. Keep actual credentials
on the host and expose only authorized references.

## One operation contract

1. Authenticate at the receiver. Capture the verified actor, organization,
   session and generation before asynchronous work. An argument can identify
   the subject being edited. It cannot replace the caller.
2. Extend the existing operation catalog with target resolution, action,
   input schema and effect kind. Derive discovery, transport admission and
   UI actions from it. Fail closed on missing definitions, malformed targets
   and resolver failures. Keep a single domain implementation.
3. For Spindel Distributed, install the receiver's authorize hook before
   invoking a remote handler. Resolve the registered endpoint to a fixed
   operation or a validated operation envelope. Bind the permitted world,
   operation kind and session on the server. HTTP, MCP, scoped Clojure,
   delegated SCI and remote spins must reach the same domain decision.
   Refresh discovery when rights change and check calls independently.
4. Authorize against current relations. Resolve both ends of a grant.
   Attaching requires room management and Memory sharing authority, or
   a matching offer from its owner accepted by the room. Either side may
   withdraw its own participation. Keep project replacement separate.
5. Preview and apply the same edge change through the same evaluator.
   Recompute at commit using the expected edge revision and policy basis.
   Refuse stale changes. Record actor, subject, action, resource, old and
   new relationship, basis and command ID. Recheck access on receipt reads.
6. Revalidate at publication, each irreversible effect and each outbound
   delivery. Scope invalidation to affected paths, subscriptions, search,
   previews, replicas, drafts and pinned tabs. An organization suspension
   invalidates that organization's sessions. Regrant cannot revive old
   cursors. Follow S2 for already emitted data and in-flight effects.

For agents, retain the assignment, initiator and exact mount in the decision.
Agent edits stay in forks. Proposal authorship confers no merge authority.
Recheck the reviewer, target and proposal basis at adoption. Dvergr retains
wallet, execution and settlement ownership. A simulation can model different
relations internally without changing the host's real grants.

## Implementation gates before Git synchronization

1. Inventory every catalog entry, subscription, asset and background effect.
   Run the existing two-account fixture through the common evaluator. Require
   coverage for every registered operation and refusal for unknown ones.
2. Introduce named organization, team and room relationships. Replace the
   global toggle with explicit organization suspension and room membership
   operations. Test three users, two rooms, two paths, a private assistant
   and a shared Memory. Verify that an operator cannot read private content.
3. Ship the room gear, access list, previews and settings policy controls
   with the same observations and commands exposed through MCP and Clojure.
   Test keyboard navigation, stale previews, replay and partial explanations.
4. Exercise the same allowed and denied cases over authenticated remote spins,
   including a suspended continuation, restored connection, historical read,
   active replica, grant replacement and in-flight agent proposal. Revoke
   during each and verify no later delivery uses the old grant.
5. Introduce Git fetch, review, adoption and push as separate actions.
   Authorizing a merge never implicitly authorizes a remote push.
