# External accounts

Open **Personal settings → Connections → External accounts**. Choose **Connect**
beside a configured address. If the host lets you add accounts, enter the
primary address and choose **Add Google account**. Check the provider, address
and permission on the [paired terminal](mcp.md#pair-a-local-reviewer) and type
`CONNECT`. Continue to the provider from the same browser within five minutes.
Starting another sign-in replaces the previous attempt. Use the exact primary
address shown. Close the provider tab after confirmation.

**Check connection** asks the provider again. It sends no messages and copies
no conversations, events or files into Simmis. **Disconnect here** removes
the local permission. It stops dependent schedules, including across restarts.
It cannot recall an already submitted reply or remove a mail copy. To revoke
access at the provider too, use its own connected-app controls.

A permission belongs to a person. It does not create a Memory, attach one to
a room or grant a room or agent use of the account. The [mail guide](mail.md)
describes separate decisions for the copy, scheduled sync and each real reply.
The short-lived Google checks for sharing a selection stay separate.

## Configure a Google account for testing

Use synthetic accounts. Configure the public HTTPS `SIMMIS_URL`, the paired
reviewer and the [host key](mail.md#scheduled-private-sync). Register
`<SIMMIS_URL>/connections/callback` as the exact web redirect for each
[OAuth client](https://developers.google.com/identity/protocols/oauth2/web-server).
Keep queries, cookies and request bodies out of proxy logs. This pilot supports
one paired person per host and multiple accounts for that person.

Set `SIMMIS_GOOGLE_ACCOUNTS_FILE` to the absolute path of a private EDN file
owned by the host user, mode 0400 or 0600, outside Memories, repositories
and the web root. Give each permission a dedicated client. Use the person
ID from Personal settings. For example, to offer two independent permissions
on one account, start with the following file and replace the example values.

```clojure
[{:person "00000000-0000-0000-0000-000000000001"
  :address "ada@example.invalid" :permission :mail-read
  :client-id "read-client" :client-secret "read-secret"}
 {:person "00000000-0000-0000-0000-000000000001"
  :address "ada@example.invalid" :permission :mail-send
  :client-id "send-client" :client-secret "send-secret"}]
```

Restart the desktop. The Google adapter requests offline access with `openid`,
`email` and exactly one service scope under `https://www.googleapis.com/auth/`.
It requires the verified email and checks the provider account ID again on renewal.

| Permission | Scope | What uses it today |
| --- | --- | --- |
| `:mail-read` | `gmail.readonly` | Profile check, separately approved sync and rechecking a reply |
| `:mail-send` | `gmail.send` | Identity and scope check, separately approved Gmail reply |
| `:calendar-read` | `calendar.events.readonly` | Access check and separately approved team calendar in Timelines |
| `:drive-read` | `drive.readonly` | Browse drives and folders when enabled, refresh a private mirror or review a draft import |

Calendar and Drive permissions can cover more than one calendar or folder.
The host selects which [team calendar](workspace-import.md#a-calendar-for-a-room)
to offer. The person must own the room and approve sharing there separately.
For [private mirrors](workspace-import.md#private-file-mirrors), the owner
approves each refresh. For [file imports](workspace-import.md#copy-through-a-connected-account), the
host maps a selection to an unattached Memory. Approve each independent copy
on the paired terminal. Disconnecting cannot recall a copy already made.

The host encrypts refresh credentials and saved selections together per
offer. Keep the host key across restarts. Disconnect before removing an offer
or rotating the client.
If the provider stops accepting a permission, disconnect and connect again.
Suspending the person invalidates existing permissions. Approve a new
schedule after reconnecting.

## Let a person choose Drive accounts and folders

To let one paired person add several Google accounts, include this offer in
the same private file and restart the desktop once.

```clojure
[{:person "00000000-0000-0000-0000-000000000001"
  :permission :drive-read :self-service true
  :client-id "drive-client" :client-secret "drive-secret"}]
```

The person can add up to 32 accounts using this client. Confirm and sign in
for each one. Google grants read access to accessible Drive files. The
[folder picker](workspace-import.md#choose-a-private-mirror-in-settings)
limits what Simmis mirrors. It does not narrow Google's permission.

To allow folder selection for just one account, include its `:address`.
Leave out `:self-service` to offer only host-configured selections. Changing
this option on a fixed address requires a fresh connection. Disconnect an
added account before configuring that same address for Drive on the host.
Only `:drive-read` supports this option. Mail, calendar and draft import
destinations still need separate host configuration.
