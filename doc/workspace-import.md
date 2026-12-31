# Google Workspace pilot

Use test data and review [Workspace policy](https://developers.google.com/workspace/workspace-api-user-data-developer-policy)
and verification requirements before using real accounts.

## Personal calendars

Enable [calendar access](external-accounts.md) for the instance. Each person
chooses which primary and additional calendars to show privately in
[My assistants](desktop.md#calendar). No room configuration is needed.
The team calendar settings below apply only to shared calendars.

## A calendar for a room

A room can show several secondary team calendars. Everyone who can read that room,
including future members and full-account integrations, can see the projection.
Use a dedicated identity. [Calendar permissions](https://developers.google.com/workspace/calendar/api/auth)
such as `calendar.events.readonly` can cover more than the selected calendar.

Set the desktop host environment variable `SIMMIS_ROOM_CALENDARS` to an EDN map.
Each room UUID maps public labels to calendar settings. Readers see these
labels. Keep private identifiers out of them. Replace the example IDs and
connection details with real values.
Restart to change or remove a selection. Unset the variable to disable all polling.

### Share through a connected account

Offer [calendar access](external-accounts.md) with `:permission :calendar-read`
to the room owner. Use that person's ID and primary address below. The Google
adapter accepts secondary calendar IDs ending in `@group.calendar.google.com`.

```clojure
{"5253e211-a4b4-4788-a428-52d078c0a4a5"
 {"Planning" {:calendar "team-calendar-id@group.calendar.google.com"
              :connection {:person "00000000-0000-0000-0000-000000000001"
                           :provider :google :address "ada@example.invalid"}
              :titles? true
              :room-calls? true}
  "On call" {:calendar "rota-id@group.calendar.google.com"
             :connection {:person "00000000-0000-0000-0000-000000000001"
                          :provider :google :address "ada@example.invalid"}}}}
```

Connect in **Personal settings → Connections → External accounts**. No events
are shared yet. In **Room settings → Team calendar**, choose **Share calendar
in Timelines** for each calendar. Check its account, calendar, public label, fields and audience on the paired
terminal. Type `SHARE` only if everyone who can read the room now or later
should see the schedule.

Sharing continues after sign-out. **Stop sharing calendar** ends that share without
disconnecting the account. Changing owners, removing or replacing the permission,
or restarting the host also ends sharing. A new approval is then required.

### Operator-managed alternative

For an operator-managed calendar replace the entire `:connection` entry with
`:token-file "/run/simmis/team-calendar.access"`. This explicitly starts polling
at host startup without a room review. Only the operator or service should have
access to this short-lived OAuth token file. Keep it outside Memories and working
copies and rotate it externally. The same file precautions apply to Drive below.

### Read the schedule

Open **Timelines** and choose all rooms, a subset or one room. Week and Month show counts and open a day. The
host refreshes every five minutes, fetching [expanded events](https://developers.google.com/workspace/calendar/api/v3/reference/events/list)
for 31 past days, today and 90 future days. The grid starts in UTC. Choose your local zone beside **Today**. Timed events also
show local time when it differs. An [event](https://developers.google.com/workspace/calendar/api/v3/reference/events)
needs an offset or a named zone that identifies one instant. All-day end dates
are exclusive. Up to 20 pages of 250 events are read. A failed refresh or a
snapshot older than ten minutes stops serving events. A period shows at most
200 entries and indicates partial coverage. No events from the connected calendar enter the room journal.
Entries people add in Simmis through a [chat suggestion](desktop.md#add-an-event-from-chat)
stay in the room journal. A team check includes both sources. A room entry
does not write back to Google.

Ask a room assistant “Find a 45-minute gap in the team calendars between
9 am and noon Pacific on January 4.” Its `simmis_calendar_gaps` tool checks up
to 24 hours with explicit offsets. For a week, try “Find 45 minutes between
9 and noon Vancouver time next week.” Working hours use a named time zone and
cover up to seven dates, Monday through Friday by default. Every listed event
blocks time. All-day dates use the working hours zone, or UTC for a single
interval. Missing or partial coverage gives no answer.
Only the gaps and observation time reach the assistant. Replies can remain in room
history after sharing stops. Personal calendars stay private. Check with the people
involved before booking.

Both flags default to false. Events show as **Busy** unless titles are enabled.
Private or confidential events always show as busy. With room calls enabled,
set the event location to exactly `Simmis` to display **Join room call** on a
host with [Jitsi configured](desktop.md). It opens the existing room call.
Invitations cannot redirect participants or start recording. People still
choose whether to request transcription. Jigasi delivers transcripts to actual
calls. There is no automatic match to a calendar event or outbound calendar edit.

### Check a Workspace connection

1. Use a test room and a dedicated team calendar. Confirm another room shows no events.
2. Add a timed series, move one occurrence and cancel another. After refresh,
   check both the UTC date and your local time in Week.
3. Add a two-day all-day event and a private event. Check the two day cells,
   one agenda entry for the multi-day event, and **Busy** for the private event.
4. Stop sharing and reopen the room calendar. The room history remains available
   without the team schedule.

## Copy Drive files for independent versioning

A copy can persist in Memory history after Google access is lost. Use it only
with approval for independent retention and sharing. For a private view that follows the
source, use a [private file mirror](#private-file-mirrors) instead.

### Copy through a connected account

Create a standalone file Memory in Simmis. Use one you own with no room
attachments or hidden files. Find its ID in Memory settings. Have the host
offer [Drive read access](external-accounts.md) with `:permission :drive-read`.
Set `SIMMIS_FILE_IMPORTS` to an EDN vector like the one below and restart the
host. Replace the person ID, account address, folder ID and Memory ID.

```clojure
[{:label "Operations"
  :connection {:person "00000000-0000-0000-0000-000000000001"
               :provider :google :address "ada@example.invalid"}
  :selection {:folders ["FOLDER_ID"]}
  :memory "00000000-0000-0000-0000-000000000002"}]
```

1. In **Personal settings → Connections**, connect the account for reading
   Drive. Under **File imports**, check the source and destination.
2. Choose **Preview import**. This scans metadata and shows how many files
   can be copied, how many were skipped and the maximum total size.
3. Pick a batch starting at 1. Choose **Review and copy to draft**. On the
   paired terminal, check the account, selection, destination, file names,
   versions and paths. Type `COPY` only if Simmis may retain them independently.
4. **Open import draft** to inspect the changes. Propose and accept through
   ordinary Memory review or discard the draft. Preview again for another batch.

A batch fits in memory during draft creation. It holds at most 25 files and
16 MiB in total, counting exports at their maximum size. One import runs at
a time per host. Each request has a five-minute budget including review.
Use smaller selections for slow or frequently changing trees. If a request
is interrupted, check your drafts before trying again.

No metadata manifest is added to the Memory. Files use the stable paths
described below. Repeating a copy can propose replacements. Renames and
deletions never remove an earlier file. Attaching the destination to a room
stops further imports. Later readers may see copies you publish. Nothing
is sent back to Drive.

### Stage through an operator token file

Run from `desktop`. Preview names and identifiers privately before fetching bytes.

```sh
umask 077
clojure -M:server -m is.simm.desktop.drive-import /private/drive.access \
  '{:folders ["FOLDER_ID"]}' > /private/preview.edn
```

Both methods use the same selection formats.

| Selection | Scope |
|---|---|
| `{:files ["ID_A" "ID_B"]}` | Only named files |
| `{:folders ["ID_A" "ID_B"]}` | Nonoverlapping folder trees |
| `{:my-drive true}` | Files reachable below the user's My Drive root |
| `{:shared-drive "DRIVE_ID"}` | One explicitly selected shared drive |

Choose exactly one mode. My Drive excludes unrelated shared drives and loose
files shared with you. Shortcuts are never followed. Only objects visible to
the credential can appear. A narrow [drive.file grant](https://developers.google.com/workspace/drive/api/guides/api-specific-auth)
cannot establish full folder coverage. Whole-tree imports need appropriate
access such as `drive.readonly`, a restricted scope. The operator token file workflow does not verify
account identity or OAuth coverage. Keep the same identity throughout.

Inspect `:skipped`, `:max-bytes` and each proposed batch. Supply the preview's
`:revision`, a zero-based batch and a new directory for an approved copy.

```sh
clojure -M:server -m is.simm.desktop.drive-import /private/drive.access \
  '{:folders ["FOLDER_ID"]}' REVISION 0 /private/review-0
```

The tool re-lists the selection, checks version and copying permissions on both
sides of each download and re-lists before exposing the staged directory.
Changes, incomplete listings and failed downloads stop the batch. Google
does not provide a transaction across this scan. Each private batch manifest
maps paths to source IDs, versions, names and parent folders. Files live
directly under `Drive/` with a stable ID in each path to avoid
name collisions. The manifest preserves the folder hierarchy. A later
reviewed import can update the same path when the name is unchanged.
Review metadata before sharing it.

[Docs, Sheets and Slides export](https://developers.google.com/workspace/drive/api/guides/manage-downloads)
as DOCX, XLSX and PPTX. Exports can lose Google-specific behavior, comments
and history. Simmis validates Office files up to 4 MiB. Other files have a
16 MiB limit. Exports count at their maximum. Oversized exports stop a batch.
Known oversized files, restricted copies and unsupported types appear as skipped.

Copy approved files into a clean checkout of a private Memory. Use a [branch
proposal](git.md) to review the import. Push each batch separately. Several
batches can share one proposal if they fit the changed file and object limits.
The command never pushes or merges. Repeat for later versions.
Review renames and removals explicitly. Existing copies remain until changed
in Simmis. Remove local staging data according to your retention agreement.

Each batch allows 500 files and three quarters of the incoming Git pack
budget, 384 MiB by default. Set `SIMMIS_GIT_PACK_MIB` to match the host
when previewing and staging. A different budget requires a fresh preview.
Files larger than the batch target appear as skipped. Staging reads one
file at a time. This leaves headroom without guaranteeing Git pack size.
Inventory in memory is bounded to 25,000 nodes, 200 selected roots and 100
levels. Choose smaller trees if changes frequently interrupt a complete scan.

## Private file mirrors

### Choose a private mirror in Settings

When the host enables [Drive selection](external-accounts.md#let-a-person-choose-drive-accounts-and-folders),
you can add mirrors without changing the host configuration.

1. Go to **Personal settings → Connections**. If you already connected an
   account, open **Add account or permission**. Enter the exact primary address
   and confirm with your Simmis password or paired terminal. Choose
   the **Add** button for your provider and complete sign-in with the provider.
2. Under that account, select **Choose a drive or folder**. Open **My Drive**,
   a shared drive, **OneDrive** or **Dropbox**. Use **Show next page** for more results. Open a
   folder to narrow the selection. The picker lists drive and folder names.
3. Give this location a recognizable name and choose **Save private mirror**.
   This includes subfolders. Saving leaves the files at the source until
   you [approve a refresh](#refresh-a-private-mirror). Choose a small folder
   first to stay within the [refresh limits](#refresh-and-retention).
4. Repeat for another location or account. Each permission can have up to
   64 personal mirrors. **Manage mirror → Remove mirror** closes one mirror.
   Check the account and permission before confirming **Disconnect here**.
   Disconnecting closes all mirrors on that permission and forgets
   personal selections. Both leave encrypted history on the host. Selecting
   the same location again starts a new history.

### Refresh a private mirror

1. Connect the account in **Personal settings → Connections**. Under
   **Private file mirrors**, choose **Refresh private mirror**.
2. Check the account and selection. Enter your Simmis password for one
   refresh. If paired, type `MIRROR` on your terminal instead. Each refresh
   keeps encrypted versions on the host, including files later deleted at
   the source.
3. Files with unresolved changes appear first. Filter the list by folder
   or file name, for example `plans/meeting`. Skipped items include a reason.
   Select a file to preview up to 8,192 characters of plain text. Longer
   texts show a **Partial preview** warning. Other files
   show their size. Filtering only searches this list and keeps its original
   one-minute expiry. Leaving Settings clears the preview and filter. Refresh
   again to reopen the list or see source changes.

### Schedule private refreshes

Under a saved mirror, open **Schedule private refreshes**. Confirm with
your password or paired terminal. The first check is due immediately.
The host then checks every 15 minutes for seven days, including after
you sign out or restart the host. Settings shows the next check, expiry
and last successful refresh. A failed attempt leaves the published
version unchanged. Two different mirrors can refresh in the background
at once. Additional checks wait for capacity. If the host loses access to
stored approvals, it pauses scheduling and retries the read after 30 seconds.
Check Settings again to confirm a start or stop after a storage error.

Choose **Stop scheduled refresh** to cancel, including during a download.
Disconnecting the account or removing the mirror ends the schedule.
A new version stays private until you review it for a room.

### When a mirror needs attention

Choose **Check sync** in the tab bar to go to the first affected mirror
in Personal settings. The number counts mirrors, so several conflicting
files in one location count once. Opening Settings does not contact the
provider. Choose **Refresh private mirror** to review current versions.
If an upload could not be verified, refresh before deciding whether to
try again. A manual upload stays visible until Simmis verifies it or you
resolve the difference.

One failed scheduled refresh appears on the mirror. After two consecutive
failures, **Check sync** also appears in the tab bar. A successful scheduled
check clears that warning. Other unresolved problems remain visible.

### Multiple drives and accounts

For example, add your work and consulting accounts in Settings. Choose
**My Drive** and a shared drive under work, then choose **Invoices** under
consulting. Each location refreshes independently. Even if both accounts
can access the same drive, each keeps its own history. Disconnecting work
closes both work mirrors. Consulting remains available.

### Refresh and retention

Each refresh checks the [Drive change feed](https://developers.google.com/workspace/drive/api/guides/manage-changes),
lists current metadata, fetches only new or changed files, then checks the
feed again. A move outside the selection or deletion removes the file from
the current view. Lost access to a selected root can stop the entire refresh.
A failed refresh leaves the previous revision in storage. Every preview needs
a matching current revision and a fresh provider check. A provider scan is
not a transaction. Changes can take time to appear in the provider's API.

After an interruption, choose **Refresh private mirror** again or let the
next scheduled check run. Simmis asks the provider for the current selection
again. It can reuse complete encrypted files from the same mirror and grant
when their revisions and formats still match. Partial files start over.
No one can preview an unfinished version. The first refresh of a mirror
from the earlier alpha re-downloads its files to bind each to its revision.

The pilot allows 2,500 entries, a 2 MiB inventory, 1 GiB of selected content
and five minutes per attempt including review. Provider listing limits
still apply. The complete listing and final check must fit in each attempt.
For Microsoft drives, direct metadata checks run up to eight at a time.
Room reviews have one minute for source checks. Choose a smaller folder
if repeated attempts time out. Individual download limits match imports. The host stages
one file at a time. Those limits
do not bound total disk usage. The host retains encrypted Geschichte history
and can retain interrupted staging data. Protect the host key and profile.
Use test data for which this retention is acceptable. Disconnecting ends
access. Reconnecting starts a new store. There is no automatic purge.

The private repository stays with its owner. To keep and share independent
copies use a separate [reviewed import](#copy-through-a-connected-account).
Refreshes and independent imports never write back. Only an explicit
[merge and sync](#merge-and-sync) can update a provider file.

### Review a proposed file change

Open a file under **Personal settings → Private file mirrors**. For complete
UTF-8 `.txt` and `.md` files up to 8,192 characters, open **Propose a text
change**. Simmis preserves LF and Windows CRLF. Files with mixed or bare
CR line endings are preview-only. Enter the replacement and select
**Review for download**. Check both versions, the path, file ID and account.
**Back to file** discards the proposed edit and reopens the original
without approving a download or upload.
Confirm **Approve for download**
with your password or type `EXPORT` at the paired terminal. The preview,
review and download link each last one minute. Closing Settings clears the
view. If the source changes, refresh and review again.

**Download reviewed proposal** saves `file-proposal.json` with the account
address, selected location, file and mirror IDs, revision, path and proposed text.
Keep this copy private. It survives disconnect. The provider and mirror stay
unchanged.

### Merge and sync

The mirror shows **Merge and sync available** when the account has a matching
publishing permission. Otherwise it shows **Manual upload**. Converted exports
are read-only in either case.

With [Dropbox publishing](external-accounts.md#optional-dropbox-publishing)
connected, choose **Review for sync**. Compare the current and proposed text
and check the account and path. Confirm **Merge and sync** with your password
or type `MERGE` on your paired terminal. This accepts the proposal in your
private mirror, ends sharing of the old version, tries to replace that file
once and refreshes the mirror. No separate upload step is needed.

* **Synced** means the provider returned the accepted bytes at a new revision.
* **Sync unverified** means the merge succeeded locally and the outcome is
  uncertain. Refresh the mirror to check. Refreshing never repeats the upload.
* **Conflict** means the provider refused the replacement or the current
  file differs from the expected one. Refresh and open the file. Under
  **Accepted locally**, compare your text with the current provider version.
  Edit that version and review the new proposal. If the file format has
  changed, you can still copy the accepted text.
  If the file is missing or inaccessible, restore access before trying again.

For other formats, use **Replace with a file**. Choose a file up to
16 MiB. Check the original path, size and SHA-256 checksums. The uploaded
file replaces the contents and keeps the provider filename. Converted
exports cannot be replaced.

For a conflict, download both versions to open them locally. **Keep
provider version** closes that attempt without a write. **Review local
version for sync** prepares a fresh conditional replacement. Download a
local copy first if you want to keep both files.

Test with a disposable folder first. Verify the new contents directly in
Dropbox and refresh again after restarting Simmis. Change the file in
Dropbox during review and confirm that the stale proposal cannot overwrite
the change. Disconnect just the write permission and check that download
and refresh still work.

### Manual upload

Without a connected writer, including on Google Drive, OneDrive and
SharePoint, choose **Review for manual upload** for a text change or
**Prepare a file for manual upload** for a whole file. You can also
select an accepted file under **Work in a Memory**.

1. Check the account, path and contents. Confirm **Merge for manual
   upload** or type `LOCAL` on the paired terminal. This records the
   replacement privately and ends previous room access. Simmis sends
   no file to the provider.
2. Open the file marked **Awaiting upload** and **Download local
   version**. Check the provider for newer edits first. If it has
   changed, refresh here and compare the two versions. Manual upload
   cannot protect against edits made while you upload.
3. Update the existing provider file. Creating another file with the
   same name gives it a different ID. Refresh, or let an approved
   schedule check. **Synced** requires the original ID at a new
   revision with the accepted bytes. A different edit shows **Conflict**.
   **Keep provider version** closes the attempt without uploading.

### Edit a file in a Memory

Create an unattached file Memory you own. Open an original file in your
mirror and choose **Work in a Memory**. Select the destination and file
path. **Copy to new draft** keeps an independent copy that can outlive
the connection. Open the draft, edit it and use ordinary proposal review.
Approval in that Memory changes only that Memory.

To publish, open the mirror file again, choose the Memory and path and
select **Review accepted file for sync**. Check the source revision and
destination before **Merge and sync**. This last decision is personal.
Sharing a Memory or accepting a draft never grants account access.
If two Memories have the same name, use the ID next to the name to
identify the destination. Sharing the Memory with a room expires a
pending review, even if you detach it again. Start a fresh review.

### Share one version with a room

1. Refresh your mirror in **Personal settings**. Pick a room you own and
   choose **Review room access**. Check the mirror name, file paths and
   readers. Skipped files are excluded. Readers can copy what they see.
2. Confirm **Share this version** with your Simmis password or type
   `SHARE` at your paired terminal. This lets those people check the
   approved files through your connection. It grants no account access.
3. In **Room settings → Shared file mirrors**, choose **Open shared mirror**
   and then a file. Each request checks the source. If it has changed or
   cannot be reached, the room receives no preview. A preview closes after
   one minute or when you leave Room settings.
4. Choose **Withdraw access** there to stop sharing. The private mirror
   remains available. Changing the room membership or owner, publishing
   a different version, removing the mirror, disconnecting the account or
   restarting the host also ends approval. Review again to share a new
   version. There is no automatic access for agents or future members.

### Develop against local file services

After installing the desktop dependencies and building the browser, run
`npm ci --prefix desktop/test/workspace --ignore-scripts`. From `desktop`,
load `is.simm.desktop.workspace-google-test` in the server test REPL and run
`(clojure.test/run-tests 'is.simm.desktop.workspace-google-test)`. Set
`CHROME_BIN` to the Chromium executable before starting the REPL.
The suite uses the same fixtures in the Workspace CI job.

[Local fixtures](../desktop/test/workspace/files.mjs) exercise Microsoft
[Graph drive delta](https://learn.microsoft.com/en-us/graph/api/driveitem-delta)
for OneDrive and SharePoint document libraries and Dropbox
[folder cursors](https://docs.dropboxapi.com/dropbox-api/docs/detecting-changes).
They implement only the requests under test. No external credentials or
provider accounts are used. The tests change a synthetic folder, edit and
delete a file, expire the cursor and make the source unavailable.

The picker tests use an in-process sign-in double and local HTTP calls.
The Graph service returns a personal drive and a document library on
separate pages. This tests a library already returned by the provider.
A separate [SharePoint offer](external-accounts.md#enable-selected-sharepoint-libraries)
discovers libraries within approved sites. The fixture revokes access
while the selected file still exists. The Dropbox service
pages through folder results and checks conditional replacements against
the current file revision. The tests interrupt delivery and change the file
during an upload. Both adapters follow a selected folder by ID
across renames and recheck its subtree before publishing. A folder refresh
does not read the entire drive. On loss of access, previews fail closed.

[Google, Microsoft and Dropbox](external-accounts.md) support account sign-in.
The Drive, Dropbox and Graph fixtures exercise code exchange, renewal, identity
checks and downloads through the production adapters. Use test accounts to
verify your deployment. The test transports cannot be selected
from the browser or host configuration. History browsing and revision-bound
reads for Runs remain planned.

### Verify Drive on a test deployment

Run this check with disposable data before enabling an instance for work.
Record the build, timestamp and pass or failure for each step. Keep account
addresses, consent links, tokens, file IDs and file contents out of logs.

1. Configure [Drive read access](external-accounts.md#enable-connectors-for-the-instance)
   and register the exact HTTPS Google callback. Use a test Workspace account
   with a small folder containing one plain text file.
2. In a fresh browser session connect the account. Check the Google consent
   screen for the intended app, account and read permission. After returning
   to Settings, use **Check connection**. A second Simmis user should see
   no account or mirror belonging to the first.
3. Save that folder, approve its first refresh and preview the file. Confirm
   the second user still sees neither the account nor its mirror. Restart
   the host with the same key. Confirm that **Check connection** succeeds
   without new consent. Refresh the saved mirror and leave the list open.
4. Change the test file in Drive. After the change is visible in the API,
   the old preview must fail. Refresh and check the new text. Repeat with
   a shared drive if the deployment offers one.
5. Refresh to get a fresh list. In another tab revoke the app at Google.
   Within the one-minute list window, try opening the file. Confirm no
   text is returned. A definitive grant rejection must remove the account
   and its mirrors. If the list expires first, repeat the check.
6. Reconnect and verify the previous selections are absent. Save a new
   test mirror. Revoke the app again, then try refreshing. Confirm the
   refresh fails and a definitive rejection removes the connection.
   Encrypted history remains on the test host.

The loopback test covers token exchange and renewal, identity, the service
probe, browsing, version changes and previews. It cannot establish that the
public proxy, consent screen, provider policy or a specific tenant will work.
