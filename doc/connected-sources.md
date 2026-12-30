# Connected sources and room programs

The [limited relay](mcp.md) supports read
access to one room attachment. [Private Mail](mail.md) lets a person read a
private copy prepared by an operator for a Gmail label, Gmail account or
Briefkasten folder. The paired owner can [refresh an enabled Gmail copy](mail.md#refresh-from-gmail)
with a temporary Google grant. [External accounts](external-accounts.md)
also support separate approvals for scheduled Gmail sync, individual replies
and [room calendars](workspace-import.md#a-calendar-for-a-room). The broader
workflows below remain [proposals](connector-authority.md).

## What a person sees

A project owner connects a work account and chooses *Invoices*, a Gmail label. They
choose a private destination, a date range, how long to keep data and whether to include
attachments. Show the provider permissions, including any access wider than the selection.
Start with manual refresh. A scheduled refresh needs an approved activity with limits.
Show the selection, last complete revision, age, any gaps, refresh cost and **Disconnect**.

A purchasing agent finds three matching invoices locally, compares payment schedules
in many simulations and proposes two records for a shared purchasing Memory. The owner
reviews the precise data leaving the private audience. A later payment or reply requires
its own decision. No simulation sends a message or updates Gmail.

| Need | Mechanism | What survives |
|---|---|---|
| Check availability once | Authorized live query | Minimal receipt, plus evidence explicitly approved for retention |
| Analyze a changing mailbox repeatedly | Private, bounded, read-only mirror | Source-specific index and immutable revisions under retention rules |
| Keep a selected document as project work | Reviewed import | Independent Memory history and a provenance link, if copying is allowed |
| Send a reply, edit the original or invite attendees | Reviewed external action | Immutable intent and outcome, then observation by the next sync |

A live query discloses its arguments and its answer can enter traces. If retention or
provider restrictions cannot be met, decline it. A disconnected mirror stops serving.
An approved independent copy may remain visible and cloneable. Explain this difference
before copying. Do not put source-controlled data into permanent Git history by default.

## One owner for each decision

The [Dvergr v2 contract](https://github.com/replikativ/dvergr/blob/v0.2.451/doc/spec-v2.md)
applies today. The [programmable room rules](https://github.com/replikativ/dvergr/blob/v0.2.451/doc/room-programs.md)
are proposed adoption requirements with opt-in implementations. The following is how
Simmis would adopt them.

| Rule | Dvergr supplies | Simmis supplies |
|---|---|---|
| RP1, time and work | Resident step, input UUID, portable checkpoint, signal and stream | A due activity or authorized source event, ordered input, reviewed code revision and original requester |
| RP2, effects | Exact world installation, cancellation and operation checks | Closed operation table, current room path, account and selection checks, permitted result fields |
| RP3, resources | Live Run payer and bounded delegation | Model allowance, separate sync byte, time, request, storage and external action limits |
| RP4, recovery | Writer generation, pending step, duplicate result, local handoff | Source cursor, index readiness, dispatch decision, provider evidence and uncertain outcomes |
| RP5, review | Candidate generation, isolated trials and checkpoints | Exact evidence and destination, human decision, D9 checks and publication |
| RP6, evidence | Per-step receipts and observable committed position | Authorization before delivering evidence, retention, provenance, result or refusal visible to authorized participants |

**No Dvergr change is required for the first trial.** Keep provider SDKs, credentials,
membership and decisions in Simmis. Keep mail storage and index repair in Briefkasten.
Extract a shared Dvergr operation only if a second application needs the same guarantee.
One candidate would be a reusable claim for an external attempt with no live Run payer.
It must compose with application preconditions and quota in a single writer transaction.
Today [ownership](https://github.com/replikativ/dvergr/blob/v0.2.451/src/dvergr/room/ownership.clj)
already lets the host submit such a transaction. The funded resource protocol has
different semantics.

## From a provider change to a room decision

1. **Wake.** A trusted notification or wall-clock activity schedules a refresh. The
   supervisor coalesces wakeups per account and selection. Use the claim and recheck
   pattern in [automation](../runtime/resident/is/simm/desktop/automation.clj). Run sync
   outside the room lock and timer callback. A disconnected replica can queue work.
   Only the owning instance advances the provider cursor.
2. **Prepare.** Check the grant, effective provider scopes, account, selection revision,
   policy and limits before each page. Stage private immutable content, metadata and index
   changes against the previous published revision. Record incomplete work for repair.
   Provider page tokens stay at the host. Neither a resident nor a Run receives them.
3. **Publish a revision.** Under the source writer's generation fence, recheck the grant
   and expected predecessor. Commit one manifest with the next cursor and a durable
   notification for downstream readers. A manifest names the source and selection
   revisions, metadata commit, exact index commit, content references, completeness,
   covered range and observation time. Readers resolve only published manifests.
4. **Deliver.** The room consumes the manifest reference using a stable UUID per
   subscription and revision. Recheck the exact attachment generation and all principals.
   A stored [resident](https://github.com/replikativ/dvergr/blob/v0.2.451/src/dvergr/room/resident.clj)
   commits its input, portable state and output as one step. Persist the same event ID
   across redelivery. Reject different input under that ID. Keep a separate position
   per subscriber. A room offline for a day cannot block the mailbox cursor.
5. **Read.** Pin one manifest for the Run. Expose authorized search, bounded metadata
   and selected content through named host operations. Resolve the source through the
   selected Memory's read path and a separate current source-use check. A Memory link
   alone cannot open a personal account. Use a dedicated Memory for each audience.
   Apply the selection before ranking, aggregation and pagination. A plain filter on
   the first results could omit matches and expose counts. An agent can cite a source
   ID and revision. Other viewers must independently qualify to resolve that citation.
6. **Propose.** A draft names source evidence and the Memory basis separately. Reuse
   existing proposal submission and acceptance for local changes. Recheck authority,
   recipient audience, freshness and external preconditions before acting on a draft.
   An unrelated change elsewhere in the source need not invalidate a pinned document.
   A change to the reviewed item, permissions or destination requires a fresh decision.
7. **Settle.** The connection owner records external attempts under the
   [delivery contract](connector-authority.md#delivery-and-recovery). A lost reply
   remains unknown. Observing the sent mail later may help reconcile it. A sync
   notification cannot authorize a second send.

### Distinct lifetimes

* A provider cursor records how far the mirror got. A room checkpoint records how far
  that program got. A Run is one execution with a payer. An external occurrence is one
  approved consequence. Each may advance or end independently.
* Keep the [Simmis room journal](../runtime/resident/is/simm/rooms/journal.clj) authoritative
  for existing activities and cards. A new stored resident owns only its private step and
  decision output. Never give both journals ownership of the same cursor. Re-read a committed
  result on redelivery, then deduplicate the room projection by the same event ID.
* [Dvergr's commit handoff](https://github.com/replikativ/dvergr/blob/v0.2.451/src/dvergr/room/commit.clj)
  works when the destination can record a receipt and a pure change in one Datahike transaction.
  [Simmis already uses it](../runtime/resident/is/simm/rooms/evolution_host.clj).
  It cannot cover Google HTTP, Lucene commits or blob writes. Never put those calls
  inside a database transaction, a local acceptance callback or a replayable continuation.
* A live handler checks Dvergr's installation and the host's authority after a wait.
  A duplicate stored step can return a prior result without invoking that handler.
  Recheck authority around every delivery, including duplicates. Do not rely on a
  callback to decide whether a cached result can still be shown.
* An experimental fork receives explicit snapshot operations and independent compute
  bounds. No refresh, outbound transport, credentials or live cursor. Missing data
  yields an incomplete evaluation. A selected trial returns a candidate to the host.
  An expired snapshot stops replay. Retention and deletion override reproducibility.

## Briefkasten for local mail

[Briefkasten at 8a257b0](https://github.com/replikativ/briefkasten/tree/8a257b0640477c77dc9d1b910fb4dc037a35908a)
already separates Datahike metadata, Scriptum/Lucene text search, content-addressed MIME
and attachments, and Yggdrasil versioning. Its IMAP transport uses a configured password.
Keep the index and storage model. Add a provider-independent ingest operation in Briefkasten
so Gmail history and IMAP can feed it without translating Gmail labels into duplicate
folder messages. Simmis owns policy and OAuth. Agent-visible values never include the
Briefkasten account handle, which contains connection settings.

**Observed recovery gap.** All 28 Briefkasten tests passed with 111 assertions on Datahike
0.8.2078. In a separate mocked IMAP exercise I interrupted
[batch indexing](https://github.com/replikativ/briefkasten/blob/8a257b0640477c77dc9d1b910fb4dc037a35908a/src/org/replikativ/briefkasten/sync.clj#L29-L40)
after metadata commit. One message existed in Datahike, with zero matching search hits.
Two ordinary retries each reported zero fetch errors and still returned zero hits.
The UID was already local, so the incremental diff never scheduled it again.
[The sync entry point](https://github.com/replikativ/briefkasten/blob/8a257b0640477c77dc9d1b910fb4dc037a35908a/src/org/replikativ/briefkasten/core.clj#L154-L170)
does not itself publish a composite snapshot for readers.

To reproduce in the Briefkasten sync fixture, use a single synthetic INBOX message with
a unique search term. Redefine `index/index-messages!` to throw on the first call to
`sync/sync-folder!`. Restore the function, repeat the same sync twice and compare
`store/message-count` for the folder with `index/search` for the term. Assert that recovery
restores the hit before declaring the selection complete. Also exercise the reverse
case of an interrupted index deletion.

**Repair.** [Briefkasten #2](https://github.com/replikativ/briefkasten/pull/2) records pending indexing UIDs
with message metadata, retries replacement through an authorized refetch, and
commits index deletion before retracting metadata. Initial batches pin the
UID namespace. A folder under refresh loses its completion marker before writes.
The suite passes on both Datahike 0.8.1733 and 0.8.2080.
This covers new IMAP batches under one folder writer. Pre-existing gaps, a
Gmail history adapter and publication of a verified composite snapshot for room
readers remain separate work. See the [private copy guide](mail.md) for R13.

**Requirements for the mirror.** Record outstanding indexing and deletion work with each metadata
batch. Give it a deterministic account, selection, item and version key. Use idempotent
index replacement, verify the resulting commit, then acknowledge the work. Rebuild from
retained source bytes or an authorized refetch when necessary. A metadata-only folder
cannot claim body coverage. Never advance a published cursor across a hole. Test loss
of acknowledgement on both sides of every commit and recovery with an empty folder.
If new UID validity or an access removal invalidates old results, suppress them immediately
even if preparing the replacement takes hours. Rebuild into a separate generation.

Use one published source per authorized audience. Lease immutable components while a Run
reads them. Separate retention from permission. Revocation closes existing reads even when
bytes are pinned. Apply removals to cached search results, snippets, history, attachments,
queued replies and provider context. Deny access on stale or unverifiable rights according
to the source's freshness policy. For sensitive sources require an online rights check.
Keep mirrors out of peer replication by default. If deletion cannot be honored across
histories, avoid persistence and choose a narrower operation or reject the flow.

## Google Workspace pilot

| Source | Start with | Recovery and scope |
|---|---|---|
| Drive, Docs and Sheets | Choose one file through [Picker and drive.file](https://developers.google.com/workspace/drive/api/guides/api-specific-auth). Enforce host read-only access. Review an independent export or refresh a controlled view. | Match file ID and version before and after export. Drain [all change pages](https://developers.google.com/workspace/drive/api/guides/manage-changes) before publishing the new start token. [Removal](https://developers.google.com/workspace/drive/api/reference/rest/v3/changes) can mean access loss. |
| Calendar | Use [free/busy](https://developers.google.com/workspace/calendar/api/auth) for the owner's availability. Keep invitations separate. | A later event mirror needs further permission. A [410](https://developers.google.com/workspace/calendar/api/guides/sync) invalidates the cached event set. Clear it and start over. |
| Gmail | Prefer a Gmail API reader feeding Briefkasten for repeated search. Keep [send-only and mailbox read](https://developers.google.com/workspace/gmail/api/auth/scopes) separate. | The application enforces a label selection. The provider's read scope covers much more. [IMAP OAuth](https://developers.google.com/workspace/gmail/imap/xoauth2-protocol) generally needs full mail access. Keep IMAP for providers where appropriate. |

For Gmail use a stable account identity and [message ID](https://developers.google.com/workspace/gmail/api/reference/rest/v1/users.messages).
Thread ID is context. A [label can differ by message](https://developers.google.com/workspace/gmail/api/reference/rest/v1/users.messages/list).
For IMAP use account, folder, UIDVALIDITY and UID. Never infer identity from the subject.
Capture a history position before listing, then catch up changes from that position before
publishing. Recheck affected items against the selection, including
[label removals](https://developers.google.com/workspace/gmail/api/reference/rest/v1/users.history/list).
[Push notifications](https://developers.google.com/workspace/gmail/api/guides/push) need renewal
and can be lost. Start with periodic polling. On [expired history](https://developers.google.com/workspace/gmail/api/guides/sync),
rebuild only the authorized scope. A larger backfill needs approval. Omit attachments by default.
Keep unavailable bodies explicit and never fetch them implicitly during a simulation.

For production, design Gmail as a user-facing mail client or productivity
feature. Google's [Workspace policy](https://developers.google.com/workspace/workspace-api-user-data-developer-policy)
excludes standalone manual or one-time export. Check verification requirements
for the deployment and the [restricted Gmail read scope](https://developers.google.com/workspace/gmail/api/auth/scopes).
An internal deployment and a service for other companies need separate review.

Before using real mail, document consent to the actual data, recipients and uses.
Enforce provider cache limits as well as the owner's retention policy. Include
indexes, backups and derived copies in deletion tests. Keep the file-based
pilot out of production until these conditions are met. The controlled E8
tests simulate both decisions and keep verification state in memory. They
establish no permission to train a shared model or replicate the mailbox.
No Google service was contacted by the offline exercises below.

## Reproduction and acceptance

From `runtime`, run `clojure -M ../doc/source-delivery.clj`. This [offline example](source-delivery.clj)
uses Simmis's pinned Dvergr and Datahike with a synthetic count operation. It covers duplicate
delivery, isolated fork input, reopening a stored resident on the same in-memory connection,
conflicting input and a host check on replay. The expected conflicting command can produce
a Datahike error log. This is a contract exercise, with no production permission evaluator,
index, wall-clock synchronization or network.

Before a connected deployment, exercise the following with a disposable source.

1. Replay each sync page and crash after content, metadata, index, manifest and notification
   commits. Observe either the previous complete revision or the next complete revision.
2. Remove a label, revoke a grant and reattach while a page is outstanding. No result from
   the old authority reaches a room, client, model or historical search.
3. Fork after a revision, advance the source, and run two different trials. Confirm identical
   pinned input, independent results, bounded real spending and zero provider calls by trials.
4. Lose a writer during an external send. Confirm the replacement reconciles before it can
   start another attempt. Receipt visibility must follow current rights.
5. Compare live queries with a bounded mirror on the same mail sample. Measure first sync
   bytes and time, incremental lag, disk, peak memory, repeated query latency, source calls
   and missing results. Enable mirroring only where it earns its storage and recovery cost.
