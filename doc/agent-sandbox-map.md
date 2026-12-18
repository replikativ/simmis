# Sandboxes, Memory and funding

Discussion draft. The [desktop contract](room-agents.md) describes what runs
today. No new grant or spending policy follows from this document.

## What the alpha did

| Concern | Mechanism | Lesson |
|---|---|---|
| Identity | [Agent parties](../src/is/simm/model/parties.clj#L340) carried preferences. [Assignments](../src/is/simm/agents/room_agents.clj#L3083) persisted local participation. Explicit edits reset contexts across rooms, while [inherited model changes](../src/is/simm/agents/room_agents.clj#L188) could activate in place. | Version the reusable template independently of the assignment. Distinguish changing a model from disclosing prior context to another provider. |
| Execution | [Join](../src/is/simm/agents/room_agents.clj#L2715) assembled prompts, skills and authorized tools, prepared a working context per room and actor, resolved its SCI interpreter in the current world, installed Simmis namespaces and joined a Dvergr LLM participant. | Preserve the participant boundary. Move product modules out of the join procedure. |
| Operator | [Room evaluation](../src/is/simm/uis/web/desktop/sandbox_remote.cljc#L167) recorded the authenticated author but [selected any joined agent](../src/is/simm/agents/room_agents.clj#L3061). | Keep the explicit personal or assignment target. Inspection need not confer execution rights. |
| Product Memories | [Discovery](../src/is/simm/agents/room_agents.clj#L390) filtered attached KBs at join. [Authorization](../src/is/simm/model/access.clj#L1134) combined room participation, grant and acting party rights. [Wiki reads](../src/is/simm/agents/room_agents.clj#L1374) rechecked access but dereferenced captured connections. [Writes](../src/is/simm/agents/room_agents.clj#L1080) resolved the active proposal branch on use. | Refresh discovery and use the same branch selector for reads and writes. Test reading your own proposed edit. |
| Source | A room repository suppressed the normal wiki and KB installation. [Source authorization](../src/is/simm/agents/room_agents.clj#L685) checked the room and repository grant. [Repository tools](../src/is/simm/agents/room_agents.clj#L538) routed edits through a private workspace and Muschel filesystem. | Let source and business Memories coexist. Preserve their distinct operations and rights. |
| Review | [Private and campaign overlays](../src/is/simm/agents/room_agents.clj#L418) grouped lazy database branches. The code workspace had its own fork mechanism. | A proposal may cover selected changes without copying a running interpreter. A full simulation fork also needs explicit choices for every mounted store and wallet. |
| Money | [Room setting](../src/is/simm/model/rooms.clj#L186) defaulted to USD 10. [Join](../src/is/simm/agents/room_agents.clj#L2854) passed that setting to the LLM agent without a turn cap. [Usage](../src/is/simm/agents/room_agents.clj#L2529) rolled up in the room store. | Recover flexible execution. Passing a common limit to participants alone does not prove conservation under concurrent spending. |

## Proposed boundary

A room owns the conversation, execution world and attachment catalog. An
assignment identifies a participant in that room, with a template revision,
overrides, attention policy and private working state. A Run identifies one
attempt to do work, potentially across multiple calls. It references the
assignment revision, initiating principal or schedule, approved provider,
selected evidence, delegation and payer. Switching providers preserves the
assignment. Reusing evidence requires permission for that destination.

Dvergr owns interpreter lifecycle, execution, cancellation, provider calls,
resource reservations and physical joins. Simmis owns organization membership,
Memory mounts, delegation, classification, review and projections. The UI,
MCP and SCI use the same domain operations. An agent receives opaque references,
never an owner's connection or an unfiltered registry.

1. Discover visible mounts for the acting assignment. Start from
   [Memory paths and admission](../runtime/src/is/simm/memory.clj#L42).
   The [demo scope](../runtime/resident/is/simm/desktop/directory.clj#L62)
   currently projects human access. Derive an agent scope separately.
2. Intersect the mount ceiling, agent rights, current membership and Run
   delegation. Record the selected Memory, branch, generation, grant revision
   and immutable data basis. Resolve the default once. Recheck before use
   and publication. A missing branch or revoked mount fails closed.
3. Expose tree, file, wiki, schema and bounded Datalog reads as views of that
   basis. Resolve inherited paths in the current world. With partial access,
   query an authorized projection. A full snapshot can reveal unrelated data.
   Permission to read locally does not authorize sending data to a provider.
4. Route SCI and optional Muschel changes into the same proposal. Show the
   read basis, proposed changes, requested external effects and costs together.
   Separate proposing, applying, changing schema and exporting. On acceptance
   recheck authority and heads. Retain rejected evidence under access control.
5. A full fork records a manifest of branched, pinned read-only and excluded
   mounts. Fund it independently. Never merge interpreter heaps automatically.
   On adoption the operator can retain, reload or reset the parent session.

Example: Mira gets read access to the procedures wiki and proposal rights on
a campaign notebook. She can query a pinned procedure and edit the notebook
in a branch. She can see that draft on her next read. A linked client file
outside the grant stays unavailable. Approval of the notebook does not send
a campaign or authorize forwarding the procedure to another provider.

## Funding choices to refine

The [desktop allowance](../runtime/resident/is/simm/desktop/allowance.clj)
issues ten initial dispatches per enabled room. A Run gets one dispatch, plus
up to USD 1 in funded mode. A top-up is possible. The [history window](../runtime/resident/is/simm/desktop/model_turn.clj#L117)
is independent of spend. Dvergr 0.2.397 derives model scope from the original
dispatch allocation and consumes an admission on each attempt. Removing the
unit alone could disable that enforcement.

- Shared room pool by default. Reserve for each call, account for retries,
  settle actuals and return unused funds. Keep ambiguous spend reserved.
- Optional assignment envelope for delegation or fairness. Transfer from the
  room or parent into that envelope. Subdivide for child Runs. A limit cannot
  create a second balance. Decide whether unused funds return on completion
  or stay assigned until revoked.
- For subscriptions, choose an explicit quota unit or notional rate. For
  unpriced calls without such a policy, pause. Keep provider bills, estimates
  and local resource limits distinct.
- Keep cancellation, loop detection and time limits independent of money.
  Pause for a top-up or review at a durable checkpoint. Avoid replaying
  external effects on resume. Keep context trimming and compaction separate.

Before replacing the demo cap, test concurrent reservations, interrupted
settlement, exhaustion and top-up, nested grants, retries, cancellation,
and a priced Run exceeding ten calls. Before granting autonomous Memory
access, test detach and reattach, cross-room denial, provider switching,
fork isolation and stale proposal approval through all three entry points.
