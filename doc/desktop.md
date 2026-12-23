# Using the desktop

Follow the [local setup](../README.md) and sign in as the reviewer.
The launcher stores the fictional accounts in `account.edn` and
`colleague.edn` under `${XDG_STATE_HOME:-$HOME/.local/state}/simmis/team-desktop`.
To try collaboration, open a separate browser profile as the colleague.
Use synthetic data throughout.

## Try a shared workspace

1. Open **Team room** and post a question. The colleague can reply in a
   thread. **Research studio** is private to the reviewer. Each account
   also has its own **My assistants**.
2. Open the project's Memory from the room header. Create a Markdown file,
   then use **Attach file** in chat. The citation keeps the reviewed revision
   even after you edit the file again. See [editing Memory](memory.md).
3. Use the search at the top of the sidebar to filter names. Press Enter
   for content matches. Opening a message result loads the surrounding
   conversation. Use **Latest** to return to the end.
4. Open **Proposals** to review an [agent's changes](proposals.md).
   Use **Timelines** for events and **Simulations** for
   [alternatives and evaluations](experiments.md). A retained experiment
   doesn't change the live workspace.

Drag tabs between panes or Shift-click a destination to open it alongside.
Pin a tab to keep it available. Open room context to inspect participants,
activity, budgets and attached Memories. Use the sliders icon for settings.

## Access and sharing

A room can have several Memories and a Memory can serve several rooms.
An administrator can use **Room settings → Attached memories → + Attach Memory**
to share a Memory they manage. Check who can read the destination room and
which providers its agents use before attaching. Start with read access.
**Propose** permits reviewed changes. **Write** permits direct changes by
authorized users. Agent edits still require review. Making a Memory the
default changes navigation. Creating a child room doesn't grant membership.

Removing direct access leaves other paths such as organization membership
in place. Check the effective access after changing a grant. Revocation
can't retract messages, exported files or data already sent to a provider.

## Room calls

If your operator has enabled Jitsi, choose the camera icon **Join room
call** in the room header. Use the Jitsi preview to choose devices.
**Minimize call** keeps audio and video connected while you work in
other tabs. **Leave call** removes the embedded meeting. Switching to
another call asks before leaving the current one.

For a local rehearsal, configure a [Jitsi deployment](https://jitsi.github.io/handbook/docs/devops-guide/devops-guide-docker/)
with JWT authentication, room verification and no guest or empty-token
access. Before starting the desktop, set these server environment variables.

| Variable | Value |
|---|---|
| `SIMMIS_JITSI_URL` | HTTPS origin of the trusted meeting server. HTTP is accepted only on localhost or 127.0.0.1. |
| `SIMMIS_JITSI_APP_ID` | Issuer and audience matching Jitsi's app ID. Defaults to `simmis`. |
| `SIMMIS_JITSI_JWT_SECRET` | Dedicated shared signing secret of at least 32 characters. Supply it through the host environment. |

Leave the URL and secret unset to disable calls. Joining sends the
account ID and display name to Jitsi. The invitation contains a bearer
token in the frame URL. Keep query strings out of proxy and server logs.
Each join requires current room access. The invitation expires after five
minutes. Jitsi controls moderators and the lifetime of connected calls.
The desktop removes the frame on sign-out or when it observes loss of
room access. This cannot invalidate a token already issued or disconnect
a participant on another client.

Opening the preview leaves no history. When Jitsi reports a successful
join, the room gets a call card. It records participating Simmis display
names and elapsed time, even without captions. It describes presence
reported by connected desktops, not verified attendance. The last desktop
leaving closes the card. A lost connection can take up to three minutes
to expire. Restarting the host closes outstanding cards.

An ordinary join starts no recording or transcription. The room's usual
wiki policy applies to published conversation history.

## Meeting notes and screen recordings

With a connected transcriber, get everyone's agreement. Choose **Join
with transcription** in the Simmis call bar before joining in Jitsi, or
**Start transcription** during a call. Wait for **Transcribing**. A request
alone does not confirm that the service started. You can also use Jitsi’s
closed captions control. In room settings, turn on **Offer transcription
on join** to prompt everyone joining this room. Declining keeps the ordinary
join available.

When Jigasi finishes, **View transcript** opens the call thread. Long
transcripts are split between utterances into posts of up to 12,000
characters. A completed transcript without a matching call appears as its
own meeting card. The room sees the speech
even if only some members attended. An enabled wiki workflow can send it
to its configured model. Open the linked proposal to verify the proposed
changes. Speaker labels and recognized words can be incorrect.

In **Room context → Meetings and recordings**, choose **Record screen**
to record independently of a call. Select a surface in the browser.
Use **Stop recording**, then **Save video** to keep the WebM. Capture
ends after five minutes. Unsaved video is lost on reload, sign-out or
room access loss. When local speech recognition is available, opt into
the microphone before starting. Microphone audio goes to the local host
for transcription. Review the narration before sharing it with the room.
Video never leaves the browser through this feature.

### Connect Jigasi once

Use a dedicated private output directory for this Simmis installation.
The only writer should be the trusted transcriber. Simmis reads existing
and newly completed files, including after a restart. Never serve this
directory through Jitsi's web container. Configure retention separately
for source JSON and room history.

For docker-jitsi-meet, enable `ENABLE_TRANSCRIPTIONS=1`, include
`transcriber.yml`, and configure a speech provider. For local Vosk use
`JIGASI_TRANSCRIBER_CUSTOM_SERVICE=org.jitsi.jigasi.transcription.VoskTranscriptionService`
and `JIGASI_TRANSCRIBER_VOSK_URL=ws://speech:2700` on the private compose
network. Override the transcriber's `/tmp/transcripts` volume with the
private directory. Leave recording and transcript URL advertising off.
Set these properties in the transcriber's `custom-sip-communicator.properties`:

```properties
org.jitsi.jigasi.transcription.SAVE_JSON=true
org.jitsi.jigasi.transcription.SAVE_TXT=false
```

Point `SIMMIS_TRANSCRIPTS_DIR` at the same directory on the Simmis host
and restart. Simmis checks for finished `transcript*.json` files up to
8 MiB in the directory or one level below it. The conference name must
match a room issued by this installation. An empty call produces no post.
Repeated delivery uses the conference, start instant and section number.
For private screen narration, configure Dvergr's local
`DVERGR_WHISPER_SCRIPT` with a trusted offline speech implementation.
This option stays hidden when a Groq or OpenAI key is configured.

### Import an existing transcript

In **Room context → Meetings and recordings**, choose **Import transcript**, select a short
UTF-8 `.vtt` file and confirm the destination. Try the
[fictional Juniper House meeting](../runtime/test/meetings/juniper.vtt).
No Jitsi connection is needed. Only share material you have permission to
post. Room members and agents can read it, and authorized workflows may
send it to their model provider.

Expand the post to read each time range, speaker label and utterance.
The author is the importer. Speaker labels are unverified. The post retains
the normalized speech, not the original file. Use one voice per cue.
Cue identifiers, display settings and NOTE comments are omitted. Keep
both input and formatted post within 12,000 characters. Longer meetings
need shorter excerpts for manual import. Mentions inside the transcript never direct a turn.

To get a wiki proposal, enable **Follow room** before importing, then
use **Run now** or wait for the next hourly check. Review the proposed
decisions and follow-ups against the linked post before adoption. If an
existing plan reports changed configuration, stop and authorize it again
before importing. Changes to wiki instructions require renewed consent.

MCP clients can call `simmis_import-transcript` with `room`, `title`,
`text` (WebVTT) and a fresh UUID `command`. Retry with the same arguments
to recover the same message. Choosing the file again creates a new post.

## Calendar

Open **Timelines → Calendar**. Choose a room and a UTC year, month or day.
Use the message list to jump back to the conversation. Published journal
summaries come from the room’s own Memory when available.
This view doesn't synchronize events with an external calendar.

## Inspect a fictional business book

As the reviewer, open **Accounting → Journal**. Select 7 December 2026
for both From and Through using the calendar icons or the keyboard,
then click Assets:Bank on the subscription.
The CAD 89.50 debit to expenses leaves CAD 4,910.50 in the bank, including
the earlier opening capital. Reset dates to see the client payment and
the separate USD balance. Recorded by limits the report to postings
already recorded on that UTC date. The demo posts its examples at startup.

The same read is available through MCP as `simmis_book-report` with
`{"room":"team","view":"ledger","account":"Assets:Bank","from":"2026-12-07","through":"2026-12-07"}`.
Book access is separate from room membership. The desktop has no posting
operation. The sample book is recreated at startup.

## Optional examples

Append `/?examples=1&workspace=intake` to the server origin to explore
fictional intake and campaign workflows. Assess an enquiry, review the
draft and try the decision controls. These actions simulate a business
process. They send no email or legal filing. See the
[campaign example](experiments.md#campaigns) for the data behind that view.

## Optional local reviewer login

On a trusted development machine with fictional data only, launch with

```sh
SIMMIS_DEV_AUTOLOGIN=reviewer ./scripts/desktop.sh --built
```

This gives **any client that can reach the loopback port** reviewer access
without a password, including the ability to request an MCP session. Do not
forward the port or enable this on a shared machine. The ordinary launcher
requires credentials. Restart without the setting to restore that behavior.

## Develop with a warm REPL and Shadow

Start the watcher from the repository root and wait for the first
`[:watch] Build completed` message.

```sh
./scripts/build.sh watch
```

In a second terminal, use a separate fictional profile and an available port.
Keep the profile directory if you want to exercise restart recovery.

```sh
export XDG_STATE_HOME="$(mktemp -d)"
SIMMIS_DESKTOP_PORT=0 ./scripts/desktop.sh --repl
```

The desktop prints the loopback URL after opening the rooms. ClojureScript
view edits reproject the current Spindel state on Shadow reload. The
watch build uses `desktop/target/watch/js`, separate from release assets.
The launcher retains the profile lock. In the JVM terminal try

```clojure
(require 'is.simm.desktop.review.ancestry :reload)
(check! 'is.simm.desktop.review.ancestry-test)
(require 'is.simm.desktop.operations :reload)
```

Use the same REPL for pure helpers and request handlers reached through
Vars. Changing captured callbacks, journal folds, initialized stores or
the world lifecycle can require reopening the profile. Exit with Ctrl-D,
wait for the server to close and restart the second command. Reload the
browser for changes to client initialization or event listeners. Refresh
the stylesheet separately after CSS changes. Do not run a second host
against the same profile.

For runtime integration tests use a separate REPL started in `runtime`
with `DVERGR_HOME="$(mktemp -d)" clojure -M:test`. This includes the example
fixtures and keeps test stores separate from the interactive server.
