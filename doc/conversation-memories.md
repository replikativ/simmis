# Mail and room conversations

[E7–E9 and E11–E16 in the specification](spec.md#conversation) cover room threads,
controlled mail access, the [Telegram rehearsal](#try-a-simulated-group),
[temporary reading](#read-a-live-telegram-group) and [standing Telegram groups](#connect-a-telegram-group-in-room-settings). [Open questions](spec.md#open) remain
about consent, retention, agents and delivery. The native view grants no new access.

## What belongs to a room

A connection lets the host reach a provider. A conversation Memory names
the selected information. An attachment gives a room a read path to one
selection. The display controls where people see it.

* **Telegram** creates a dedicated selection when the group is attached.
  Separate, Interleaved and Mirror reuse its identity and readers. The
  room keeps its own file Memory and internal chat. Sending through a bot
  requires its own authority.
* **Mail** starts with a private Memory per connected label, account copy
  or folder. Refresh changes that copy. Only a separately reviewed selection
  can enter the Gmail room pilot. The private mailbox stays private.
* **Slack** uses the same displays for [one temporary public channel](#read-a-public-slack-channel).
  Its selection is read-only in every display.

## One conversation, two audiences

Ada connects personal and work folders under **Settings → Connections**. Each
appears under **Memory** and opens in its own tab. Only Ada sees these copies.
In this private reader (R13), Ada can preview one message, the current
thread, a folder or an explicitly offered Gmail account copy. She can inspect
the current readers of a room she owns and compare the two audience policies.
Nobody else can open the preview.

In the proposed room workflow, Sales gets a separate, explicitly shared
selection from the support account. Ada owns that connection and Sales.
She approves specific messages for the current Sales roster. The room calls this
Memory **Sales correspondence**.

Lina sends a quote and then two meeting times. Ada shares both emails. Sales sees one row.
Ada opens it and chooses **Discuss in Sales**. She sees Lina's messages beside a
normal room thread. Sam writes “Check the price with Finance”. Lina sees nothing.
Finance can discuss the same correspondence only through its own authorized selection.
It gets a separate local thread. Opening either thread never joins Lina to Simmis.

**Recommendation.** Keep one kind of room. Start with one interface per Memory,
either files or conversations. Give both native threads and Mail the same list
and detail operations. Wait for a second source before generalizing the adapter.
A connection identifies the account. A selection bounds the material. An attachment
lets a room use a particular Memory. Receiving, discussing and sending are three
independent operations.

| What a person chooses | What the room sees | What can leave |
|---|---|---|
| Keep private | Nothing, including counts | Nothing |
| Attach for reference | The selected Memory when opened directly | Nothing |
| Show in Conversations | One row per visible discussion or source conversation | Nothing |
| Also show in Chat | Source activity among local posts, labelled by origin | Nothing |
| Later, prepare a reply | No draft or delivery envelope. The sender opens a private review. | One separately confirmed delivery |

Default to **Conversations** for Mail explicitly shared with a room. Leave Chat
unchanged until the room owner opts in. A display preference never restricts who
can read the attachment. Do not offer automatic forwarding in a mixed room.

## What changes in the specification

The [first pilot](https://github.com/replikativ/simmis/pull/305) and
[multiple accounts](https://github.com/replikativ/simmis/pull/315) provide the private reader.
The specification owns the rules. Change each Planned rule to a tested promise
when its behavior lands. Update the related rules, named tests and guides in
the same change. Keep provider details and the order of work here.

| Related rules | Implementation boundary |
|---|---|
| Words, Pages and blocks, B1–B8, C1, C8, C10 | Apply the new Memory definition. Scope file history, Git, blocks and managed types to file Memories. Source observations can expire. A provider message is infrastructure data, never a second kind of business record. |
| P1–P4, One mechanism for each concern | Add named operations to the Clojure catalog and project them through the existing observation loop. One reader per interface. No parallel message store in the room or provider-specific permissions in the UI. |
| R1–R8, R10–R12, pilot R13 | Keep private Mail person-only, including inside My assistants. Create a distinct controlled selection for sharing. Never promote a private copy in place. Sharing a Git repository, importing a Drive file or displaying a team calendar grants no mail access. |
| R5, R9, D1, E5 | Introduce an explicit exclusion from automatic agent discovery, access and retained records for controlled sources. Keep this exclusion until the separate agent gate below is implemented. A former owner cannot recover a protected quote through a Run record. |
| E1–E6, A1, A8 | An external message is observed evidence. Only a local post begins a local thread. Quoted requests, mentions and apparent instructions from outside cannot start or steer a Run. The live call transcript is a useful precedent for non-triggering evidence. |
| Words, C3–C7, C9, D1–D8, V1–V3 | An email draft is a versioned request for an external action. Reuse review cards. A Memory proposal still means a branch. No merge, issue closure, room write permission or agent approval can send an email. |

## Entities and identities

Keep the following facts separate even if one screen sets several at once.
Use opaque IDs in room links. Provider IDs and the table that resolves them stay
with the authorized source service. All provider keys include provider, tenant
where applicable, and a stable remote account or workspace identity. Changing an
address or renewing a token alone cannot identify a different account as the old one.

| Fact | Identity and lifetime |
|---|---|
| Connection | One responsible owner, verified principal and provider scopes. One connection can serve several selections. Replace authorization by advancing its revision. Secrets live only on the owning host. |
| Source and stream | A source is a stable remote account or workspace. Streams are folders, labels, channels or chats within it. An item can occur in several streams. A second login to the same workspace must still prove its own access. |
| Selection | One connection, approved scope, audience, allowed fields, retention, attachment policy, freshness and policy revision. The set of approved message versions has its own publication revision. Initially each shared selection has one room audience. One person owns the connection, selection, Memory and room. |
| Memory | One owner and one selection for the conversation interface. Store an opaque selection reference and a reviewed title. The source service holds immutable published revisions, message bytes, index and removal information. |
| Attachment | Existing room, Memory, grant and generation. Read only. Presentation is a separate preference. A new grant or selection invalidates old handles. Publishing more approved items under the same policy preserves the generation. |
| Conversation | A source-scoped grouping, rooted where the provider supports it. A single message can stand alone. A provider group, immediate reply, topic and stream are distinct relationships. |
| Message | Stable source key, version, memberships, optional group and reply, author, visible recipients, timestamps and content references. An edit or removal updates the same item. An external participant is a sender description, never a Simmis principal by inference. |
| Discussion | One local root per room, attachment generation and stable source group, created on demand. Many rooms can reference the same underlying group. Each binding retains its original evidence separately from subsequent updates. |

Example host-side values for the Sales room, using readable placeholders for IDs.
The host derives the relationships. Only the authority service computes access.

```clojure
{:memory {:id "sales-mail" :owner "ada" :interface :conversations
          :selection "approved-sales"}
 :attachment {:room "sales" :memory "sales-mail" :generation 7
              :level :read :display :conversations}
 :source-item {:source "support-account" :id "m2" :version 3
               :streams #{"inbox" "sales"} :conversation "g9"
               :reply-to "m1" :author "external-42"}
 :discussion {:room "sales" :root "local-12"
              :binding ["sales" "sales-mail" 7 "group-8"]
              :evidence {:manifest "r42" :item "item-2" :version 3}}}
```

Here the source resolves `group-8` to `g9` and `item-2` to `m2` only within
the selected audience. A source item shared under two labels yields one row
within that selection. Keep different account and authorization paths separate.
Never join accounts on subject, Message-ID or a guessed person. Preserve an
uncertain grouping as such. If grouping changes, keep the old evidence or show
**Source unavailable**. Never silently move a local discussion or draft.

## From private preview to a controlled reference

The [selection code](../runtime/resident/is/simm/desktop/conversation_selection.clj)
takes one authorized copy and an explicit choice. Its host-only manifest
binds the owner, source Memory, generation, choice, groups, ordered item IDs and
the version of the projected fields. The browser receives the text projection
and current reader names. The desktop discards the selection after each
preview and uses the private folder revision for cache validation.

The [controlled reader](../desktop/src/is/simm/desktop/controlled_mail.clj)
runs with a synthetic authority and reviewer in the [HTTP test](../desktop/test/is/simm/desktop/server_test.clj).
The test makes an actual organization attachment for the selection and
observes it as a second signed-in person. The [browser test](../desktop/test/room-mail.cjs)
uses two independent sessions. Kim and Ada discuss the same selection in Sales.
When Ada removes it, Kim loses the open text, list entry and link back to the
source. Their room thread remains. The [Gmail pilot](mail.md#share-a-gmail-selection)
adds an explicit sharing action for host-enabled test mail. A rehearsal or private Google check cannot attach mail.

**Controlled display.** The latest Conversations page shows **Shared mail**
above native room threads. One row represents one reviewed selection.
The latest approved message supplies the sender, subject and date. The
count covers only approved messages. The pilot shows the 30 most recently
attached selections, ordered by attachment generation. Native pagination
does not include them. Open a row to read the approved text. The room
composer is hidden in this view. Choose **Discuss in Sales** to open the
room thread. Comments are visible to the room and can outlive access to the
selection. The room never forwards them to the email participants.

Both list and detail use the same authorized reader. The desktop requests
them only for a visible room window. The host rechecks both after encoding.
The browser keeps the response apart from normal workspace data, clears it
when leaving the view and sets a timer for the earliest freshness or access
deadline. Detach uses the existing room command. The synthetic authority
is installed only in tests. The Gmail pilot resolves an independent live
authority for each selection.

1. The source authority supplies a bounded immutable snapshot for the exact owner
   and private source. Its verified subject and authorization are opaque IDs.
   It must rotate the authorization after withdrawal, even if access returns.
   It supplies the connection revision and generation, scope, verification time,
   maximum age, expiry and purge deadline. A missing or stale answer denies the
   read. The lookup runs under the host lock and must never do network or disk I/O.
2. The writer uses the one-use reviewer with a distinct decision for sharing.
   It rebuilds the projection and current roster before attaching a separate
   read-only Memory to one room. The organization keeps the actor, operation,
   room and opaque selection ID. Source metadata stays in a host-only manifest.
   The reader keeps no second copy of the message bodies.
3. The exact room, selection and generation must still match. The reader checks
   the original audience and resolves the reviewed messages again before
   returning text or an unchanged response. A new reply cannot extend the
   selection or change its visible revision. A removed, edited or regrouped
   message makes the reference unavailable. The private preview retains its
   stricter folder rule in R13.
4. Expiry stops reads and schedules removal of the in-memory approval. Losing
   that approval on restart closes access. The opaque organization attachment
   alone gives no access. Source-side purge, durable withdrawal across outages,
   and provider policy review remain prerequisites for production sharing.

### Scope and audience are independent

| Choice | Included now | Excluded |
|---|---|---|
| Message | One visible message in the open thread | Other messages, except text quoted in the body |
| Thread | Current items in this copy of the thread | Other folders and accounts |
| Folder | All messages in the selected copy of a folder or label | Other folders, even with the same address |
| Account | A separate, explicitly configured Gmail account copy, including sent and archived mail | Drafts, spam and trash |

All four private previews cover only messages in the bounded local copy.
No choice includes attachments or automatically adds later messages. Clear
a search before reviewing a whole copy. Never infer account scope by matching
addresses or combining folder offers.

* **Fixed readers** is the default for every new room choice. An audience
  change invalidates a retained review for everyone, even if reversed.
* **Follow room membership** is an explicit alternative for a team inbox.
  Current members could read the selected history. Departing and suspended
  readers lose access. Joining again requires a fresh individual admission.
  A room transfer or owner suspension invalidates the standing review.

A standing audience only covers who could read the selected history. The
ability to synchronize future mail, involve an agent or send a reply would
each need its own authorization. Before enabling a standing grant, show
which histories a new reader would gain and require independent confirmation
of that membership change. Ordinary room membership alone must never let
account automation enlarge the audience.

## Read and display

1. The person chooses a room and selection. Show a preview of the audience,
   historical range, future updates, retention and attachments. Require positive
   consent before gathering anything for the room. Initially show the exact
   selected message versions and all active readers of the room.
   Warn that a visible email can quote earlier correspondence. Attachments,
   future mail and, by default, future members are excluded. One room per shared selection.
   Ada may approve Lina’s next message for the same readers under the same
   policy. Advance the published revision, refresh the existing row and invalidate
   affected reply reviews. Keep the same discussion. Never include an edited
   version silently. A new scope or audience policy needs a new selection and grant.
2. Reuse [organization](../runtime/resident/is/simm/desktop/organization.clj)
   for relationships. Require management of the Memory and contribution to the
   room, plus the initial ownership restriction above. At read time require the
   exact path through [memory/admit](../runtime/src/is/simm/memory.clj) and a
   current source authorization. The union returned by `memory-rights` cannot
   substitute for the named path. The browser supplies identifiers, never authority.
3. Expose bounded operations to list conversations, open one, search and request
   one approved attachment. Every response binds the request, path, selection
   policy revision and published manifest. Authorize **before** grouping, counts, snippets,
   relevance ranking, pagination and attachment lookups. Check again after waits
   and at disclosure, including cached and unchanged responses. Remove hidden
   parent references. An out-of-scope reply must not even change a visible
   timestamp, revision, page token, unread count or draft status. Omit attachment
   names, metadata and bytes from shared lists and details. The pilot returns
   inline bytes. Keep downloads off initially. Later require separate approval,
   a fresh check and a bounded transfer for each requested attachment.
4. Read a native room through [conversation](../runtime/resident/is/simm/desktop/conversation.clj)
   and mail through its source reader. Start with separate Memory tabs. Apply the paging rules below before merging them.
5. A row shows provider, reviewed account label, visible participants, excerpt,
   last activity, external message count and local reply count separately. Show
   partial coverage and stale or missing sources. Keep read position local to the
   person and path. Opening a row never changes provider state. Interleaving shows
   one event per visible source item, with a link to its discussion. Collapse the
   matching local root into that row in Conversations. Local replies stay local.
6. **Discuss here** creates a local root only on an explicit command. The room may
   retain the fact of discussion and user-authored comments. Show that audience
   before posting. Store a neutral root and an opaque reference. Resolve details
   separately for each viewer. Never copy the subject, body, sender, provider IDs
   or attachments into normal posts, previews, Issue titles, logs or notifications.
   A person who deliberately writes a summary creates a durable room post. Explain
   this before copying. An approved independent import is a separate operation.

### Paging and ordering

* **Native Conversations.** Build a derived index from all visible room posts,
  grouped by root ID or self. Keep one row per root, ordered by the greatest
  visible append position in the group. A reply can move an old thread to the
  top. Group before paging. The current `window` pages by entity order, permits
  backdating and caps summaries at 50+. Grouping one page of that window would
  lose roots and duplicate conversations. Keep the cap visible. Retain a deleted
  root as a neutral placeholder with its surviving replies. Suppress groups with
  inaccessible roots. Never use internal envelopes for counts or ordering.
* **Stable page.** Pin the native append boundary and the revision of the
  edit, deletion and visibility projection together. Serve bounded pages from
  that basis. Invalidate a cursor if this projection changes, the view or
  principal changes, or any pinned input expires. Appends can wait behind a
  new activity indicator. A fresh fetch rechecks withdrawals before revealing
  any old result. No stale cursor silently starts at page one.
* **Mixed view, later.** Use the host's durable order of first observation
  within the room for new activity, including native appends. Keep original
  provider timestamps for display. Historical imports enter as a separate
  backfill, outside the live stream. Index opaque item references only, with
  the room writer assigning one position per distinct activity. Preserve
  provider order within a batch with a stable item key for ties. Distinguish
  late arrival from occurrence time. Rebuild from pinned inputs and durable
  positions. Changes to visible group membership invalidate the page. Never
  compare a Datahike entity ID directly to a Gmail timestamp.

### Local discussion

The controlled desktop rechecks room contribution rights and source access on
each **Discuss** command. The [room writer](../runtime/resident/is/simm/desktop/operations.clj)
serializes creation using the room, selection Memory and attachment generation.
A new attachment starts a separate discussion. The [journal](../runtime/resident/is/simm/rooms/journal.clj)
records the first claimant, opaque binding and root ID before the room posts the
card. The command receipt follows the post (C9). A retry with current rights
can finish either interrupted step. The room verifies the card's object kind
and binding before [speaker/ensure-post!](../runtime/resident/is/simm/desktop/speaker.clj)
checks the sender, text and parent. Each subsequent comment has its own command ID.

The card says **Discussion of shared mail**. It carries no subject, sender,
recipient, message text or mailbox path. Creating it bypasses attention routing.
The [wiki worker](../runtime/resident/is/simm/desktop/maintenance.clj) advances
past generated cards without starting a Run. People's comments follow the
room's usual rules. Anything someone copies into a comment stays in room history
under those rules, even after source withdrawal.

[open-thread!](../desktop/src/is/simm/desktop/review/reviews.cljs) opens the
thread beside the selection on desktop and switches tabs on narrow screens.
The composer says **Post in Sales**. Only a reader who still has access sees
**View shared mail** on the thread. The desktop resolves that link separately
from the room data. Other room members see **Source unavailable**. A future
**Reply by email** review will show the exact external audience.

## Storage, authority and recovery

**Host boundary.** The [desktop](../desktop/src/is/simm/desktop/server.clj)
handles controlled reads and the explicit `discuss-conversation` command
outside [the operation catalog](../runtime/resident/is/simm/desktop/contract.clj).
The desktop supplies the current access check to the room writer. Before adding
`list-conversations` or `read-conversation` to the catalog, restrict their callers.
Defer `read-message-attachment` until downloads are approved.
Search is a parameter of the list operation. Register
the allowed callers explicitly. Use the same read contract in [desktop observation](../desktop/src/is/simm/desktop/server.clj).
The first version exposes no external conversations as MCP tools. Filter both
tool discovery and invocation. [Full-account MCP](../runtime/resident/is/simm/desktop/mcp.clj)
currently builds handlers from every catalog key. Exclude source metadata from
existing listings, previews, search and command receipts too. Keep the limited
client on its published file path.

This is an interface restriction. [Full-account credentials](mcp.md#full-account-access)
can still sign in through the desktop API. A bearer session proves the account
only. Before allowing a person to authorize sharing, adding a reader to a shared
selection or sending externally, require [separate confirmation of the exact
transaction](https://cheatsheetseries.owasp.org/cheatsheets/Transaction_Authorization_Cheat_Sheet.html)
through the [trusted interaction in the connector contract](connector-authority.md#first-delivery--an-assistant-calls-simmis).
Bind the confirmation to the subject, scope, audience, immutable request and
expiry, consumed once at the responsible writer. Keep these actions off until
the relevant provider and retention requirements also hold.

The [local terminal rehearsal](mail.md#preview-mail-for-a-room) rebuilds
the private preview and checks the browser's selection head. While waiting,
even a standing audience pins the current roster and member epochs. The
only successful outcome is a private acknowledgement. There is no saved
permission for a later publication, invitation or send.

Capture `organization/room-audience` from the database
value used for admission. Pin the room and the owner's tenure. Fixed reviews
also bind the roster revision and all member epochs. Standing reviews bind the
owner's epoch. Show only active readers and keep the basis on the host.
Call `organization/recheck-audience!` for the reader and exact room before
disclosure. Separately recheck the reader's original membership revision,
the source Memory's ownership revision and the exact attachment. A transfer
can leave a third reader's own membership unchanged. Reversing a transfer
never revives an approval.
An ordinary local comment remains visible under room history rules, including to later readers. Say so in the
composer. Use simulated consent with fixtures only.

**Catalog.** A connected mail copy is a `:conversations` system with an owner,
consent epoch and generation. The desktop adds connected offers to the owner's
Memory list. The service checks the offer and generation on each read. A
capability such as `:files` or `:conversations` selects the right reader.
Only the former can enter the file catalog. The owner has no file rights on
the latter. Keep names, source bytes and provider identifiers out of room
discovery. An unconnected offer is visible only in personal settings.

For E8, `organization/conversation-path` projects the one checked grant
as `[memory :conversations]` for `memory/admit`. The normal file directory
excludes these grants. Before exposing a room listing, authorize each
selection through the reader before showing its presence or any count.
Keep `:source` meaning the original room in today's catalog and keep
`[memory :main]` as the only target eligible for a file default, filesystem
mount, Git, book or proposal. Extend the grant projection and
[directory](../runtime/resident/is/simm/desktop/directory.clj) together.
Test admission and recheck with a replaced grant and changed epoch. Test a
mixed room through Run discovery, helper forks and simulation jobs. A source
withdrawal must hide even previously observed versions.

The organization command log
retains arguments in `recorded`. Pass only opaque request references there.
Store provider details, reviewed content and draft bytes separately with their
own access checks and expiry.

**Google pilot.** The [exporter](mail.md#google-workspace-or-gmail) pins
the account using [Google's issuer and subject](https://developers.google.com/identity/openid-connect/openid-connect).
The issuer comes from the fixed UserInfo endpoint. A single access token
covers both account checks and all Gmail requests within a refresh. Only
the derived key goes into the copy and the host configuration. This assumes
a trusted operator and local file. The file cannot prove current access.

The [desktop pilot](mail.md#check-a-selection-with-google) supplies a
short-lived online grant for one existing Gmail Memory. The private check offers
**one** comparison. The terminal distinguishes
this check from both rehearsal and repeated verification. The desktop
discards the verifier immediately after the result. It cannot install a
room attachment. Checking the provider does not update the private file.

With `:share true`, `controlled-mail/share!` pairs two terminal decisions
for a fixed audience. It rechecks the private preview at both decisions.
Google verification precedes disclosure. Only an approved attachment
can refresh. Each attachment tracks its own selection, verification time
and cursor until removal or loss of authority. Mailbox-wide Google
withdrawal closes all dependent selections. Each check runs outside
the host lock. The room never receives the provider IDs or attachments.

For the controlled host test the owner makes two decisions through
[trusted review](../desktop/src/is/simm/desktop/trusted_review.clj).
The private rehearsal still answers neither one.

1. `controlled-mail/authorize-gmail!` rebuilds the private preview and
   asks to verify the selected Gmail messages for one intended room. The
   reviewer sees the fixed readers, raw message access, account checks,
   mailbox-wide change metadata and time limits. The host pins the message
   IDs, thread grouping and text digest. A successful decision permits
   repeated checks until expiry. It creates no room attachment.
2. `controlled-mail/confirm!` asks to disclose the verified text to those
   same people. A different room, changed readers, changed selection or
   different text requires starting over. Neither decision permits sending.

The host supplies a nonblocking lookup of a [connector grant](connector-authority.md#a-room-uses-a-connection)
for the owner and private Memory. It binds a unique revision, the pinned
Google account, permissions for Gmail reads and mailbox history, maximum
age, expiry and purge deadline. The connector must rotate the revision on
revocation or replacement, even when later restored. It must withdraw active
readers on revocation. The host checks the complete grant and roster again
during refresh and disclosure. The verifier receives the approved revision
and must resolve only that authorization at the transport.

The worker uses `mail-import/verify-gmail` with a fresh
`google-read/gmail-token-reader` bound to the authorized revision. It rechecks authority before
each request and before consuming its reply. Withdrawal stops subsequent
requests and discards late replies. It checks label membership before
fetching each raw message, on the raw response and again after the batch. Only selected IDs receive body requests.
Raw MIME can include attachments. Only the bounded text projection survives
in the verifier's current snapshot. The verification clock starts before I/O.

Each check follows [Gmail history](https://developers.google.com/workspace/gmail/api/reference/rest/v1/users.history/list)
from the previous successful cursor, or from the mailbox profile before the
first read. It requests mailbox-wide change metadata without a label filter
so a move out and back remains visible. This requires authorization to
process change metadata for **other messages** too. The worker discards each
page after inspection and keeps the next cursor only in memory alongside the
verified text. A change to unrelated mail leaves the room view unchanged.

The last page must cover the profile after the reads. An expired cursor,
ambiguous change to a selected message or incomplete scan ends access.
The pilot requests up to 16 pages of 100 records with a 2 MiB limit per
page. Exceeding that budget requires a fresh review. A
[full sync](https://developers.google.com/workspace/gmail/api/guides/sync)
cannot establish continuity after a gap.

The worker must refresh before the previous window expires. On an error,
loss of a label, changed projected message, disconnect or lapse, the authority
discards its snapshot and approvals. Before the first provider request,
the host registers the selection for withdrawal and starts its timer.
The timer runs independently of private file reads. During refresh, the
old deadline holds until the replacement has been verified.

Each verification runs on its own virtual thread. Withdrawal, disconnect,
expiry and shutdown cancel the task and interrupt a blocked read. The host
checks again before publishing. Even a worker that ignores interruption
cannot restore access. A request already sent can still reach the provider.
A fresh authority has a new authorization ID and needs a fresh decision.
Changes after the last completed scan can remain unseen until the next
refresh or expiry. Closing the mailbox clears all its published snapshots,
cursors and approvals. Reopening the organization restores the opaque room
reference only. A fresh check of the same IDs cannot revive an old path.
These checks use simulated consent and synthetic provider responses. The
[transport test](../desktop/test/is/simm/desktop/server_test.clj) interrupts
the actual HTTP reader during a stalled loopback response. Keep production
sharing disabled pending provider review and durable data purge controls. The private export file has its own retention policy.

Use the same account chooser for independent grants. Separate
[mailbox read and send permissions](https://developers.google.com/workspace/gmail/api/auth/scopes)
from Drive import and Calendar viewing. Keep external calendar events out of
the conversation index. Require review of the [Workspace data policy](https://developers.google.com/workspace/workspace-api-user-data-developer-policy)
for the actual use case, transfers, human access, retention and processors before
real data. Record explicit consent for the specific data being disclosed. Keep
sharing disabled wherever policy or account restrictions cannot be satisfied.
A standing rule for future messages is a separate, deferred decision.

**Private refresh (R13).** On a host-enabled copy the owner can
[refresh once from Settings](mail.md#refresh-from-gmail). Terminal approval
covers replacement of one private file. The host checks authority again
before the atomic rename. The Gmail exporter rechecks membership on the current
page before reusing bodies. It still makes one request per listed message.
[Briefkasten](https://github.com/replikativ/briefkasten/pull/2) now withholds
completion during sync and bounds the metadata pulled for the page. The
exporter checks raw content IDs and scopes header groups by UIDVALIDITY.
The desktop keeps a timestamp separate from the visible content revision.
These bounded personal copies cannot establish complete coverage or authorize
room reads. IMAP still uses whole-folder UID and flag sets, and both live stores
can change in place. Keep mailbox-scale indexing, recovery and purge in Briefkasten.

**Publication.** Follow [Connected sources](connected-sources.md#from-a-provider-change-to-a-room-decision).
A single source writer prepares metadata, blobs and search outside the room lock.
Publish one immutable manifest per selection only after verifying all components.
Separate the private sync position from visible content revisions. Only changes in
the authorized projection can advance its visible revision. Keep sync cursor,
subscriber position, user read position and delivery attempt separate. A repeated
notification wakes reconciliation once per committed revision and subscriber.
An empty refresh after an interrupted index must repair the missing index before
publication. Invalidate affected material immediately on removal or unverifiable
rights, even while rebuilding. A bounded sample with missing rows is never evidence
that the missing items were deleted. Read pages on demand with explicit limits,
byte budgets and eviction. No per-room copy of the mailbox or full corpus in RAM.
[Notifications can be lost](https://developers.google.com/workspace/gmail/api/guides/push).
Poll for reconciliation. Define maximum age, expiry and a purge deadline per
selection before enabling shared reads. Missing limits deny sharing. On expiry
stop serving first, then purge bodies, indexes, blobs, queued results and caches
by that deadline. If a provider requires online verification, cached age alone
is insufficient. On a disconnected replica deny shared reads by default.

**Withdrawal.** Disconnect, suspension, changed scope, membership loss, detachment
or transfer must invalidate dependent reads, draft reviews, queued actions and
subscriptions. Recheck the current authorization revision, specific path, grant
generation, account and membership epochs through delivery. Regranting never revives
old work. Invalidate cached responses, previews, downloads awaiting collection,
search results, open tabs and counts. Hide only the affected paths. Protect
unsaved local text under V3 without returning withdrawn source text. A copy already
downloaded or deliberately imported cannot be recalled. Keep controlled data out
of Git, general backup exports and peer replication until retention and deletion
can be enforced. Transfer of a room cannot transfer a personal connection.

**Agents and simulations.** No source data in ordinary room prompts, workspaces,
MCP, helpers, models or forks by default. To enable a later explicit agent grant,
extend [Run admission](../runtime/resident/is/simm/desktop/run_authority.clj)
and [discovery](../runtime/resident/is/simm/desktop/discovery.clj) together. Pin
a manifest and the entire authority ceiling, including a separately approved
processor, output audience and retention. Recheck requester, room owner and every
delegation step. The current helper handoff interprets filesystem paths. Deny
conversation delegation until an explicit handoff exists. Keep derived text,
provider context and Run records under the same restrictions or refuse the Run.
An ordinary room post is an independent disclosure. A fork can read only pinned
authorized evidence. It cannot refresh, send, consume a live cursor or inherit an
approval. Expiry stops replay. Missing information is an incomplete result.

**Simulation evidence (S7–S10).** A successful repeatability check describes the
original batch. Show current replay availability separately. Record the source,
revision and scope only for as long as allowed. If inputs expire, retain only
permitted provenance. If permission for the result itself ends, stop serving it.
Before sharing a source, test a room with file and conversation Memories together.
Exercise discovery, mounts, delegated helpers, forks, batch jobs and withdrawal
during replay. Require the file work to continue independently and reject source
access by default. Use a common action description in a simulation and a draft.
Only a fresh live decision can release an external effect.

**Private reply simulation (E9).** In an owner's [private mail Memory](mail.md#simulate-a-private-reply),
`mail/rehearse-reply!` checks the current connection, generation, copy revision,
thread and message under the desktop fence. The actor and account come from
the session and offer. A review adds one explicit recipient and plain text.
There is one temporary entry per message in that owner's cache. Only the
matching private thread projects it. The list, search, room previews, MCP and
the source copy receive no reply fields.

Each transition replaces the version. Editing retires the old review before
opening the editor. Simulation uses that exact review version as its occurrence
ID. Repeated or concurrent confirmations return the same result while it is
retained. The simulated outbox shows the local time and copy time. There is
no provider adapter, durable approval or network send. Discard removes the text
and keeps a new version to reject stale changes. A change anywhere in the
bounded copy clears all entries, even when the old bytes later return.
Disconnect, cache eviction and host restart also clear them. This private
workflow takes no room or shared selection as input.

**Private delivery (E9).** The [opt-in delivery pilot](mail.md#send-a-reviewed-reply)
uses the private review and a separate terminal decision to submit one
Gmail or SMTP reply. It grants no room or agent rights.

**Planned room action.** Use the [existing draft delivery contract](connector-authority.md#delivery-and-recovery)
for the whole lifecycle. A human edits a local versioned draft. The sender reviews the sending identity, all recipients,
content, reply target, attachment versions and destination. Only the sender may
see Bcc and the full delivery envelope.
Keep private review fields outside room cards. Changing any approved input clears
the decision even after an edit is reverted. Recheck the relevant message and
authorized conversation version at dispatch. An unrelated mailbox change need not invalidate
a draft. Show when the preflight was made. An intervening reply remains possible.

Only the designated sender can confirm in the first live version. The responsible
writer checks rights, decision and limits, then durably claims one occurrence.
Only the original positive acknowledgement permits I/O. Recovery and redelivery
cannot send. Show accepted by provider separately from delivery to recipients.
On ambiguous outcome block resending and reconcile, including after a crash or
partial SMTP acceptance. Never infer success from a matching subject. Revocation
can block future claims but cannot cancel an irreversible request already released.

## Provider checks

Use portable fields for common reads and keep the native representation in the
source. The following are compatibility fixtures, not a commitment to add every
connector. Mail is the first implementation.

| System | What the adapter must preserve | Counterexample to test |
|---|---|---|
| [Gmail labels](https://developers.google.com/workspace/gmail/api/guides/labels) and [sync](https://developers.google.com/workspace/gmail/api/guides/sync) | Account and message ID identify an item. Thread ID groups it. Verify label membership per message, including backfill and history changes. | A later reply lacks the selected label. Do not expose its sender, date, excerpt, existence or attachment. Expired history requires a scoped rebuild. |
| [IMAP](https://www.rfc-editor.org/rfc/rfc9051.html#section-2.3.1.1) and [Briefkasten](https://github.com/replikativ/briefkasten/tree/8a257b0640477c77dc9d1b910fb4dc037a35908a) | Key by account, mailbox, UIDVALIDITY and UID. Treat References and In-Reply-To as grouping evidence. Preserve uncertainty. | A reused UID after a reset cannot resolve an old link. A folder move can change identity. Never auto-retarget a draft based on a subject. |
| [JMAP Mail](https://www.rfc-editor.org/rfc/rfc8621.html#section-4) | Preserve separate Email, Thread and mailbox memberships. | Two mailboxes include the same Email. It has one identity in an authorized combined view. |
| [Slack events](https://docs.slack.dev/reference/events/message/) and [posting](https://docs.slack.dev/reference/methods/chat.postMessage/) | Key by workspace, channel and message timestamp. Keep thread parent and channel broadcast distinct. | A broadcast reply appears in two views without creating two messages or notifications. |
| [Telegram](https://core.telegram.org/bots/api#message) | Include the business connection where present. Keep chat, message, topic and direct reply separately. [Updates](https://core.telegram.org/bots/api#getting-updates) expire within 24 hours. Treat the feed as partial. | After an extended outage, show incomplete coverage. A missing event cannot establish deletion. |
| [Matrix](https://spec.matrix.org/latest/client-server-api/#threading) | Keep room and event identity, thread root and direct reply separate. Preserve edits and redactions. | A fallback link with `is_falling_back` set to true is no evidence of a direct reply. Redaction removes derived text from all projections. |
| [Gmail replies](https://developers.google.com/workspace/gmail/api/guides/threads) and [SMTP](https://www.rfc-editor.org/rfc/rfc5321.html#section-4.5.3.2.6) | Bind the sender and audience. Gmail needs the thread ID, matching subject, References and In-Reply-To. [Gmail send](https://developers.google.com/workspace/gmail/api/reference/rest/v1/users.messages/send) uses To, Cc and Bcc and returns a message. Only SMTP records per-recipient RCPT results and the final DATA response. | Lose the acknowledgement after submission. Never offer an automatic retry or label it delivered. |

## Room display and bridge behavior

Matrix's [older bridging guide](https://matrix.org/docs/older/types-of-bridging/)
uses *portal* for a room dedicated to one remote room and *plumbed* for an
existing room connected to remote rooms. That describes which rooms are linked.
Simmis also needs to say what is visible and what leaves the room.

The group is an external conversation Memory. The owner chooses the display
when attaching it and can change it for the whole room later. Each choice uses
the same reviewed selection, readers and attachment. In the Telegram rehearsal
(E11), Sam and the group are simulated.

| Display | What happens when Sam writes in Telegram | What happens when I post in Founders |
|---|---|---|
| Separate (default) | Open **Telegram · Founders group** to read the group on its own. | The room composer posts locally. |
| Interleaved | The same labeled text also appears among the latest posts in Chat. | The room composer still posts locally. |
| Mirror | Founders opens on the group. Choose **Internal chat** to return to local work. | The group has its own simulated composer. Internal chat stays in Founders. |

Interleaved is the closest fit to a plumbed room here. It describes presentation
only. Even in Mirror, forwarding a local post would require a different policy.
Never relay one attached source to another. The rehearsal shows external text
as plain text and keeps native posts, threads, drafts and agent routing separate.
Mail keeps its own Conversations view and local discussion actions (E8–E9).

### Try a simulated group

From the repository root with the [desktop prerequisites](desktop.md), run

```sh
cd desktop
clojure -M:build -m shadow.cljs.devtools.cli compile app
DVERGR_HOME="$(mktemp -d)" clojure -M:server:test -e \
  "(require '[is.simm.desktop.server-test :as tour]) (tour/try-telegram!) (shutdown-agents)"
```

1. Open the printed loopback address. Sign in as `ada@example.invalid` with
   `correct horse`. Open **Founders**. The fixture plays the group admin and
   the independent reviewer. No Telegram credentials are used.
2. Check the readers, choose **Interleaved** and click **Attach group**.
   Sam asks about Tuesday. Post a local note, then type a line as Sam in the
   terminal. Both appear in Chat with their own authors and origins.
3. Choose **Mirror**, then **Reply in Telegram** on Sam's message. Check the
   group and bot above **Simulate send**. Only the simulated group gets the
   reply. **Internal chat** still shows the local note.
4. Choose **Separate**, open the group from the room, then **Detach**. A
   blank line in the terminal closes the instance.

Each demo runs one in-memory group with a 30-minute access limit. It accepts up to
100 messages including simulated sends and 500 incoming updates including
edits. It has partial history, no recovery after restart and no durable
external drafts. Changing views can discard unsent group text. Live access is disabled by default.

### Connect a Telegram group in Room settings

For a small group, use **Mirror** to open the group first. **Internal chat**
switches back to the Simmis room. Posting there never forwards a message.
**Interleaved** also shows labeled group messages among local posts.
**Separate** puts them in their own view. Only Mirror offers sending.

This is an evaluation feature for one dedicated bot and one group per room.
Start with a test group and fictional data. The person setting it up must
administer Simmis and own an ordinary room. No room ID or terminal is needed
on the default local launcher. Use a different bot for each room. An operator
can reserve a room for a temporary Telegram reader or a public Slack channel.
You can still connect groups in the other rooms.

If you already connected a group with the single-connection desktop,
disconnect it there before upgrading. The new desktop reads only per-room
snapshots. Pair the bot again in its room after upgrading.

#### Pair the group

1. In [BotFather](https://t.me/BotFather) create a dedicated bot. Disable
   [Group Privacy](https://core.telegram.org/bots/features#privacy-mode)
   for this bot. Add it as an ordinary member of the test group. If it was
   already a member, remove it and add it again. Leave webhooks off. The
   bot receives group traffic, including messages Simmis ignores. Keep it
   out of other chats. Stop any other consumer of its updates.
2. Tell everyone what the bot can see, who will read the mirror, how to
   withdraw, the retention period and the purpose of any optional processing.
   Review [Telegram's bot terms](https://telegram.org/tos/bot-developers)
   and [content licensing terms](https://telegram.org/tos/content-licensing)
   before use. Obtain all necessary permissions. Do not use this to collect
   training data or submit other people's material.
3. In the room open **Room settings → Telegram** and choose what stays: the
   last 100 messages for a while, or [the whole history](#keep-the-history).
   Paste the token in **Telegram bot token** and choose **Connect Telegram**.
   The host checks the identity, privacy setting and webhook before polling.
4. In the room, copy the displayed command. A Telegram group administrator
   posts it as themselves within two minutes. Check the matched group ID,
   administrator, bot and readers. Within three minutes, leave **Mirror**
   selected and press **Attach group**. If you paired a [terminal reviewer](mcp.md#pair-a-local-reviewer),
   start it before attaching and type `CONNECT` there.
5. Expand **Invite participants**. Share the notice yourself, including the
   current code, with everyone in the group. Each person who wants their
   future text mirrored posts the displayed `/join@YourBot CODE` once.
   After that, ordinary messages and eligible edits appear. There is no
   backfill. Forwarded messages, anonymous senders and bots are excluded.
   Only replies to visible messages show their parent.

#### Send and withdraw

The owner can choose **Reply in Telegram** or write a new message in the
Telegram composer. Check the destination and text at **Review Telegram
message**. **Edit draft** retires the previous decision. **Send to Telegram**
posts once as the bot, visible to the entire Telegram group, including
people who never joined the mirror. A paired reviewer must also confirm
`SEND`. Drafts expire after five minutes or a restart. Check Telegram if
delivery is uncertain. Confirm that check in Simmis before composing again.
The server never retries a send automatically.

Send `/forget@YourBot` to withdraw your local rows and opt out of future
mirroring and transcription. Deleting on Telegram may leave a message in
Simmis. Copies people already made and messages sent to the group cannot
be withdrawn this way. **Detach** or **Disconnect Telegram** erases the
host's current snapshot. A changed room audience or ownership ends access.
Log out without disconnecting to leave the connection active. A failed
receiver hides the group. Check the bot and choose **Reconnect** in Room settings.
Room members see who connected the group in **Room settings**. People
outside the room do not see the connection, even if they are admins.

#### Keep the history

For the own group of a team choose **Keep the history** when you connect. It
cannot be switched on later, because people agree to it when they join:

- Everybody in the room reads it, also those who join the room later. Who
  leaves the room no longer does. The connection goes on.
- Messages stay until they are erased, also after the bot is disconnected.
  There is no backfill. It starts with each person's `/join`.
- **Earlier messages** turns the pages and **Search this group** finds text
  and names in all of them. The search of Simmis does not include it.
- `/forget@YourBot` erases everything from its sender. For somebody who can no
  longer ask the bot, search one of their messages and choose **Erase all from**.
- **Room settings → Telegram → Disconnect Telegram** removes the token and
  keeps the history. To go on enter the token of the same bot. **Erase
  history** removes all of it for everybody.
- If another person becomes the owner of the room, nobody sees the history
  until that person, who has to be an admin, chooses **Take over**.

GDPR and similar laws name no maximum. They ask for a purpose, a stated period
and erasure on request. Telegram's terms for bots ask that people expressly
agree to what stays after a bot stops. Use a time limit for groups with others.
Erasing does not reach backups of the profile. Give those an end as well.

#### Optional processing

Both options start off. Offer them only where the particular processing
is authorized. Joining alone permits neither.

- With the desktop's local file transcriber available, enable voice when
  connecting. After joining, a sender can opt in with `/voice@YourBot CODE`.
  Subsequent voice notes up to two minutes and 4 MiB can appear as labeled
  text. Simmis keeps no audio in the mirror. Missing or failed transcriptions
  leave a gap.
- An operator may configure a trusted local reply helper. Enable it when
  connecting. A sender can submit one text with `/draft@YourBot CODE TEXT`.
  Only when the owner confirms **Suggest reply** does the helper receive
  that one text. Its answer still needs the owner's send decision. Editing
  or withdrawing the source retires the suggestion. There is no general
  room agent, MCP or provider access to the mirror.

#### Ask an agent from the group

1. The owner opens **Ask an agent from Telegram** at the top of the group and
   chooses the agent. It then answers without a review of each answer.
2. Each person who wants to ask chooses **Link my Telegram account** there and
   posts the shown `/link@YourBot CODE` in the group within ten minutes. By
   that they agree that what they ask goes to an AI model.
3. Write `@YourBot` and the question, or reply to an answer.

The question appears in the room under the name of who asked, with the answer
below it, and stays there like any message of the room. The agent has the rights
of who asks, and the owner of the room pays. Others than the owner can ask only
if the settings of the agent allow it. The agent gets that one message, not the
conversation in the group. Everybody in the group reads the answer, also people
without access to the room, so do not ask there about what they should not see.

Ten questions can be open at once, and each waits up to ten minutes while the room is
busy. If Telegram does not confirm an answer, it is not sent again. The group in
Simmis lists it until the owner chooses **I checked Telegram**. Choosing another
agent ends open questions. Choosing **Nobody** also unlinks everybody. `/forget@YourBot` or **Unlink** ends asking. Neither removes earlier
questions from the room, where their authors can delete them.

#### Host and recovery

The launcher keeps a 32-byte key at
`${XDG_CONFIG_HOME:-$HOME/.config}/simmis/telegram.key` unless a credential
key is configured. Set `SIMMIS_TELEGRAM_KEY_FILE` to use a dedicated
external key. The general `SIMMIS_CREDENTIAL_KEY_FILE` takes precedence.
Protect the key separately from the desktop profile and exclude the snapshot
from backups that outlive the agreed retention. In a container the default
configuration directory is under the server's home. Mount a separate key
for independent storage. Losing the key makes the snapshot unreadable.

Each connected room has its own encrypted snapshot in the desktop
profile. Disconnecting one group leaves the others running. The connection,
consent, most recent 100 messages and pending attempt status survive restart.
A kept history adds a sealed page for each further hundred messages in
`telegram-history-<room UUID>`. With a time limit, text ages out after one hour, one day or
seven days from receipt. While stopped there is no cleanup. Old messages
are filtered before display and pruned on recovery. The participant list
is limited to 200. Telegram may omit updates during outages. Reconnecting
checks bot identity and membership again. It never proves complete history.

`SIMMIS_TELEGRAM_REPLY_AGENT` is the absolute path of an operator-trusted
executable. It receives UTF-8 plain text on standard input, returns one
plain text draft on standard output and has 30 seconds. It runs with an
empty environment and the host's OS identity. This interface provides no
process isolation. Use a trusted wrapper to enforce isolation, offline use
and deletion. Do not give untrusted programs access to this account.
Account sessions can act as the owner. Keep credentials separate from
automation and pair a reviewer for independent confirmation.

### Read a live Telegram group

This optional Linux desktop pilot gives one owner a **temporary read-only
view** in one existing room. The operator provisions a dedicated bot. The
owner starts it from that room. No bot starts on its own. The application
does not send messages, register commands, transcribe voice, give the group
to an agent or add Telegram senders to the room.

#### Configure the host

1. Set up the owner's [independent terminal reviewer](mcp.md#pair-a-local-reviewer)
   with `SIMMIS_REVIEW_SOCKET`. The configured person must manage the room.
   Keep the host identity, token file and reviewer separate from agents.
2. Use a dedicated bot from [BotFather](https://t.me/BotFather) with
   [Group Privacy](https://core.telegram.org/bots/features#privacy-mode)
   enabled. Add it as an ordinary member. Leave webhooks off. Stop any
   daemon using this bot. Polling consumes updates across **all** chats of
   that bot, including ignored messages. Never share it with another service.
3. Give the host the token in an absolute, host-owned regular file with mode
   0600 or 0400 in a private directory outside Memories, the web root and
   the repository. Keep the token out of environment settings and chat.
   The numeric prefix before the colon identifies the bot.
4. In Founders, **Copy link** on a room message. The first UUID after
   `simmis:message/` identifies the room. Replace all four example values
   below and restart the desktop. Unset this variable to disable the feature.

```sh
export SIMMIS_TELEGRAM='{:room "5253e211-a4b4-4788-a428-52d078c0a4a5" :bot 123456789 :handle "@FoundersBot" :token-file "/run/simmis/founders.token"}'
```

#### Pair and share

1. In Founders choose **Pair Telegram**. Confirm that Simmis may consume
   the bot's updates for up to 30 minutes. The host verifies the bot identity,
   privacy setting and absence of a webhook.
2. A group administrator posts the displayed `/pair@FoundersBot …` command
   in the intended group within two minutes, as themselves. Simmis checks
   the bot's membership and the sender's numeric ID against Telegram's
   [administrator list](https://core.telegram.org/bots/api#getchatadministrators).
3. Within three minutes of the match, run the reviewer in a separate terminal
   on the host. Choose **Separate**, **Interleaved** or **Mirror** and press
   **Attach group**. Check the group and bot IDs, room, readers and expiry
   on the terminal before typing `READ`. Cancel if anything looks wrong.

```sh
python3 scripts/review.py "$XDG_RUNTIME_DIR/simmis-review/review.sock"
```

4. Open **How to share**. Before sharing the prefix, tell participants the
   purpose, exact readers, expiry and withdrawal command. For example, if
   the reviewed readers are Ada and Kim, the owner could post this notice
   themselves, replacing the example prefix and time.

   > To show your own text and edits to Ada and Kim in Simmis Founders for
   > meeting planning until 15:30, start the message with
   > `/share@FoundersBot 3b70ae25 `. Ordinary chat stays out. To remove all
   > your messages from this Simmis view, send `/forget@FoundersBot`. Deleting
   > a Telegram message alone may leave it visible here. Readers can copy text.

5. Sam sends `/share@FoundersBot 3b70ae25 Wednesday works` with the current
   prefix. Only **Wednesday works** and attribution appear in the room.
   Replies refer only to other visible messages. An edit that removes the
   prefix withdraws the message if Telegram delivers the edit. The forget
   command affects only its author. It does not delete anything on Telegram.

#### Limits and withdrawal

The access window starts at pairing initiation. This is a live view in
memory. Acknowledging an update consumes it, with no durable import, restart
recovery or backfill. Only explicit shares using this attachment's new code
are eligible. Ordinary chat, forwarded posts and media are ignored. The view
holds at most 100 messages at once. At 500 accepted messages and edits the
session closes. [Telegram can drop pending updates after 24 hours](https://core.telegram.org/bots/api#getting-updates)
and does not report every deletion. Always treat history as partial.

**Detach** ends sharing. A change in the reviewed room audience or ownership,
signing out of the initiating session, expiry, a reported bot membership change,
group migration or a stopped receiver ends the view. The host discards the
messages. An opaque organizational reference can survive a crash but cannot
reopen a group. Pair again for a fresh review. If the host reports Telegram
unavailable, check the token file, group privacy, webhook and other pollers.

Before enabling a group, review [Telegram's bot terms](https://telegram.org/tos/bot-developers)
and [content licensing terms](https://telegram.org/tos/content-licensing).
Group administration alone does not establish consent for reuse. Keep
ordinary discussion, third-party material and AI processing out of this pilot.

### Further integration

The [Dvergr receiver](https://github.com/replikativ/dvergr/blob/v0.2.460/src/dvergr/channels/telegram.clj)
delivers updates in order. The host consumes a selected event after applying
it to the temporary view. The standing mirror commits a replacement snapshot before acknowledgement.
The
[pinned Dvergr adapter](https://github.com/replikativ/dvergr/blob/v0.2.460/src/dvergr/adapters/core.clj#L145)
relays the whole room via `mirror-room!`. Its `inbound!` posts as a user to
the routed agent. Keep both out of attached sources. The host checks the sender, destination and current readers at dispatch.
E13 requires a separate decision for each external message.

### Read a public Slack channel

Use a dedicated public channel whose participants expect their posts to be
shared with these room readers. The host checks the bot's access. It cannot
check each reader's Slack membership. The room owner must have permission to
redistribute these messages. Start with synthetic posts. Use a room without
a Telegram group. Other rooms can use their own channels or groups.

1. [Pair the room owner](mcp.md#pair-a-local-reviewer) on the Linux desktop.
   Use a nonpersonal room. **Copy link** on a room message gives the room
   UUID after `simmis:message/`.
2. Install a bot with just [channels:read](https://docs.slack.dev/reference/scopes/channels.read/)
   and [channels:history](https://docs.slack.dev/reference/scopes/channels.history/)
   in the intended workspace and invite it to the channel. Store its `xoxb-`
   token in a host-owned regular file, mode 0600 or 0400, outside Memories
   and the web root. Set the four values and restart the desktop.

   ```sh
   export SIMMIS_SLACK='{:room "5253e211-a4b4-4788-a428-52d078c0a4a5" :workspace "T12345678" :channel "C12345678" :token-file "/run/simmis/slack.token"}'
   ```

   To configure several channels, use an EDN vector of these maps. Give
   each one a separate room and channel. Allow for the combined API traffic
   when choosing how many channels to connect in one workspace.

3. In **Room settings** choose **Connect Slack**. The host checks [identity](https://docs.slack.dev/reference/methods/auth.test/)
   and [channel membership](https://docs.slack.dev/reference/methods/conversations.info/).
   Choose Separate, Interleaved or Mirror, then **Attach channel**. Review
   the channel and every reader in the paired terminal. Type `READ` within
   two minutes. This authorizes up to 30 minutes from the initial check.

The host replaces the visible window about every 65 seconds using the
[latest 15 entries](https://docs.slack.dev/reference/methods/conversations.history/)
from the past day. Only short top-level user text appears, with Slack user
IDs and literal formatting. Edits replace text and removed posts disappear
on refresh. Access and deletion changes can take a refresh to appear.
Private and shared channels, files, bots, thread broadcasts and
[thread replies](https://docs.slack.dev/reference/methods/conversations.replies/)
are outside this pilot. No writes to Slack. Local chat stays in Simmis.

Choose **Detach** to end the view early. A failed refresh, 90 seconds
without fresh data, a room audience change, logout or a restart also ends
access. Reconnecting requires a new review. Unset `SIMMIS_SLACK` and restart
to restore the Telegram controls.

## Build and verify in order

Each row is independently reviewable. Stop at the first unmet prerequisite.
Use offline fixtures through real operations, a restart on real stores, and a
small browser walkthrough. Follow T1–T6. No real mailbox, network or paid model
is required.

| Step | Deliverable | Acceptance gate |
|---|---|---|
| 1. Native conversations | Add a room Conversations view grouping the existing room posts by root. Use Chat, thread tabs and their current composer. | Backdate a new reply to an old root with 51 replies. Page across it once. Edits invalidate the cursor. Test deleted and inaccessible roots, Issues and proposals. Opening or refreshing starts no Run. Narrow screens preserve drafts. |
| 2. Private accounts | Connect each offered folder as a private read-only Memory. Use independent tabs and the existing browser subscription. | Overlapping IDs from two accounts stay distinct. Disconnect one during response encoding. The other remains usable. No room or tool can discover either. |
| 3a. Publication | Prove bounded publication, deletion and recovery with Briefkasten and host fixtures. Begin with Gmail for Workspace. Run IMAP identity tests independently. | Simulate missing blobs, an index crash, UID reset, label loss and expired cursor. Require a complete authorized snapshot or no result across restart. |
| 3b. Private preview | Preview a message, thread, folder or account copy with fixed or standing readers. | Test a membership change during response encoding. Exercise a retained selection with a simulated grant only. |
| 3c. Controlled access | Add separate shared selections, audience approval and exact attachment checks. Use the paired reviewer with synthetic mail until provider policy review is complete. | Test unauthorized counts, alternate file paths, MCP calls, stale links and roster or ownership changes reversed during a read. Inspect journals and receipts for protected fields. |
| 4. Discuss in a room | Attach one approved selection to Sales. Show Conversations first, then optional Chat interleaving. Add local discussion bindings and neutral roots. | Two simultaneous comments and a crash leave one root and both comments. A second room has its own discussion. A hidden reply changes nothing visible. Approving it updates the first thread. Test a forged mention and an active wiki with zero Runs or spend. Detachment leaves local posts only. |
| 5. Draft and simulate | Private text review and simulated outbox are available. Durable drafts, attachments and independently authorized agent assistance remain planned. | A changed recipient, newer relevant reply, removed attachment or expired permission invalidates approval. Forked and retried commands perform zero provider writes. |
| 5a. Group rehearsal | Attach one simulated Telegram group (E11). | Switch all three displays on one attachment. Revoke during a read. Confirm no room post, agent request or provider write from incoming text. |
| 5b. Read a live group | Offer a dedicated bot to one owner and room (E12). | Simulate Bot API calls. Verify group and administrator checks, directed text, edits, withdrawal and logout. |
| 5c. Standing group | Connect a group in Room settings, collect individual opt-ins and review each outbound Telegram message (E13). | Exercise the browser, restart, failed revalidation, withdrawal, opt-in transcription and one-message suggestions, draft edits and uncertain delivery. |
| 5d. Read a public channel | Reuse all three displays with Slack (E14). | Check public membership, reader review, edits, withdrawal, read-only Mirror and logout. |
| 6. Deliver mail | Enable Gmail first, then SMTP per adapter once the delivery contract is proven. | Race revocation against dispatch, duplicate acknowledgement, restart after claim and partial acceptance. Record each result once. An uncertain attempt never sends twice. |

When implementing each step, use E7 for native ordering, E8 for controlled reads
and E9 for discussion and delivery. E9 covers local discussion of a verified
selection, simulated private replies and the optional private delivery pilot.
E11 exercises Chat interleaving with a simulated group. E12 adds a temporary
read-only group. E13 adds a standing group and reviewed Telegram replies.
The Gmail pilot covers fixed selections from a test mailbox. Production
sharing and sending from shared drafts remain planned.

**Questions before wider use.** Should one shared selection serve multiple rooms
with identical audiences? Should prior internal notes ever be carried to a
replacement attachment? Can a processor meet the required retention policy for
agent assistance? Start with separate selections, no automatic rebinding and human
readers only. These defaults keep the audience at room granularity.
