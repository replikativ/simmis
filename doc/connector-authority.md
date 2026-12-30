# One room for an external assistant, one decision for an external action

**Partial implementation.** The [limited relay](mcp.md#read-one-memory) supports one
read-only path at the current head. Grants last for one server lifetime at most.
A [paired local reviewer](mcp.md#pair-a-local-reviewer) can guard issuance
and rehearse a private mail review. Remote human confirmation, proposal access
and durable client auditing remain design requirements. The [specification](spec.md) governs the running system. The numbered
requirements here are proposed extensions. The first deliverable lets an MCP client work in
one selected room. No Google account, organization service or relationship library is required.
The [source integration study](connected-sources.md) covers Dvergr, Google and Briefkasten.
The [EACL evaluation](eacl-evaluation.md) covers a possible later change to relationship checks.

**Example.** Jo connects Hermes to *Engineering*, selects the *Importer* Memory and allows
proposals until Friday. Hermes sees the published files in that Memory and can submit a
supported edit for review. It cannot see Jo's other rooms, decide the edit, spend Jo's model
credit or use Jo's GitHub account. Jo can stop access in one place. A later request to publish
a commit to GitHub gets its own decision.

## What exists

* [Rights R1–R10](spec.md#rights) govern people, paths, agents and personal GitHub reads.
  [D1–D3 and D9](spec.md#decisions) cover proposals, review and required checks. C4, D4–D8
  and following another room's rules are still planned.
* [The local bridge](../scripts/desktop-mcp.py) logs in as a person. The [MCP adapter](../runtime/resident/is/simm/desktop/mcp.clj)
  discovers tools for that account and registers handlers from the catalog. **Today this is
  full account access.** Do not give this bridge or the account file to a limited client.
* [Dvergr's temporary principals](https://github.com/replikativ/dvergr/blob/v0.2.451/doc/mcp.md#who-is-calling-principals-authentication-authorization)
  illustrate room and tool restrictions. A client working between Runs needs a Simmis grant
  with its own lifetime. [Dvergr's room program design](https://github.com/replikativ/dvergr/blob/v0.2.451/doc/room-programs.md)
  distinguishes an occurrence from its attempts. Simmis owns business decisions and receipts.

## First delivery — an assistant calls Simmis

**A person chooses** a client name, one room, the Memories to include, *Read* or *Propose*,
and an end time. Default to read with only the selected Memories. Show that Memory access
can disclose file contents and history to the assistant and its provider, and that proposals
can trigger project checks. Show who granted access, when it expires, last use and **Disconnect**.
Keep this optional. A room without clients needs no configuration.

**Client 1.** Issue a separate revocable credential usable only for the delegated MCP service.
The host records the issuing person, client identity, grant ID and revision, expiry, room and
membership revision, selected Memory paths with generations and rights, and allowed operations.
Only the person can create it within their current rights and applicable export restrictions.
Attribute each call and proposal to both client and person. Display names grant nothing.
Require direct confirmation by the person for issuance and any decision requiring a human.
Bind that confirmation to the exact request using a separate trusted interaction unavailable
to account automation. Today's browser and full-account MCP share login credentials. A
session, endpoint name or caller assertion alone cannot prove human participation.

**Local implementation.** On a trusted Linux desktop the operator pairs one
person with a Unix socket in a private directory. Both peers verify the local
OS user. This assumes the desktop user is trusted and isolated from account
automation. Neither a shared OS login nor a headless multi-user host provides
that separation. Other Simmis accounts retain account-only issuance.

The writer prepares the request under the desktop lock and sends only its
display fields, person, deadline and a fresh request ID to the reviewer.
The lock is free during the wait. Only the response on that connection can
complete the pending call. The reference shown by the grant CLI helps match
the two terminals. It conveys no authority. At most one decision per person
can be pending. The writer rechecks the initiating session, rebuilds the
request and checks the deadline before applying it once. A timeout, refusal
or mismatch leaves no approval to retry. There is no HTTP confirmation route
or persistent request queue. Losing the client connection after issuance
can lose the reply. Use the grant list to check and revoke before retrying.

One credential identifies one client installation. Start with a dedicated profile controlled
by a single trusted requester. Anyone who can direct this profile may see the data or make
proposals. A shared gateway must isolate users and present independently authenticated grants
per requester before we support it. A forwarded username or profile header is insufficient.

Start with the local stdio relay using a dedicated credential. No account login, implicit
admin, fallback, browser session, ordinary command endpoint or Git authentication for that
credential. Label the existing full-account path explicitly. A client with
independent access to the owner's files can still act through those files. For isolation,
run it under a separate OS identity or on another machine without that access. For later
HTTP use, validate [MCP authorization](https://modelcontextprotocol.io/specification/latest/basic/authorization)
at the intended service and bind each session to its authenticated client and grant.

**Client 2.** Expose only the following projections of the Clojure operations (P1).
All other operations, unreviewed parameters and new catalog entries start closed.

| Choice | Permitted surface | Limits |
|---|---|---|
| Read | `rooms`, `files` | Selected room and paths, published tree and visible files at published revisions. Enforce R8 across history. |
| Propose | Read plus `propose-file` and status of this grant's own commands | Pin room, Memory, generation, command and basis. Start with edits to existing ordinary Markdown pages in non-personal rooms. |
| Excluded from both | Account and room management | No token issuance, links or grants, decisions, direct writes, connectors, posting, REPL, Runs, machines or spending controls. |

Use positive field lists for arguments and results. Return the selected directory and minimal
file data, omitting other rooms, owners' controls, hidden listings, action offers, other proposals,
traces, unrelated receipts and search or link expansions. Apply the same rule to errors,
resources, pagination, subscriptions and cached responses. A file can itself name other
resources. Its links grant nothing. A selected Memory is a disclosure boundary, a filtered
view inside it is only a presentation choice.

**Client 3.** Enforce scope at discovery, [operation dispatch](../runtime/resident/is/simm/desktop/operations.clj),
publication and delivery. Authenticate independently of caller-supplied actor or room fields.
Require the exact attachment path. Never fall back to ownership, an alternate room, or a
new default. A stronger right elsewhere, a newly attached Memory or a later promotion cannot
expand the grant. Require the current grant and matching versions at each boundary. Disconnect,
expiry, suspension, transfer or withdrawal closes affected access, including queued work and
live sessions. Rejoining or reattaching never revives an old grant. Refresh requires a new decision.

**Client 4.** Before [draft creation](../runtime/resident/is/simm/desktop/draft.clj), durably
map each (grant ID, external command ID) to a unique host command ID and bind the canonical
request digest. A changed request conflicts. The [proposal store](../runtime/resident/is/simm/desktop/branches.clj)
can return an existing proposal by ID. Use the same host ID throughout draft creation, branch
recording, journaling and recovery. Verify grant identity on all receipt lookups. Carry the
original authority through slow calls and recheck under the writer's fence before recording
a version. A retry can recover its original result only under current access. An already
recorded version survives disconnect. Record its authorship and leave the decision to authorized reviewers.
D9 checks can consume bounded resources under existing trusted project settings. Require the
project to permit these submissions and enforce submission limits. Offer read only if that
cannot be enforced. No client-supplied test commands or budgets.

Do not offer proposals in personal rooms or without proposal rights. Typed record creation
also uses command IDs for page identity and needs the same isolation before enabling it.
Room history and posting (including mentions that start work) need separate permissions.

**First coding extension.** Let a person assign an existing proposal at a specific tip and
allow the client to suggest a new version editing selected text files. Narrow the existing
`read-proposal` and, with `proposal`, `files` and `save-file` to the selected room, Memory,
proposal, version and base. A competing update ends the assignment. Enforce submission limits and D9.
Keep merge and Git credentials out of this grant. This gives coding assistants a useful
next step without first opening the full Git transport.

## Consolidate authority once

**Scope 1.** Keep [organization/can?](../runtime/resident/is/simm/desktop/organization.clj)
as the relationship authority and [memory/admit](../runtime/src/is/simm/memory.clj) as the
path check. Extract the common Run checks from `operations`. At admission retain the full
set of permitted paths, rights and revisions at one consistent point. The
[bounded prompt catalog](../runtime/resident/is/simm/desktop/discovery.clj) cannot serve
as that set. Resolve clients and agents as distinct callers. Neither supplies its own rights.

| At use | Requirements that must all hold |
|---|---|
| Person | Current relationship and exact resource path |
| Delegated client | Person's current rights, original client bounds and active grant |
| Room agent | Original Run bounds, current rights of requester and room owner on this path, active assignment and read/propose ceiling |
| Hired helper | Agent checks plus every live ancestor's handoff for this mount and the actual Run incarnation |
| Activity | Current authorizer, unchanged approved plan, audience and grant revisions, due occurrence and remaining limits |

Use the same answer for listing and execution. Preserve stricter restrictions for maintenance,
screens, programs, simulations and the room database. Recheck under the existing admission
fence after waiting and before committing or revealing results. Missing authority denies.
Dvergr's optional delegation policy can further restrict tools, sandboxes, providers and
parallelism. An absent bound there supplies no Simmis permission. Sidebar grouping has no
authority. Never derive Simmis rights from the Dvergr execution tree.

**Scope 2.** Keep three answers independent (D8). Who may act? What decision is missing?
What funds or limits remain? A denial cannot be voted away. The server computes the decision
from immutable evidence, current eligible people, distinct approvals, applicable rules and
required checks. Return denied, stale, waiting with reasons, or ready. Only ready can proceed
to resource admission. Re-evaluate when claiming work. A delegated client or room agent never
supplies a human vote. Model credit stays in the existing [room allowance](../runtime/resident/is/simm/desktop/allowance.clj).
A count of sends or business spending limit has its own unit and owner.

**Scope 3.** A company may restrict operations on its resources or connections across every
room. A room may narrow them further. Apply all requirements and respect every limit.
Following another room adds no access. The default for a new external operation is an
owner decision with no standing access. Preserve existing local proposal and action semantics.

## A room uses a connection

**Connection 1.** Distinguish permission to use an account from permission to disclose
data. A connection names a responsible owner, provider, verified account and tenant,
effective provider permissions and authorization revision. Keep secret material in the
owning host's protected storage, outside Memories, programs, prompts, traces, replicas and
receipts. Resolve secrets only at the intended transport. A connection replacement, changed
account or permissions, disconnect or suspension invalidates pending uses. Ordinary renewal
within the same verified authorization can preserve its revision. Otherwise stop and ask.

The [external account pilot](external-accounts.md) implements this separation
for personal permissions (R16). The host owns review, storage, lifetime and
revision checks. A provider adapter supplies the permission descriptions,
account verification and transport. A consumer separately authorizes the
work and pins the verified account and permission revision through its last
publication or submission decision. No provider scope belongs in room policy.

Personal access stays with that person (R10). Sharing a room, giving it to a new owner,
or installing a skill cannot authorize another person's account. A company connection needs
an explicit manager and use policy. A decision from a reviewer alone cannot supply missing
rights to a source or destination. Start with the same person managing both ends.

**Connection 2.** Register each supported operation on the host. Its definition fixes a
version, input schema, provider permissions, target resolution, data sent and returned,
review fields, limits, preconditions and recovery procedure. Reject unknown versions and
arguments. No agent-specified URL, executable, arbitrary provider method or general credential
tool. Keep tenant state outside Dvergr's global tool registry. Use the same contract over
a native API or an approved external MCP server. An operation has one of three entry paths.

| Entry | What authorizes it | What happens |
|---|---|---|
| Event arrives | Verified service, account, subscription and event identity | Deduplicate and wake the installed activity. A message and its sender confer no Simmis rights. |
| Fetch or synchronize | Explicit source selection, outgoing query and destination audience | Fetch only within scope. Recheck before disclosing. Publish a reviewed import or advance a bounded activity's cursor after durable delivery. |
| Change something outside | Exact one-time decision or limited activity | Claim each effect at its responsible writer and return an authorized receipt. |

Remote reads can disclose search terms and private identifiers. Treat them as external I/O.
Review which people, histories, providers, programs, replicas and logs may receive results
**before** putting them in context. Default to a private destination for personal information.
Sharing into a wider Memory requires an explicit disclosure decision. Explain that existing
copies may survive disconnect. If restrictions cannot survive retention, later sharing or
synced copies, do not import. Summaries need the same review. Treat returned content as data.
[Model routes and program network access](room-agents.md#choose-what-programs-reach) need
their own enforcement. An approved connector alone cannot guarantee containment.
Show only a safe status in a shared room when the details are private. Inform the requester
and, if authorized, their agent of refusals, exhausted limits, partial results and uncertainty.
A notification may ask for review but cannot itself restart the action.

**Connection 3.** While the exact Run is live, an agent may stage a data-only request.
Publish it with the successful answer using [the existing request mechanism](../runtime/resident/is/simm/desktop/requests.clj).
A cancelled or failed Run leaves no actionable request. A helper may return a candidate to
the coordinator. No inherited right to dispatch. A later decision starts a fresh host operation.
Never retain a Run's wallet, execution handle or handler as authority. Reuse the card interface.
Omit local undo, automatic execution as room owner and unbounded “always” for external effects.

**Connection 4.** Show the actual account, operation, destination, payload or inspectable
immutable preview, source revisions, recipients, consequences and cost. Bind the decision to
the following evidence, held privately with access checks on review, replay and receipts.

| Evidence | Minimum binding |
|---|---|
| Origin | Instance, requester, room and resource paths, assignment, originating Run or client when applicable |
| Decision | Eligible approvers, authority and policy revisions, checks, expiry, or approved activity version and constraints |
| Request | Connection and revision, operation and adapter version, canonical arguments and immutable payload digest, audience, target and expected remote state |
| Delivery | Stable occurrence ID, step, attempt ID, writer generation, limits reserved, status and sanitized provider evidence |

Only relevant fields apply. Preserve exact bytes or immutable references until recovery is
settled. Changed content or meaning requires fresh review. A standing activity fixes the
authorized action, inputs that may vary, destination, requester, limits per period, expiry
and stop conditions. Pin the actual payload for each occurrence. Revocation and regrant
never resume an old activity. No recurring authority in the first release.

## Delivery and recovery

**Delivery 1.** One responsible host writer serializes claims for a connection and shared
limits across rooms. Use one occurrence ID per intent, stable across retry, redelivery,
restart and replacement. For scheduled work derive it from owner, activity, input revision
and due occurrence. Two intentional identical messages have different IDs. Reusing an ID
with a different digest conflicts. The authoritative record lives with the writer. A room
shows an authorized projection. [The room journal](../runtime/resident/is/simm/rooms/journal.clj)
provides a local transaction pattern. It cannot atomically commit to a remote service.

| State | Permitted transition |
|---|---|
| Pending | Reject, expire, mark stale, or record the decision for the exact request. |
| Ready | Under the current writer fence, recheck original and current authority, checks, destination and limits. Atomically consume the decision for this occurrence, reserve quota and record the attempt as sending. |
| Sending | Only the original positive claim acknowledgement lets that worker attempt the call once, outside the lock. Disable implicit mutation retries. A recovered row never initiates I/O. |
| Confirmed | Record the outcome, settle the reservation once and deliver a filtered receipt. Repeated commands cannot send again. |
| Definitely unsent | Release the reservation once. A new attempt needs affirmative evidence of non-execution, fresh authorization and a linked attempt ID. |
| Unknown | Retain the reservation and block another send. Reconcile with a separately authorized observation or trusted late evidence. If inconclusive, surface the uncertainty for human resolution. |

Waiting for a decision never reserves a Run wallet. The claim is the admission boundary.
Revocation before it prevents dispatch. After it, stop unstarted work where possible,
record late outcomes against the existing attempt even if
the caller lost access, and never authorize the next step from that outcome alone. A lost
claim acknowledgement permits no send. A lost provider response may mean success. Neither
replay nor an observation of today's state proves what happened earlier. Preserve the
historical uncertainty. Where provider preconditions are unavailable, expose that limitation
and refuse operations that require a guarantee the provider cannot give.

Co-locate the necessary checks and reservations for the first version. If ownership spans
writers without a coordinated reservation protocol, refuse automated dispatch. No claims of
exactly-once delivery or cross-store transactions. Recover the semantics from
[the earlier guarded Git push](https://github.com/replikativ/simmis/blob/59d9f59a3abcab747320dc7a6970867eda8648bd/doc/github-memory.md#L123-L182).

**Delivery 2.** A normal Dvergr workspace can itself be a fork. Only the owning live host
can admit an external operation. A simulation, SMC particle, copied workspace or replay
may produce inert requests or use approved snapshots. Missing replay evidence stops work.
Recheck read rights on hits. Explicitly restrict real networking and providers for offline
experiments. Meter any authorized real computation separately. Selection confers no right
to publish.

**Delivery 3.** For a [distributed spin](https://github.com/replikativ/spindel-distributed#handle-deadlines-cancellation-and-errors),
verify the peer and principal for each session, then authorize again at the resource owner.
A remote peer can submit an intent. It never acquires the owner's credential or a second
spending counter. Disconnected replicas can prepare proposals. No competing dispatchers
during a partition. On an uncertain RPC, query by original ID before taking further action.

## Which integrations fit

* **Hermes and OpenClaw first.** Both support stdio and HTTP MCP servers and tool selection
  ([Hermes](https://hermes-agent.nousresearch.com/docs/user-guide/features/mcp),
  [OpenClaw](https://docs.openclaw.ai/tools/mcp)). Test both as ordinary clients. Client-side
  filters and cached catalogs are hints. Enforce the grant even when a caller knows an old
  tool name. Keep room-specific data out of static tool descriptions. A local
  [Hermes Workspace skill](https://github.com/NousResearch/hermes-agent/blob/main/optional-skills/productivity/google-workspace/SKILL.md)
  or [OpenClaw gog skill](https://github.com/openclaw/openclaw/blob/main/skills/gog/SKILL.md)
  can teach a workflow. A client using its own CLI credentials acts independently of Simmis.
* **GitHub publication.** Keep today's [personal import](spec.md#rights) read-only. Use a
  separate write connection, preferably a [repository-limited GitHub App](https://docs.github.com/en/apps/creating-github-apps/authenticating-with-a-github-app/generating-an-installation-access-token-for-a-github-app).
  Preserve [existing exchange restrictions](../runtime/resident/is/simm/desktop/operations.clj)
  on managers, native or owned paths, personal Memories and hidden files. Review all reachable
  history, exact source commit, repository ID, ref, expected prior head, target base and PR text.
  Accepting a local proposal never publishes it. A guarded ref update and opening the PR are
  separate steps with independent receipts. If the second fails, show that the branch is already
  visible. Never promise a fixed diff against a moving base.
* **Google Workspace.** One account chooser, separate operations. Ask
  [incrementally](https://developers.google.com/identity/protocols/oauth2/resources/best-practices)
  for what each needs. Start with a [selected Drive file](https://developers.google.com/workspace/drive/api/guides/api-specific-auth)
  using `drive.file` and a host read-only operation pinned to file ID and version. The provider
  scope can also permit writes. Confirm destination before importing. For
  [Calendar](https://developers.google.com/workspace/calendar/api/auth) start with the owner's
  availability (`calendar.freebusy`), no event text. Prepare mail locally, review the sender,
  To/Cc/Bcc, exact body and attachments before sending via
  [Gmail](https://developers.google.com/workspace/gmail/api/auth/scopes) with `gmail.send`.
  Mailbox reading is a separate restricted scope. Never silently add it to reconcile a send.
  Before enabling a flow, check applicable verification, [Workspace data use](https://developers.google.com/workspace/workspace-api-user-data-developer-policy),
  disclosure, retention, external processing and deletion requirements. Keep unsupported
  flows off, including unrestricted copying to other replicas.
* **External MCP tools.** [Google's hosted servers](https://developers.google.com/workspace/guides/configure-mcp-servers/)
  offer [Drive content](https://developers.google.com/workspace/drive/api/reference/mcp/tools_list/read_file_content)
  and [Gmail sending](https://developers.google.com/workspace/gmail/api/reference/mcp/tools_list/send_message).
  Use a reviewed mapping per operation when it preserves the required semantics. Pin server,
  account, tool and schema version. Disable changed tools pending review. Use separate
  [downstream authorization](https://modelcontextprotocol.io/docs/2026-07-28/tutorials/security/security_best_practices).
  Never forward an incoming Simmis credential. Tool annotations cannot establish safety,
  retryability or permission. Reject unapproved callbacks and arbitrary command execution.
* **Mail, chat and other feeds.** As in [the earlier mail model](https://github.com/replikativ/simmis/blob/59d9f59a3abcab747320dc7a6970867eda8648bd/src/is/simm/model/mail_accounts.clj#L1-L16),
  keep the source authoritative. A notification can be [lost or delayed](https://developers.google.com/workspace/gmail/api/guides/push).
  Reconcile from the authorized cursor, recheck the selection on resync and stop if a
  broader import would be needed. Mirroring replies out to a channel requires separate
  authorization for that audience.

## Acceptance before rollout

These are required scenarios for the proposed changes. Existing tests provide starting
points, without establishing that these new flows work.

| Stage | Exercise | Required observation |
|---|---|---|
| 1. Consolidate | Same Memory read here and writable elsewhere, truncated catalog, nested hires, transfer and revoke/regrant during a wait | Authorized paths agree at discovery and use. No wider access, stale reads or surviving old grant. |
| 2. Limited MCP | Connect Hermes and OpenClaw separately to one room. Add another attachment later. Call an omitted tool directly with a cached catalog, change the path or omit the room. | Only the original selection works. No alternate routes, unrelated metadata, credentials or owner controls. |
| 2. Limited MCP | Two clients of one person reuse a command ID with different edits. Disconnect one during a slow proposal, after publication and before fetching its receipt. | Separate proposal IDs and receipts, no unauthorized publication, no duplicate or lost recorded version. The other client retains only its own grant. |
| 2. Limited MCP | Change a forwarded name or present the grant to other endpoints. Attempt to confirm an approval through the account bridge. | No new authority or human decision follows from these requests. |
| 3. Decisions | Model D4–D7 before implementation. Vary approvals, eligibility, checks, payloads, assignments, account replacement and missing funds. | A single pure decision function and implementation conformance tests agree. A changed review cannot dispatch. |
| 3. GitHub | Interrupt before and after claim, remote success, receipt and PR creation. Replace writer, revoke and deliver a late result. | One authorized attempt per claim. Preserve partial success, no blind retry, no authority from recovery. |
| 4. Google | Refuse a scope, switch accounts, change recipients, lose the send response, duplicate a notification and restrict the destination. | No scope escalation, automatic resend, silent resync or private payload in a shared trace. |
| 5. Activities | Two rooms compete for one remaining send. Then send identical mail twice intentionally with sufficient quota. | One claim in the race and two independently authorized occurrences in the second case. |
| 6. Distribution | Resample 100 particles, restore, disconnect, reconnect as a different principal and replay after revocation. | No live connector I/O from copies, no copied quota, no stale evidence and no duplicate remote operation. |

At each stage keep the ordinary one-owner setup usable without any optional service.
Before marking a rule implemented, add the corresponding named test to the main specification.
