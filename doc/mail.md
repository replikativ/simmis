# Private mail Memories

Each Gmail label, Gmail account copy or Briefkasten folder appears under **Memory**
in the sidebar. Only you can read it. Rooms, agent tools and global search have
no access. **Inbox** still tracks work in Simmis.

In **Settings → Connections**, check the address and folder, then choose
**Connect mail** for each copy you want. **Account copy** can include sent
and archived correspondence across labels. Check the scope before connecting.
Choose **Open Memory** or click the copy in the sidebar. Shift-click a
second copy to open it alongside the first.
Each tab keeps its own search and open thread. If you used the earlier Mail
pilot, reconnect the folders you want. Links from an earlier connection expire.

Search matches sender, To, subject and message text in the selected copy. Open a conversation to see messages in
date order and download small attachments. A match can come from an earlier
message in the conversation. If the visible copy changes, reopen the thread
from the list. A refresh with the same content updates **Last copied** in place.

**Disconnect mail** removes access to that copy in Simmis. Other connected
folders stay available. Suspension ends access to every copy. After restoration
the person has to reconnect each one. Previously downloaded files
remain on the device. The operator must stop any external export and remove
the copy separately to end retention on the host.

## Simulate a private reply

Open a conversation and choose **Try a private reply** under the message you
want to answer. On a copy with delivery enabled, choose **Draft a private reply**. Enter one email address and plain text. Simmis leaves **To**
blank because the copied sender may be a display name or a different address
from the intended recipient.

Choose **Review reply**. Check the sending account, original message, subject,
recipient and text. **Edit reply** cancels that review. After reviewing again,
choose **Simulate reply** to see the result under the original message.
**Clear simulation** removes it. Nothing is sent to a provider or shared with
a room. This does not check whether the address works or whether newer mail
has arrived outside this copy.

Edits you have not reviewed disappear when you leave the view. The host keeps
one reviewed reply or simulation per message in your private mail cache.
It can appear on your other signed-in devices. Any change to the copied
content clears all replies in that copy. A refresh that changes only **Last
copied** preserves them. Disconnecting, idle cache eviction or restarting the
host also clears them. Keep important text separately.

## Send a reviewed reply

This opt-in pilot can submit real messages. Start with test mailboxes.
Configure the [scheduled reader](#scheduled-private-sync) for the selection,
including the private host key and paired reviewer. Starting the schedule
is optional. Sending uses that reader to recheck one message. Add exactly
one delivery route to the offer and reconnect it.

* For a Gmail source, use `:delivery {:via :gmail :connection true}` with the
  matching [external account](external-accounts.md) sending permission.
  The read permission alone cannot send.
* For an operator-provisioned Gmail source use a separate OAuth credential file
  with the same fields as the read file and exactly `openid`, `email`
  and `https://www.googleapis.com/auth/gmail.send`. Use
  `:delivery {:via :gmail :credential-file "/run/simmis/mail-send.edn"}`.
  Use distinct clients for the two grants. The Google account has to match
  for both. Simmis submits a [MIME reply](https://developers.google.com/workspace/gmail/api/guides/sending)
  with the original [thread and subject](https://developers.google.com/workspace/gmail/api/guides/threads).
* For a submission server supporting implicit TLS, use
  `:delivery {:via :smtp :host "smtp.example.org" :port 465 :credential-file "/run/simmis/smtp.edn"}`.
  The private file contains `{:username "…" :password "…"}`. Use a dedicated
  account authorized to submit as the configured address. The operator
  chooses the server. The host checks its TLS certificate and hostname and requires authentication.

Choose **Draft a private reply** on one original. Enter one recipient
and the plain text. Choose **Review reply**. Simulation remains available.
To send, start the paired reviewer and choose the terminal confirmation
button. Verify the account, service, original, subject, recipient and
text in the terminal. It can retain them in scrollback. Type `SEND`
once. The host checks the original against Gmail or the local Briefkasten
snapshot. A missing or unsupported Message-ID, changed content or moved
message can prevent submission. For Gmail, even with SMTP delivery, the
original must be the unique latest message by Gmail time across the whole
thread. If that check fails, open the thread in Gmail, refresh the private
copy and review the latest message. Mail can still arrive after the check.
The recipient receives the original Message-ID as the only
reply reference. There are no attachments, Cc or Bcc.

Check **Settings → Connections → Mail** if the result is unclear.
Acceptance means the provider took the message. A lost acknowledgement
or restart after claiming a send leaves the outcome uncertain. Check the
provider and sent mail independently before choosing **Acknowledge in
terminal** and typing `CHECKED`. This allows a new draft. There is no
automatic retry. The host keeps the latest encrypted attempt ID, time,
transport and status per owner and sender address, without a body or recipient.
Keep these records with the same key when moving hosts.

## Preview mail for a room

From the unfiltered list, choose **Preview folder copy for a room** or
**Preview account copy for a room**. Clear a search to see this option.
The preview includes only the current bounded copy. **Partial copy** means
messages may be missing.

To narrow the selection, open a conversation. Choose **Preview this message for a room** under
one message. For several messages, **Preview thread for a room** shows
everything in that conversation in the current copy, even when only one
message matched your search. Check the quoted text for earlier correspondence.
Attachments and later replies are excluded.

Choose a room you own to see who could read the selection today. The default
is a fixed list. A change of membership would require another review. For
a team inbox, try **Follow room membership**. New members would see the
selected history and departing members would lose access. Choosing another
room resets this option. Neither choice includes future messages.

Only you can see the preview. Nothing is shared or saved in the room.
The [Gmail sharing pilot](#share-a-gmail-selection) requires a separate decision.

With a [paired Linux terminal](mcp.md#pair-a-local-reviewer), start the
reviewer and choose **Rehearse confirmation** in the preview. This displays
the selected mail, including quoted text, and the current readers in your
terminal. They may remain in scrollback. Check the selection and whether
later members would see the history. Type `REHEARSE` to finish or press
Enter to decline. A rehearsal grants no rights, creates no reusable approval
and sends no mail. A changed preview needs a fresh rehearsal.

## Scheduled private sync

For synthetic mail, choose **Start mail sync** on a connected copy under
**Settings → Connections → Mail**. Confirm the selection with `SYNC` on
your [paired terminal](mcp.md#pair-a-local-reviewer). The host refreshes
the bounded window immediately and then every 15 minutes for seven days,
including while you are signed out. A restart resumes the remaining time.
The next scheduled run retries a failed read. Check the last successful
update and partial-copy indicator. **Stop sync** cancels further updates.
Disconnecting also ends the schedule. Neither action erases the plaintext
copy. The operator must remove that file separately.

The operator sets `SIMMIS_CREDENTIAL_KEY_FILE` for the encrypted schedule
and configures the paired reviewer. Keep the same host key across restarts.
For an existing Telegram installation, point this variable at the existing
32-byte Telegram key. A different key takes precedence and locks the old
mirror. See the key setup in the
[Telegram guide](conversation-memories.md#connect-a-telegram-group).
Add one of these fields to an offer in `SIMMIS_MAIL_SOURCES`, then restart
and reconnect. Use one dedicated output per selection.

* For Gmail with a matching [external account](external-accounts.md), add
  `:sync {:connection true}`. Connect the read permission before starting
  sync. The address and verified account ID must match this copy.
* For operator-provisioned Gmail add `:sync {:credential-file "/run/simmis/mail-read.edn"}`.
  Use a host-owned private file (0600 or 0400) outside the repository,
  web root and Memories with `{:client-id "…" :client-secret "…" :refresh-token "…"}`.
  Provision a dedicated [offline grant](https://developers.google.com/identity/protocols/oauth2/web-server#offline)
  with exactly `openid`, `email` and `https://www.googleapis.com/auth/gmail.readonly`.
  The host verifies the account key and primary address each time.
  Ending temporary Google checks leaves this separate grant alone.
* For Briefkasten add `:sync {:name "sales" :directory "/srv/briefkasten/sales"}`.
  The host reads the existing local account and checks the folder copy.
  Use a separate consistent snapshot of the database and blobs with the
  mirror writer stopped. Stop the schedule before replacing that snapshot.
  For a continuously running IMAP writer, publish completed copies through
  the external exporter instead.

Use the [same limits and data-use precautions](#google-workspace-or-gmail)
as for manual refresh. The scheduled reader never sends mail or publishes
messages to a room.

## Choose the size of a private copy

The default is 50 messages. For a larger private copy, add `:window 150`, for example,
alongside `:refresh true` or `:sync` on the offer in `SIMMIS_MAIL_SOURCES`.
The value can be any integer from 50 to 200. Keep the file dedicated to this
offer. Changing the value requires reconnecting and approving a new schedule.
The paired terminal shows the limit. The file still has a 4 MiB budget and
a refresh still has two minutes. Large messages or slow connections may
require a smaller window. A room review can still cover at most 50 messages.
Select a shorter thread or one message if necessary.

A configured Gmail window reads [mailbox history](https://developers.google.com/workspace/gmail/api/reference/rest/v1/users.history/list)
including change metadata outside the chosen label. It lists the current
selection in pages, fetches new bodies, and checks the current labels of
changed messages before using cached text. It saves the history position
in the private file alongside the copy. If the position expires or the
history exceeds the refresh budget, it checks each cached message again.
An incomplete or failed request leaves the old file in place. This recovery
applies only to the private copy. A controlled room selection still closes
when it loses history.

For Briefkasten, the scheduled reader requests a larger page from the same
local mirror. The standalone export commands still use 50 messages.

## Refresh from Gmail

**Development pilot for synthetic mail.** The operator can enable this per
copy. Use the [Google setup](#operator-setup-for-the-pilot) and add
`:refresh true` to the intended Gmail entry in `SIMMIS_MAIL_SOURCES`.
Use a dedicated path in a private directory. Stop any scheduled exporter for
that path. Changing this setting creates a new offer, so reconnect the copy.
Leave the option out for files maintained only by the external exporter.

1. In **Settings → Connections → Mail**, connect the copy. Choose **Enable
   Google checks**, then **Continue to Google**. Use the account that
   supplied the original copy. Return to Settings after sign-in.
2. Start the [paired terminal reviewer](mcp.md#pair-a-local-reviewer).
   Choose **Refresh from Gmail**. Check the address and label or account
   scope. Type `REFRESH` to approve one replacement or press Enter to decline.
3. Check the count and any **partial copy** notice. **Open Memory** shows the
   latest copy. A refresh can remove older messages from the window. It
   leaves Gmail itself unchanged.

The host reads up to the approved number of messages, including small
attachments. It has two minutes after approval to publish the new file.
Ending Google access or disconnecting before publication keeps the old
file. If the browser loses the response, check **Last copied** before
trying again. The plaintext file survives logout, grant expiry and
disconnect until the operator removes it. This one-time approval grants no scheduled access, room sharing or sending.

## Check a selection with Google

**Development pilot for synthetic mail.** This checks a preview against
Gmail. Start with a [private Gmail copy](#google-workspace-or-gmail) and a
[paired terminal](mcp.md#pair-a-local-reviewer). Google checks neither
create nor update that file. A check also leaves the room unchanged.

1. In **Settings → Connections**, connect the copy. Choose **Enable Google
   checks**, then **Continue to Google**. In the new tab, select the exact
   account used for the copy. Google grants read access across the mailbox,
   even for one label. Simmis checks your verified primary address, account
   identity and Gmail profile before enabling checks.
2. Return to Simmis and open that Memory. Preview a message, thread or copy
   for a room you own. Leave **Follow room membership** off.
3. Start the paired reviewer and choose **Check selection with Google**.
   Compare the text, room and readers in your terminal. Type `VERIFY` to
   allow one check, or press Enter to decline. **Rehearse confirmation**
   remains a separate local exercise.
4. Check the result in the preview. A match applies to that check only.
   A mismatch, an incomplete history or a failed request cannot produce
   a match. Review the copy again before retrying.

Verification reads the selected raw messages, which can include attachments,
and mailbox-wide change metadata, including changes to unrelated mail.
The host compares text, grouping and selection membership. It discards the
verification result's text and history cursor immediately after the check.
A check has at most one minute. The terminal can keep scrollback.
No mail is sent. No room, agent or external client receives the result.

**End Google access in Simmis** removes the temporary grant locally.
Disconnecting the Memory, signing out of the initiating session, suspension,
host restart and expiry also end it. The host keeps the token only in
memory for up to 15 minutes and never requests offline access. You can also
[remove access at Google](https://myaccount.google.com/connections).
Local disconnect leaves the Google project's other grants alone. The
private file has its own [retention and removal steps](#private-mail-memories).

### Share a Gmail selection

**Synthetic mail only.** Use a dedicated test mailbox and test room. The
operator enables this per Gmail offer with `:share true` in
`SIMMIS_MAIL_SOURCES`. Leave it out to disable sharing. A private file
alone cannot supply current Google authorization. Briefkasten copies,
whole folders, whole accounts and future room members remain preview only.

1. [Enable Google checks](#check-a-selection-with-google). In the private
   Memory, preview one message or the current messages of a thread for a
   room you own. Check the quoted text, any missing content and the reader
   list. Leave **Follow room membership** off.
2. Start the [paired reviewer](mcp.md#pair-a-local-reviewer) once. Choose
   **Review sharing with this room**. Type `VERIFY` to check the text with
   Google. Wait for the second prompt. Check the verified text and readers
   again. Type `SHARE` before the check expires or press Enter to decline.
   If the check fails, stop the reviewer and start again with a fresh preview.
3. In the room, open **Conversations → Shared mail**. Choose **Remove from
   room** to withdraw that selection. If the browser lost the response,
   check this list before repeating the request.

Readers can copy the text. **Discuss** starts a separate room thread. Its
comments remain after withdrawal and follow ordinary room rules, including
agent access. The source text stays out of agent context and external chats.
No reply is sent. Terminal scrollback and the original private file can remain.

Simmis checks each selection again about every 30 seconds. The previous
check is valid for at most one minute from its start. Provider changes can
take that long to appear. A failed check closes that selection. Removing one
message from Gmail leaves unrelated selections available. A rejected Google
grant ends all selections using it. Access also ends when room membership
changes, either initiating session ends or you end Google access.
The temporary Google grant lasts at most 15 minutes in total. Reconnecting
or restarting requires fresh decisions.

### Suggest a reply together

**Test mail only.** Open **Conversations → Shared mail** in the room.
Under the message you want to answer, choose **Suggest a reply**. Write
plain text and choose **Save suggestion**. Everyone with access to the
selection sees the wording and last editor. They can edit or discard it.
There is one suggestion per selection. Discard it before switching targets.
Access ending or restarting the host clears it. Room comments remain separate.

If [delivery is configured](#send-a-reviewed-reply) for the Gmail offer,
the mailbox owner can choose **Review privately**. Check for later messages
in the original mailbox. The selection excludes new replies. Start the paired
reviewer and enter one recipient. **Confirm send in terminal** opens a
separate decision about a **real email**. Verify the room, wording, original,
sender, recipient and delivery route before typing `SEND`. Edits or access
loss before the host claims the send cancel the approval. The same Gmail
thread check applies here. Sharing the latest message requires a separate
decision. The room never receives new messages through this check.

Once claimed, the suggestion disappears. This does not prove delivery.
Only the sender sees the result. If uncertain, check **Settings →
Connections → Mail** and your sent mail before taking any further action.

### Operator setup for the pilot

Use a dedicated Google web application client and test account. Enable Gmail
and register exactly `https://<your-simmis-host>/google/callback` for the
[web server flow](https://developers.google.com/identity/protocols/oauth2/web-server).
Set `SIMMIS_URL` to that HTTPS origin. Preserve the public Host header.
Exclude callback queries, cookies and credentials from proxy logs and traces.
Set `SIMMIS_GMAIL_OAUTH_FILE` to the absolute path of a private EDN file
outside the web root, repository and Memories, readable only by the host
user. It contains `{:client-id "…" :client-secret "…"}`. Start with
`scripts/desktop.sh`, which adds the optional `:mail` dependencies when
configured. Only the person configured with `SIMMIS_REVIEW_SOCKET` sees
this option on their connected Gmail copies.

The client requests exactly `openid`, `email` and
`https://www.googleapis.com/auth/gmail.readonly`. Google classifies
[Gmail read access](https://developers.google.com/workspace/gmail/api/auth/scopes)
as restricted. Review consent, verification, retention and
[Workspace data use](https://developers.google.com/workspace/workspace-api-user-data-developer-policy)
before any live deployment. The offline copy still has the limitations below.

## Prepare one copy

The operator and mailbox owner should agree on the account, selection,
attachments, update frequency and retention before exporting. The optional
exporter runs separately from the desktop. It writes a plaintext JSON file.
Use a private directory outside the repository, Memories and web root.
The examples assume Linux and the same OS user for export and serving.

From the repository root, run the following setup and choose one source.

```sh
cd desktop
install -d -m 700 /srv/simmis-mail/ada
```

### Google Workspace or Gmail

**Development pilot.** Use synthetic mail for the file-based examples below.
Google's [Workspace policy](https://developers.google.com/workspace/workspace-api-user-data-developer-policy)
excludes apps whose purpose is manual or one-time email export. It lists
mail clients and email productivity features as eligible uses. Before a live
deployment, review the application, account type, consent and retention
against that policy. The file exporter does not enforce provider cache
lifetimes or erase files on disconnect.

Supply a short-lived Google access token in a private file outside the desktop
and the output directory. Request `openid profile email` for
[Google UserInfo](https://developers.google.com/identity/openid-connect/openid-connect)
and `https://www.googleapis.com/auth/gmail.readonly` for
[reading Gmail](https://developers.google.com/workspace/gmail/api/auth/scopes).
The Gmail permission covers the mailbox even if the exporter selects one label.

Use the primary mailbox address and a Google label ID such as `INBOX` or
`Label_42`. Before loading any old messages and again before publishing, the
exporter checks that Google's verified email and the [Gmail profile](https://developers.google.com/workspace/gmail/api/reference/rest/v1/users/getProfile)
both match that address. It derives a stable account key from Google's issuer
and subject. A different Google account with the same address cannot reuse the
previous copy. Each fetched message must still carry the requested label.

**Existing Gmail copies need a fresh export.** Stop the old export job and
disconnect the old offer. Obtain a token with the above scopes, export to
a new file and configure the account key below. Restart the desktop and
connect the new offer. Apply the agreed retention policy to the old file.
Briefkasten setup is unchanged.

Each run lists the current first page again. For a message in the previous
copy the exporter requests [minimal metadata](https://developers.google.com/workspace/gmail/api/guides/sync)
and rechecks the ID, label and thread before reusing the local body. New
messages need a raw download. A message outside this page disappears from
the copy even if it still exists in the mailbox. Use one trusted output file
per selection. To rebuild from scratch, take the old copy out of service first.

```sh
clojure -M:mail -m is.simm.desktop.mail-import gmail \
  ada@example.org INBOX /run/secrets/ada-gmail-token /srv/simmis-mail/ada/inbox.json
```

### Gmail account copy

The same [pilot limits](#google-workspace-or-gmail) apply here.
For a separate copy across Gmail labels, explicitly choose the account export
and give it its own file. This can include sent and archived mail. The exporter
excludes drafts, spam and trash, checks each message again before reuse and
keeps the same 50-message and 4 MiB bounds. It cannot backfill an entire
mailbox. A missing label never requests an account copy.

```sh
clojure -M:mail -m is.simm.desktop.mail-import gmail-account \
  ada@example.org --all-mail /run/secrets/ada-gmail-token /srv/simmis-mail/ada/account.json
```

### Other IMAP services through Briefkasten

First sync the chosen folder using [Briefkasten](https://github.com/replikativ/briefkasten).
Run the exporter while the mirror writer is stopped. Pass the account key without
the leading colon, the exact folder name and the account's `:data-path` containing
`datahike/` and `blobs/`. The exporter reads the account address and last folder
sync time from that database. It needs no IMAP credentials. Run the writer
with the [Briefkasten revision used by the exporter](https://github.com/replikativ/briefkasten/commit/717bbffeba9d46f721bb411d02e5a6420b4b178b)
or a release containing that change. Complete a successful sync before exporting.
The previous writer cannot signal an interrupted refresh reliably. Use the
default local blob store. Pending indexing, missing completion metadata or a
missing or corrupt selected raw message within the size limit stops export.
After a mailbox reset, old thread links cannot open a reused Message-ID.

```sh
clojure -M:mail -m is.simm.desktop.mail-import briefkasten \
  work INBOX /srv/briefkasten/work /srv/simmis-mail/ada/inbox.json
```

## Offer the copy to its owner

Have the person open **Settings → Person ID**. Map that Simmis ID to a vector of
copies, even for one folder. Each entry specifies the provider, mailbox address,
scope and absolute path. Supply either `:folder` or, for a Gmail account
copy, `:account true`. Offer each provider, address and scope combination
once. Use separate output files for different scopes.
For each Gmail offer, inspect the first export from the intended account.
Copy its `google-account` value into the configuration. For example, this
prints just the key.

```sh
jq -er '."google-account"' /srv/simmis-mail/ada/inbox.json
```

Keep this value fixed across refreshes. Label and account copies from the
same Google account have the same key but separate connections. If a key
changes, check which account supplied the token before replacing an offer.
The key identifies the source and grants no access by itself.

For a Briefkasten copy use `"briefkasten"` as the provider and omit the key.
Set the following on the desktop server and restart it. Replace the example
IDs and paths. An unset variable disables the mail connector.

```sh
export SIMMIS_MAIL_SOURCES='{"1a27c604-4b33-42aa-b4cc-3730e9a0d5fb"
  [{:provider "gmail" :address "ada@example.org" :folder "INBOX"
    :google-account "e1d38e11-85ca-4c85-bc50-b96c1666a4f8"
    :file "/srv/simmis-mail/ada/inbox.json"}
   {:provider "gmail" :address "ada@example.org" :account true
    :google-account "e1d38e11-85ca-4c85-bc50-b96c1666a4f8"
    :file "/srv/simmis-mail/ada/account.json"}
   {:provider "briefkasten" :address "sales@example.org" :folder "Orders"
    :file "/srv/simmis-mail/ada/orders.json"}]}'
```

Re-run the export to refresh, manually or from an operator-managed timer.
A second export to the same path fails while the first holds the adjacent
`.lock` file. Leave this file in place. The exporter replaces the JSON atomically.
A failed export leaves the previous private copy in place. Revoking the
Google token stops future refreshes. It does not erase a local copy. Check **Last copied** for
its age. The desktop checks recently opened copies every 30 seconds.
It drops each idle copy from memory after two minutes at the next check.
A missing, invalid or mismatched copy makes that folder unavailable on refresh.
Reading the file never contacts the provider. Google sign-in, verification
and [manual refresh](#refresh-from-gmail) are explicit actions. Disconnecting
ends access to this copy and any temporary Google grant. The operator can still read the files on the host.

## What the copy includes

* Up to 4 MiB of JSON and [the approved message limit](#choose-the-size-of-a-private-copy). By default Gmail uses the first page of
  [messages for the selected scope](https://developers.google.com/workspace/gmail/api/reference/rest/v1/users.messages/list).
  Briefkasten uses its date-ordered folder listing and skips deleted messages.
  It scans folder membership and keeps only the leading sort keys and requested rows.
* Gmail groups by thread ID. Briefkasten uses the first message ID in References,
  then In-Reply-To or Message-ID. Missing headers can split conversations.
* Messages over 4 MiB of raw MIME or unreadable messages can be skipped.
  Text is limited to 32,768 characters. HTML is converted to text without loading
  remote content. The first plain text part takes precedence.
* Up to 32 attachment names per message and 512 KiB total attachment data per
  message. Larger files remain in the original mailbox. Treat downloads as untrusted.
  Partial copies and incomplete messages are marked in the view.

Reading a mail Memory never changes read flags, replies or sends. See the
[connected sources design](connected-sources.md) for proposed room workflows.
