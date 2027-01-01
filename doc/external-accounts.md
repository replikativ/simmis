# External accounts

Open **Personal settings → Connections → External accounts**. Choose the
permission you need, enter the provider's primary address and choose
the **Add** button for that account. Confirm with your current Simmis password. If you
have a [paired terminal](mcp.md#pair-a-local-reviewer), check the provider,
address and permission there and type `CONNECT` instead. Continue to
the provider from the same browser within five minutes. Starting another
sign-in replaces the previous attempt. Close the provider tab after confirmation.

**Check connection** asks the provider again. It sends no messages and copies
no conversations, events or files into Simmis. **Disconnect here** removes
the local permission. It stops dependent schedules, including across restarts.
It cannot recall an already submitted reply or remove a mail copy. To revoke
access at the provider too, use its own connected-app controls.

A permission belongs to a person. It does not create a Memory, attach one to
a room or grant a room or agent use of the account. The [mail guide](mail.md)
describes separate decisions for the copy, scheduled sync and each real reply.
The short-lived Google checks for sharing a selection stay separate.

## Enable connectors for the instance

Use test accounts. Configure the public HTTPS `SIMMIS_URL` and a persistent
[host key](mail.md#scheduled-private-sync). Register
`<SIMMIS_URL>/connections/callback/google` as the exact web redirect for each
[OAuth client](https://developers.google.com/identity/protocols/oauth2/web-server).
Keep queries, cookies and request bodies out of proxy logs. Each enabled permission is available to every signed-in person on the
instance, including people who join later. The optional local terminal can
still be paired with one person. It does not review other people's actions.

Set `SIMMIS_CONNECTORS_FILE` to the absolute path of a private EDN file
owned by the host user, mode 0400 or 0600, outside Memories, repositories
and the web root. Give each permission a dedicated client. For example,
enable private file mirrors for everyone with this offer.

```clojure
[{:provider :google :permission :drive-read
  :client-id "drive-client" :client-secret "drive-secret"}]
```

Add one entry per additional permission. Never put addresses, person IDs,
tokens or folder IDs here. A connection enables the requested permission.
Configuring a mailbox, sharing a calendar or copying into a Memory still
requires its own setup and approval.

Restart the desktop. The Google adapter requests offline access with `openid`,
`email` and exactly the listed service scopes under `https://www.googleapis.com/auth/`.
It requires the verified email and checks the provider account ID again on renewal.

| Permission | Scope | What uses it today |
| --- | --- | --- |
| `:mail-read` | `gmail.readonly` | Profile check, separately approved sync and rechecking a reply |
| `:mail-send` | `gmail.send` | Identity and scope check, separately approved Gmail reply |
| `:calendar-read` | `calendar.events.readonly`, `calendar.calendarlist.readonly` | Approve a personal calendar in My assistants or a team calendar in Timelines |
| `:calendar-write` | `calendar.events.owned` | [Create one reviewed event](desktop.md#copy-an-event-to-an-external-calendar) on your primary calendar, optionally with invitations |
| `:drive-read` | `drive.readonly` | Browse drives and folders, refresh a private mirror or review a draft import |

The [Google Calendar permission](https://developers.google.com/workspace/calendar/api/v3/reference/events/insert)
can manage events on calendars the account owns. Simmis uses it only for
reviewed insertions on the primary calendar. Enable `:calendar-write`
separately from `:calendar-read`. No read connection is required to make a copy.

Calendar and Drive permissions can cover more than one calendar or folder.
Each person can show [selected calendars](desktop.md#calendar) privately.
The host selects which [team calendar](workspace-import.md#a-calendar-for-a-room)
to offer. The person must own the room and approve sharing there separately.
For [private mirrors](workspace-import.md#private-file-mirrors), the owner
approves each refresh or a seven-day schedule. For [file imports](workspace-import.md#copy-through-a-connected-account), the
host maps a selection to an unattached Memory. Approve each independent copy
on the paired terminal. Disconnecting cannot recall a copy already made.

The host encrypts refresh credentials and saved selections together per
offer. Keep the host key across restarts. Disconnect before removing an offer
or rotating the client.
If the provider stops accepting a permission, disconnect and connect again.
Suspending the person invalidates existing permissions. Approve a new
schedule after reconnecting.

## Let a person choose Drive accounts and folders

Once the instance enables `:drive-read`, anyone can choose one or more
Google accounts in Settings. A person can connect up to 32 accounts per
provider permission. Google grants read access to accessible Drive files.
The [folder picker](workspace-import.md#choose-a-private-mirror-in-settings)
limits what Simmis mirrors. It does not narrow Google's permission.

A [draft import](workspace-import.md#copy-through-a-connected-account) still
binds a specific account, selection and destination Memory on the host
because the copy can outlive access to its source.


## Enable Dropbox

Register a dedicated [Dropbox web app](https://developers.dropbox.com/oauth-guide)
with the exact HTTPS redirect
`<SIMMIS_URL>/connections/callback/dropbox`. Enable only `account_info.read`,
`files.metadata.read` and `files.content.read`. Add this entry inside
the `SIMMIS_CONNECTORS_FILE` vector and restart.

```clojure
{:provider :dropbox :permission :drive-read
 :client-id "app-key" :client-secret "app-secret"}
```

Choose Full Dropbox for existing files or App Folder to limit the app to
its own folder. Connect with the verified primary address. The picker
starts in that account's accessible root and excludes mounted folders.
Simmis checks the scope and account ID on renewal. It refreshes metadata
before displaying a cached preview because a cursor can miss sharing
changes. Disconnect the account to stop every mirror under it.


### Faster Dropbox refresh

Register `<SIMMIS_URL>/connections/events/dropbox` as the read app’s
[webhook](https://docs.dropboxapi.com/dropbox-api/docs/webhooks). Forward
GET and POST, the original body and the `X-Dropbox-Signature` header.
Simmis verifies the signature with the configured read app secret.
Notifications prompt an earlier read for accounts with approved schedules.
They do not start a schedule. Repeated events are grouped and missed events
are covered by the regular 15-minute checks.

### Optional Dropbox publishing

To offer **Merge and sync**, add a second entry to the same vector.
Use a separate Full Dropbox app with the same callback for access to the
same existing files. Enable `account_info.read`, `files.metadata.read`
and `files.content.write` for this permission. Each App Folder app has
its own folder, so two such apps cannot reach the same files.

```clojure
{:provider :dropbox :permission :drive-write
 :client-id "publishing-app-key" :client-secret "publishing-app-secret"}
```

In Personal settings connect both permissions for the same Dropbox
account. The write connection has no folder picker. Disconnecting it
leaves read access intact. [Review and publish a change](workspace-import.md#merge-and-sync).

## Enable OneDrive

Register a [Microsoft web application](https://learn.microsoft.com/en-us/entra/identity-platform/v2-oauth2-auth-code-flow)
with the redirect `<SIMMIS_URL>/connections/callback/microsoft`.
Request the delegated [User.Read](https://learn.microsoft.com/en-us/graph/api/user-get)
and [Files.Read](https://learn.microsoft.com/en-us/graph/api/drive-list)
permissions and offline access. Add one entry to the instance vector.

```clojure
{:provider :microsoft :permission :drive-read :tenant "consumers"
 :client-id "application-id" :client-secret "secret-value"}
```

Use `"consumers"` for personal accounts or replace it with a single
organization's lowercase tenant UUID for work or school accounts.
A person can connect multiple accounts in the configured directory.
Enter the primary email address as returned by Microsoft Graph. Accounts
without a matching `mail` field cannot connect. Organization accounts
must be members with a matching primary SMTP address. Guests are excluded. A directory or client
change requires fresh approval.

Choose a drive returned by Microsoft or open a folder within it.
The host follows one [download redirect](https://learn.microsoft.com/en-us/graph/api/driveitem-get-content)
to an HTTPS subdomain of `sharepoint.com` or `files.1drv.com`.
Other content hosts and national clouds are currently unsupported.

## Enable selected SharePoint libraries

Use a separate Microsoft web client for the organization with the same
`<SIMMIS_URL>/connections/callback/microsoft` redirect. Enable offline
access, delegated `User.Read` and delegated
[Sites.Selected](https://learn.microsoft.com/en-us/graph/permissions-selected-overview).
An administrator must also give that application a **read** grant on each
site. Add the Graph site IDs to the instance file. Each combines a hostname,
site collection UUID and web UUID. For example, replace the values below.

```clojure
{:provider :microsoft :permission :site-read
 :client-id "application-id" :client-secret "secret-value"
 :tenant "11111111-1111-1111-1111-111111111111"
 :sites ["example.sharepoint.com,22222222-2222-2222-2222-222222222222,33333333-3333-3333-3333-333333333333"]}
```

In **Personal settings → Connections** choose **Add SharePoint account**.
The picker displays site and library names together. Choose a library or
a folder within it. Only sites the person can read appear. Simmis checks
membership of the library in that site again before returning a preview
or publishing a refresh. Changing the configured set of sites requires a
new connection. OneDrive permission and its mirrors remain independent.
Tenant-wide site search and personal Microsoft accounts are excluded.
