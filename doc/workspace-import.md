# Google Workspace pilot

Use test data and review [Workspace policy](https://developers.google.com/workspace/workspace-api-user-data-developer-policy)
and verification requirements before using real accounts.

## A calendar for a room

Dedicate a secondary team calendar to one room. Everyone who can read that room,
including future members and full-account integrations, can see the projection.
Use a dedicated identity. [Calendar permissions](https://developers.google.com/workspace/calendar/api/auth)
such as `calendar.events.readonly` can cover more than the selected calendar.

Set the desktop host environment variable `SIMMIS_ROOM_CALENDARS` to an EDN map.
Replace the room UUID, calendar ID and connection details with real values.
Restart to change or remove a selection. Unset the variable to disable all polling.

### Share through a connected account

Offer [calendar access](external-accounts.md) with `:permission :calendar-read`
to the room owner. Use that person's ID and primary address below. The Google
adapter accepts secondary calendar IDs ending in `@group.calendar.google.com`.

```clojure
{"5253e211-a4b4-4788-a428-52d078c0a4a5"
 {:calendar "team-calendar-id@group.calendar.google.com"
  :connection {:person "00000000-0000-0000-0000-000000000001"
               :provider :google :address "ada@example.invalid"}
  :titles? false
  :room-calls? true}}
```

Connect in **Personal settings → Connections → External accounts**. No events
are shared yet. In **Room settings → Team calendar**, choose **Share calendar
in Timelines**. Check the account, calendar, fields and audience on the paired
terminal. Type `SHARE` only if everyone who can read the room now or later
should see the schedule.

Sharing continues after sign-out. **Stop sharing calendar** ends it without
disconnecting the account. Changing owners, removing or replacing the permission,
or restarting the host also ends sharing. A new approval is then required.

### Operator-managed alternative

For an operator-managed calendar replace the entire `:connection` entry with
`:token-file "/run/simmis/team-calendar.access"`. This explicitly starts polling
at host startup without a room review. Only the operator or service should have
access to this short-lived OAuth token file. Keep it outside Memories and working
copies and rotate it externally. The same file precautions apply to Drive below.

### Read the schedule

Open **Timelines → Calendar**. Month shows event counts and opens a day. The
host refreshes every five minutes, fetching [expanded events](https://developers.google.com/workspace/calendar/api/v3/reference/events/list)
for 31 past days, today and 90 future days. Times are UTC. All-day end dates
are exclusive. Up to 20 pages of 250 events are read. A failed refresh or a
snapshot older than ten minutes stops serving events. A period shows at most
200 entries and indicates partial coverage. No events enter the room journal.

Both flags default to false. Events show as **Busy** unless titles are enabled.
Private or confidential events always show as busy. With room calls enabled,
set the event location to exactly `Simmis` to display **Join room call** on a
host with [Jitsi configured](desktop.md). It opens the existing room call.
Invitations cannot redirect participants or start recording. People still
choose whether to request transcription. Jigasi delivers transcripts to actual
calls. There is no automatic match to a calendar event or outbound calendar edit.

## Copy Drive files for independent versioning

A copy can persist in Memory history after Google access is lost. Use it only
with approval for independent retention and sharing. For material governed by
ongoing provider permissions, wait for the planned controlled mirror.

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

## Larger mirrors

For repeated sync, capture a [start token](https://developers.google.com/workspace/drive/api/guides/manage-changes)
before scanning, with separate cursors per shared drive. Drain changes across
the scan, recompute selection on moves and suppress removed descendants before
publication. Store private content by digest and publish a complete manifest
with its cursor. A failed export must remain an explicit gap.

Recheck provider access and audience on every delivery, including history,
search results and simulations. Stop serving stale or revoked grants. Give
Runs a revision and bounded reads. Promote independently approved copies into
Memory history. This mirror remains planned.
