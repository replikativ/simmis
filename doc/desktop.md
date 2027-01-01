# Using the desktop

Follow the [local setup](../README.md) and sign in with the admin account in
`account.edn` under `${XDG_STATE_HOME:-$HOME/.local/state}/simmis/desktop`.
Use synthetic data throughout.

## People and rooms

One running Simmis serves one organization. Its admins manage people. They
cannot read rooms they are not in or add themselves to one, and no setting
changes that. A room's settings list everyone who can read it. The exception is
whoever runs the server: they can read its disk.

- **Add someone** under **People**. You get an invitation link that works once,
  within seven days. It is shown only then, so send it to the person yourself.
  They choose their own password. **New invitation link** replaces one that
  was lost, until they have joined. Whoever holds the link signs in as that
  person, so they can be added to rooms only after they joined.
- **Suspend** signs a person out at once and stops their running work. What they
  own stays. **Restore** lets them sign in again.
- **Password** in your personal settings changes your own password and signs out
  your other sessions. An admin cannot set the password of someone who joined.
- **Forgot password?** where you sign in sends a link to your own address. It works once, for an
  hour. Choosing a new password with it signs you out everywhere else. An admin can have such a link sent with **Send
  password link** under **People**, but does not see it. It needs [a mail account for Simmis](#mail-about-accounts).

Everyone has **My assistants**, a room with an agent that nobody else can open.
Neither it nor its Memory can be shared or handed over. Everyone can add rooms
and Memories, up to 50 rooms each. The
person who creates a room owns it, decides who is in it, which agents take part
and which proposals are accepted into its Memory. In **Room settings** the owner adds and
removes people or makes a member the owner. The agents of a room work for its
owner, so they are handed over with it. A running agent is stopped, all of them
start with a fresh workspace, and the new owner turns on scheduled wiki work
again. Open proposals stay open. Members can leave. Someone who is removed loses everything they reached through the room.

If an owner has been suspended, an admin can hand their rooms to someone who is
already in them, with `simmis_transfer` over [MCP](mcp.md). Private assistants rooms stay closed.

## Try a shared workspace

1. Open a room and post a question. The others can reply in a thread.
2. Open the project's Memory from the room header. Create a Markdown file,
   then use **Attach file** in chat. The citation keeps the reviewed revision
   even after you edit the file again. See [editing Memory](memory.md).
3. Use the search at the top of the sidebar to filter names. Press Enter
   for content matches. Opening a message result loads the surrounding
   conversation. Use **Latest** to return to the end.
4. Open **Proposals** to review an [agent's changes](proposals.md).
   Use **Timelines** for events.

Switch from **Chat** to **Conversations** in the room header to see one row per
thread. The latest reply brings its thread to the top. Open a row to read or
reply. Your unsent room message stays in the composer when you switch views.
**Older conversations** keeps the order you started with. Use **Latest
conversations** to catch up after new posts or edits.

Point at your own message to **Edit** or **Delete** it. The owner of a room can
delete anybody's message there, but not reword it. An edited message says so, and
a deleted one leaves "Message deleted" in its place, so replies still make sense.
Search, threads and assistants use the new text. An assistant is not asked again
and doesn't change an answer it gave, and a message can't be changed while one is
still answering it. The old text is also taken out of the working logs that
assistants can query, unless it is shorter than 16 characters. It stays where
someone quoted it and in the server's history and backups.

Drag tabs between panes or Shift-click a destination to open it alongside.
Double-click a tab to close it. You are asked first if a file in it has unsaved
text. Pin a tab to keep it available. Open room context to inspect participants,
activity, credit and attached Memories. Use the sliders icon for settings.

## Write a message

Bold text, lists, code and links look like that while you write. Use the buttons below the box, or Ctrl+B, Ctrl+I,
Ctrl+E for code and Ctrl+K for a link. Text copied from a web page or a document keeps its formatting. Paste an address over selected words
to link them. The message itself is Markdown, whose marks show on the line of the cursor, so you can type them, too.
Enter sends, and Shift+Enter begins a new line.

## Links

A web address in a message opens in a new tab. Under a message that a person wrote, up to three
https links get a card with the title, the site and a picture. The server fetches these, so the site
does not learn who reads the message, but it does see the address of the server. It asks no address
inside a private network and forgets a card after a day or a restart. A page that needs a login, or
answers nobody but browsers, has no card.

A YouTube link shows the picture of the video. The player loads from YouTube when somebody clicks on it.

## Telegram

In **Room settings → Telegram**, an admin who owns the room can
[connect a Telegram group](conversation-memories.md#connect-a-telegram-group).
The main chat and the group are then one conversation. Threads stay in Simmis.

## Access and sharing

A room can have several Memories and a Memory can serve several rooms.
In **Room settings → Attach Memory** you can attach any Memory you own to a room
you are in. Check who is in that room and which providers its agents use first.
A new attachment allows reading. **Propose** permits reviewed changes.
**Write** permits direct changes by everyone in the room. Agent edits still
require review. Only the owner of a Memory changes what a room may do with it.
The owner of the room can detach it or make it the default for navigation.
Creating a room under another one doesn't share either of them.

Taking access away can't retract messages, exported files or data already sent
to a provider.

## Issues

An issue is something a room has to solve. Choose **Make it an issue** on a
message, or **Add an issue** under **Issues**, which shows the issues of every
room you can read, on a board or as a list. In the room the issue is a card, and
its thread is the discussion.

- One person or assistant is responsible. Others can help. A date is optional.
- Whoever is responsible says **It is solved**. Whoever raised the issue then
  agrees or says what is missing. If that is the same person, it is done at once.
- Only people close issues. An issue an assistant is responsible for is closed by
  the person who raised it. Once that person has left the room, its owner decides.
- Everyone who can post in the room can raise and change its issues.

Being responsible does not yet start an assistant. Ask it in the thread.

## Room calls

A room can have a [team calendar](workspace-import.md) in Timeline. A meeting
marked for Simmis opens the room call through the same controls.

If your operator has enabled Jitsi, choose the camera icon **Join room
call** in the room header. Use the Jitsi preview to choose devices.
**Minimize call** keeps audio and video connected while you work in
other tabs. **Leave call** removes the embedded meeting. Switching to
another call asks before leaving the current one.

[`deploy/meet`](deploy.md#calls) runs a Jitsi for this, with transcripts if you like. Another
[Jitsi deployment](https://jitsi.github.io/handbook/docs/devops-guide/devops-guide-docker/)
needs JWT authentication, room verification and no guest or empty-token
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

The room's usual wiki policy applies to published conversation history.

## Meeting notes and screen recordings

With a connected transcriber, a call is written down unless somebody turns that off. The call bar says so before
anyone joins, with **Write down what is said** ticked. Untick it before you join, or choose **Turn off for everyone**
during the call. Either one counts for the whole call: nothing more is written down for anybody, and the call card says
who turned it off. What was said before that stays. Anyone in the call can turn it on again, which everyone sees and
Jitsi announces. In room settings under **Calls**, an admin of the room can choose that its calls are not written down by default.

**Writing down** in the bar means that the transcriber has confirmed that it started. You are responsible for telling the people in the room with
you, and for what the law asks for where they are.

With a [recorder](deploy.md#recordings), a call is recorded with pictures and sound in the same way: **Record video** is
ticked before you join, **Stop recording for everyone** ends it, and the room settings have a default of their own. Turning one
off leaves the other on. The recorder can be in one call at a time. If it is busy, the call bar says that this call is not recorded.

A few moments after the call, **Watch recording** on the call card opens the video. It is a file in the room's Memory,
next to the transcript, for example `Calls/2026-12-28 Purchasing/15.30 recording.mp4`. The time is that of the server.
Everyone who can read this Memory can watch it. It stays until somebody deletes it, and even then in the history, until
an admin [erases it for good](memory.md#erase-a-large-file-for-good). The transcript is an ordinary file: it can be deleted or hidden, but not
yet erased.

If the server is [set up for it](deploy.md#transcripts), the call card in the room shows the last three
sentences as people finish them, and up to 200 when you open it. Everyone in the room sees them, also
without joining. During the call you can ask an assistant, for example "@Vár what did we just
agree on?". It is given the last 60 sentences and can read the earlier ones. The text is written down by a
program that mishears names, and sometimes numbers. The transcript takes its place after the call.

When Jigasi finishes, **View transcript** opens the call thread. Long
transcripts are split between utterances into posts of up to 12,000
characters. A completed transcript without a matching call appears as its
own meeting card. The room sees the speech
even if only some members attended. An enabled wiki workflow can send it
to its configured model. Open the linked proposal to verify the proposed
changes. Speaker labels and recognized words can be incorrect.

### Share your screen

**Share screen** in a room's header shows it to the room's assistants. The room
gets a card that says who is sharing. The browser sends a picture when something
on the screen changed, at most every 20 seconds, and a video of all that happens
in between, unless you untick **Keep a video**. No model looks at either by itself.
An assistant does when a request is about your screen: it can look at any second
of the video, one picture at a time, and its model provider then receives that
picture. This needs `ffmpeg` on the Simmis host.

Only you can see the video and pictures of your share, and delete them. Its card
shows the video, which plays when you click it. A slider, the pictures and the lines of what was said lead to any
moment. Other people of the room see the card, and what an assistant says about
your screen.

A share keeps its last 500 pictures. A video is deleted after 30 days, unless you
tick **Keep the video longer than 30 days**. It takes up to about 540 MB an hour,
and stops when less than 2 GB are free on the disk, while pictures go on. All of it
is in `screens` in the instance's folder and in no Memory. The video is stored in
parts of two minutes, so that a lost connection costs little: what could not be
sent waits in the page, up to about 60 MB. Recording needs a browser that writes
WebM, such as Chrome, Edge or Firefox.

It ends with **Stop sharing**, the browser's own button,
signing out, losing the room, a restart of Simmis, or two and a half minutes
without a sign of the page.

**Record what is said** takes your microphone and the sound of a shared tab. Get
everyone's agreement first. It becomes the sound of the video. When speech
recognition is available it is also turned into text on the Simmis host, and
posted under the card when you stop, for the whole room.

Assistants find the shares of their own room in the read-only folder `/screens`,
while the person they work for can read that room. An assistant hired by
another one cannot see it.

### Write down a recording

Open a sound or video file of a Memory and choose **Write down what is said**. The
text becomes a page beside it, with the time every two minutes. It does not say
who speaks. This needs `ffmpeg`.

### Speech recognition

If this computer has the [calls with transcripts](deploy.md#transcripts), use their speech program for files, voice messages
and shared screens as well: set `SIMMIS_SPEECH_URL=ws://127.0.0.1:8011`. It takes files of up to 64 MiB, needs nothing else on the host, and calls go first.

Otherwise `scripts/desktop.sh` uses [faster-whisper](../scripts/transcribe.py) when the host's
Python has it (`pip install faster-whisper "av<19"`; version 1.2.1 cannot read sound
with a newer `av`). The first use downloads the model,
about 145 MB. `DVERGR_WHISPER_PYTHON` names another Python, `DVERGR_WHISPER_MODEL`
another model, and `DVERGR_WHISPER_SCRIPT` another trusted program. An empty script
turns it off. Simmis does not offer any of this when `GROQ_API_KEY` or an OpenAI key
is set, because speech would then go to that service.

### Record a video for yourself

In **Room context → Meetings and recordings**, choose **Record screen**
to record independently of a call. Select a surface in the browser.
Use **Stop recording**, then **Save video** to keep the WebM. Capture
ends after five minutes. Unsaved video is lost on reload, sign-out or
room access loss. When local speech recognition is available, opt into
the microphone before starting. Microphone audio goes to the local host
for transcription. Review the narration before sharing it with the room.
Video never leaves the browser through this feature.

### Transcripts of calls

[`deploy/meet`](deploy.md#transcripts) has the transcriber and the speech program set up.
Point `SIMMIS_TRANSCRIPTS_DIR` at its directory `transcripts` and restart. Everybody who
may join a call may start its transcript.

With another Jitsi, use a private output directory in which only the trusted
transcriber writes. Never serve it through the web server, and leave the advertising of
transcript URLs off. Let Jigasi write JSON and no text, with these properties in
its `custom-sip-communicator.properties`. For text during the call add the line of [Transcripts](deploy.md#transcripts):

```properties
org.jitsi.jigasi.transcription.SAVE_JSON=true
org.jitsi.jigasi.transcription.SAVE_TXT=false
```

Simmis reads existing and newly completed `transcript*.json` files, up to
8 MiB each, in the directory or one level below it, also after a restart. The conference name must
match a room issued by this installation. An empty call produces no post.
Repeated delivery uses the conference, start instant and section number.
Simmis never deletes these files. It writes each transcript into the room's Memory once.

For recordings, `SIMMIS_RECORDINGS_DIR` names a private directory that Simmis can write to. Each recording has its own
directory there, with a video called `<conference>_<yyyy-MM-dd-HH-mm-ss>.mp4`, its start in UTC, and at last an empty file `finished`.
Simmis deletes the directory once the video is in the Memory.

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
decisions and follow-ups against the linked post before accepting. If an
existing plan reports changed configuration, stop and authorize it again
before importing. Changes to wiki instructions require renewed consent.

MCP clients can call `simmis_import-transcript` with `room`, `title`,
`text` (WebVTT) and a fresh UUID `command`. Retry with the same arguments
to recover the same message. Choosing the file again creates a new post.

## Mail

In **Settings → Connections**, choose **Connect mail** for a
[private mailbox copy](mail.md) offered by your operator. Each folder appears
under **Memory** in the sidebar. Open two side by side with Shift-click.
Search and read each folder independently. **Inbox** tracks work in Simmis.
These copies stay private and cannot be attached to rooms. On a configured
Gmail copy you can [refresh from Settings](mail.md#refresh-from-gmail) with
a paired terminal.

## File imports

For a [mapped source](workspace-import.md#copy-through-a-connected-account),
open **Personal settings → Connections → File imports**. Preview the selection
and confirm a batch on your paired terminal. Open the draft to check its files
before proposing them. Copies remain independent after disconnecting.

## Calendar

Open **Timelines** from the sidebar for this week across **All rooms** you
can read. Use **Filter rooms** to combine a few. Colored room labels open the
source room's timeline. The overview shows up to 30 messages, 30 checks and 200
events. Each room keeps its own permissions.

Choose a room in the top right or use **Open room calendar** in the room
toolbar for its journal, full message navigation and other timeline sources.
Select **All rooms** to clear the scope. Choose Day, Week, Month or Year. Weeks start on Monday. Week and Month show which days have a published
journal, a scheduled check you can see or messages on the current page.
Select a day for details. **Today** keeps the selected period.
Use the message list to jump back to the conversation. Published journal
summaries come from the room’s own Memory when available.

Timelines starts in UTC. If your device uses another zone, use **Time zone**
beside **Today** to switch to it. The calendar, scheduled checks and recorded
messages then follow your local day, including when you filter rooms. Published
journal pages and all-day events keep their dates. For example, a meeting
from 11 pm until 1 am appears on both local dates and once in the weekly
agenda. A [team calendar](workspace-import.md#a-calendar-for-a-room) shows
private events as **Busy**. The schedule is read-only.

Connect Google Calendar in **Personal settings → Connections → External
accounts**. Approve read access to your calendar list and events. Then open
**My assistants → Room settings** and choose which calendars to show for
each connected account.

- Choose **Show my calendar** for the primary calendar.
- Choose **Find other calendars**, pick one and confirm **Show selected
  calendar**. Repeat for each additional calendar. You can leave the primary
  calendar off. Hidden calendars and calendars that only report free/busy
  time are omitted.

Confirm each calendar with your Simmis password or your paired terminal.
Only you see the schedule in Timelines. Availability checks start off.

To ask “Do I have 45 minutes tomorrow between 9 and noon Pacific?”, open
**Let my assistants check availability** under each calendar to include.
Confirm **Allow availability checks** separately for each. Your assistants
in **My assistants** can then see gaps across those calendars. The model
receives times without event names or details. Answers can remain in your history.

For several days, try “Find 45 minutes next week between 9 and noon Vancouver
time.” A check covers one interval up to 24 hours or daily working hours over
up to seven days. Working hours default to Monday through Friday. Name other
days to include them. You get up to five gaps at a time. Every listed event
counts as busy, including all-day events on their listed dates. Calendars
you left out can still have appointments. If an included calendar is stale
or incomplete, the assistant cannot confirm a gap. This does not book a meeting.

**Stop checks in My assistants** ends only private assistant checks. Any
shared rooms you approved keep their access. Stopping the calendar itself
ends both kinds of checks.

### Find time with other people

In **My assistants → Room settings**, open **Share availability with a room**
under a displayed calendar. Choose a room and confirm with your password or
paired terminal. Each person does this for the same room and decides which
calendars to include. You can leave personal assistant checks off.

In that room, address your assistant explicitly. For example, if your
assistant is Mira, type `/ask @mira Find 45 minutes with @sam next week
between 9 and noon Vancouver time`. Check that the button says **Send to
Mira**. Include up to nine other people by handle. The
assistant checks you too and can see up to five common gaps. If anyone has
no approved calendar or the schedule is incomplete, it cannot confirm a gap.
It checks only the calendars each person included. This does not book a meeting.

Current and future room members can ask about common gaps with you. They may
infer your schedule. Answers can remain in room history and reach any linked
chat. Use **Stop sharing availability with** beside the room name to stop
new checks. Leaving the room ends that permission even if you rejoin.

Refresh runs every five minutes, including after sign-out. Stop each calendar
separately in Room settings. This keeps the account connected. Restarting
the host stops all private calendar views.

When the host offers a calendar through your connected account and you own
the room, open **Room settings → Team calendar**. Choose **Share calendar in
Timelines** and confirm on the paired terminal. All current and future room
readers see the selected fields. **Stop sharing calendar** leaves your account
connected. Restarting the host also stops this share.

### Add an event from chat

Try `/ask @mira Suggest a planning call with Sam on Monday from 9 to 10
Vancouver time`. Use **My assistants** for a private entry or ask in a shared
room for a team event. Everyone in the room can see the suggestion.

Review the title, times and optional names below the answer. Edits use the
UTC offsets shown, even if you change the date. Check the offsets when moving
across a clock change. Choose **Add to room calendar** to put the event in
**Timelines**, or **Not now** to decline it. Only the person who asked can
decide. **Undo** on the same card removes it.

The entry counts as busy when an assistant checks that room's calendar.
It sends no invitations and leaves connected calendars alone. Checks of
personal calendars and common gaps still use only the calendars people
approved for them.

### Copy an event to an external calendar

Connect an account with the [calendar write permission](external-accounts.md)
in **Personal settings → Connections**. On a room entry you added, expand
**Copy to** for the account you want. Each account has its own primary
calendar. Its readers may see the event.

Leave the guest field empty for a copy without invitations. To invite people,
enter up to ten email addresses separated by commas. The suggested names on
the room entry stay in Simmis. Choose **Review calendar copy** and check
the destination, title, times and every address before confirming. Use your
password or paired terminal. Only you see the copy status on the card.

A successful copy is independent. Change or cancel it at the provider.
**Undo** in Simmis only removes the room entry. If the primary calendar is
also displayed in Timelines, both entries may appear. If delivery is
uncertain, check the provider. Simmis blocks another submission of this
entry, even after a restart. A clear rejection allows a fresh review.

### Week by hour

In **Week**, expand **Week by hour** under Calendar events to compare
overlapping appointments. All-day events sit above the time slots. Select
a date or event to open that day. Each block takes at least half an hour of
space so a short appointment can still be selected. The agenda gives exact
times and shows local time where it differs. The table scrolls on narrow
screens.

### Download events

Use the download arrow on one event or **Download events (.ics)** for the
displayed period and rooms. If only part of the schedule is available,
**Download listed events (.ics)** includes just the visible occurrences.
Import the file into another calendar app. Each occurrence keeps its full
start and end, including days outside the selected period. Busy times stay
masked. The file omits messages, account details, attendees and call links.
It is a one-time copy. Later changes or loss of access cannot update or
recall a file you saved.

## Pay for agents

Model calls cost credit, at the provider's list price. Subscription models
are charged the same way. Two kinds of credit pay, in this order:

1. **Allowance.** What a person may spend per month from the organization's
   credit. It starts again each month (UTC) and nothing is carried over.
2. **Own credit.** It never expires and nobody can take it back. There is no
   way to buy it from the desktop yet.

The owner of a room pays for its agents. While an agent works, up to USD 5 is
held and topped up between model calls. What it did not use comes back when
the Run ends. After a crash the next start returns it. Without credit no new
Run starts, and a working agent stops before its next model call. Chat, files
and search keep working.

The owner of a room can set a **Monthly limit** in **Room settings**. It counts
what agents spent there since the start of the month (UTC), whoever asked, and
what is held for them now. At the limit no new Run starts, and a working agent
stops before a model call that could exceed it. The room says that this is the
reason. The limit reserves nothing: without credit agents stop earlier.

Admins add credit and set allowances under **People**, for everyone or for
one person. They see how much of an allowance somebody used, not in which
rooms. **Personal settings** shows each person their own spending by room.

## Limit the server memory of a room

The code that agents run in a room uses the server's memory. Unlike money it
is not spent: it comes back when the code lets go of its data. A room may use
a quarter of the server's memory (its Java heap) unless an admin sets another
limit, under **People** for every room, or in the **Room settings** of a room
they are in for that one. Threads, copies of the room and hired agents count
for the room they belong to.

This has nothing to do with the Memories that hold files.

**Room context** shows what a room uses. An agent is told from 80 % of the
limit on. At the limit, its code is stopped when it needs more, and the room
says so. The figures are estimates, a few percent off, and may still include
data that was let go of a moment ago.

Programs such as Python run outside of it. Where the server has
[machines for them](#run-programs-in-machines), those of a room have a limit of their
own, set in the same places. It is 1 GB unless the
server says otherwise. The operating system counts and enforces it, so these
figures are exact. **Room context** also shows what copies of these programs take on
disk.

### What rooms used

Simmis writes down by the hour what each room used of the server: processor time, memory and disk for as
long as programs held them, and what they exchanged with sites. Packages from PyPI and npm do not count,
as one download serves all rooms. The person who owned the room at that time finds it in **Personal settings** under **What
programs used this month by room**. Admins see the total of a person under **People**, not the
rooms. It costs no credit.

The operating system measures the processor, and memory is looked at about twice a second. When the
server crashes, up to a minute of them is missing, and up to an hour of the disk. The memory of code
that agents evaluate is written down too, but it is an estimate and not shown.

## Keep a business book

The owner of a Memory can start one double-entry book in it under
**Accounting**. The book follows the rights of the Memory: whoever can read
the Memory can read its book, and people who can edit it can post. Use a
Memory of its own for accounts that a project room should not see, and attach
it only where it is needed. Agents read it with `simmis_book` in the rooms
the Memory is attached to. They cannot post.

Post simple entries in the desktop. `simmis_post-entry` also takes entries
with more lines, such as an invoice with sales tax. Posted entries never
change. **Reverse** in the journal posts the opposite entry and keeps both.
Statements, trial balance, journal and ledgers can be read for a period or as
they were known on an earlier day, also through `simmis_book-report`.

This book is separate from the credit that pays for agents.

## Settings for the server

| Variable | Meaning |
|---|---|
| `SIMMIS_ADMIN_EMAIL`, `SIMMIS_ADMIN_NAME` | The first admin, read when a profile is created. |
| `SIMMIS_DESKTOP_PORT` | Loopback port, `47295` by default. |
| `SIMMIS_LISTEN` | The address of the interface to listen on, `127.0.0.1` by default. The container uses `0.0.0.0`, where only its proxy gets to it. |
| `SIMMIS_URL` | Public `https` address when a proxy on this computer forwards to that port. Any other host name is refused. The proxy must keep the `Host` header and append to `X-Forwarded-For`, which limits guessing per address. |
| `SIMMIS_LUNA`, `SIMMIS_MODELS`, `SIMMIS_AGENT_MODELS` | Models rooms may use. See [agents](room-agents.md#enable-a-provider). |
| `BRAVE_API_KEY` | Lets agents search the web with [Brave Search](room-agents.md#web-search). |
| `SIMMIS_START_CREDIT`, `SIMMIS_START_ALLOWANCE` | The credit a new organization starts with and what each person may spend of it per month, in US dollars. The launcher sets 100 and 10. Later starts ignore them. |
| `SIMMIS_SMTP_FILE` | Private file with the [mail account](#mail-about-accounts) that Simmis writes to people from. |
| `SIMMIS_SPEECH_URL` | Address of the [speech program of the calls](#speech-recognition), which then also writes down files, such as `ws://127.0.0.1:8011`. |
| `SIMMIS_CALL_SPEECH_SECRET` | Lets the transcriber of calls that has it send [what is said](deploy.md#transcripts) during a call, 32 letters or digits or more. |
| `SIMMIS_METRICS_TOKEN` | Lets who has it read [measurements](deploy.md#watch-it), 32 characters or more. Without it there are none. |
| `SIMMIS_CREDENTIAL_KEY_FILE` | File containing the server's 32-byte key for [personal GitHub connections](memory.md#personal-github-connections). Disabled by default. |
| `SIMMIS_GMAIL_OAUTH_FILE` | Optional private OAuth client file for a paired owner to [check selected Gmail messages](mail.md#check-a-selection-with-google). Requires `SIMMIS_URL` and the mail dependencies. |
| `SIMMIS_TELEGRAM_KEY_FILE` | Optional host key for [Telegram groups](conversation-memories.md#host-and-recovery). |
| `SIMMIS_MAIL_SOURCES` | Optional EDN map from person IDs to vectors of [private mail selections](mail.md#offer-the-copy-to-its-owner). |
| `SIMMIS_GIT_REMOTES` | File with [Git remotes](memory.md#git-synchronization) by Memory id. |
| `SIMMIS_MACHINES` | Runs the programs of rooms [in machines](#run-programs-in-machines). |
| `SIMMIS_HEAP`, `SIMMIS_PROCESSORS` | The Java heap and the processors of the server itself, `3g` and `4`. |

### Mail about accounts

Simmis writes to people about nothing but their password. Give it a mail account in a file that only the user of the
server can read (`chmod 600`), and its absolute path as `SIMMIS_SMTP_FILE`:

```clojure
{:host "smtp.gmail.com" :port 587
 :username "hello@example.com" :password "an app password"
 :from "Simmis <hello@example.com>"}
```

The connection has to be encrypted: from the start on port 465, and before the password is sent on any
other. With Google, turn on 2-step verification for the account and make an
[app password](https://support.google.com/accounts/answer/185833). The domain should name the mail service
in its SPF record, or the messages may count as spam. A message that could not be sent is an error in
the log, without its address.

Without such an account Simmis puts each message into the folder `account-mail` of the profile, one file per person.
Whoever runs the server can pass on the link in it.

### Run programs in machines

Programs of a room run in gVisor, where they have a kernel of their own, keep running between
commands and reach only [what the owner of the room chose](room-agents.md#choose-what-programs-reach).
A server without it runs none. The [container](deploy.md) has all of this set up, and is the way
that we test. This section is for a server without the container.

It needs Linux, [gVisor](https://gvisor.dev/docs/user_guide/install/), and a
directory of control groups (version 2) that the user of the server may write,
with the `memory` and `cpu` controllers. Give the server the paths of all three,
in EDN:

```bash
SIMMIS_MACHINES='{:runsc "/usr/local/bin/runsc"
                  :store "/var/lib/simmis/machines"
                  :cgroup "/sys/fs/cgroup/simmis/machines"}'
```

The server has to be root, at least in a user namespace of its own that has 65536 users, since
gVisor cannot continue a sandbox for anybody else.

`:account-memory` in bytes and `:account-cpus` change what the programs of a room
get, 1 GB and two processors. The store holds copies of running programs, so that
they go on after a restart. `:account-disk` limits what those of a room may take there,
10 GB by itself. At the limit the room starts no other program until some have ended. What
runs then can still be tidied up or saved, for which it gets at most as much more as its memory
limit. `:disk-reserve` stays free on the disk of the store whatever rooms do, 2 GB by itself.
`:images` is a directory with [images](deploy.md#more-programs-for-rooms), as `deploy/unpack-image.sh` lays it out.

Programs hold in memory what they work on, so protect the store like the profile. It
needs no backup. To keep the programs of rooms when the disk is lost, let `:archive`
name a [konserve](https://github.com/replikativ/konserve) store, for example a directory
elsewhere or, with `konserve-s3` on the classpath, S3. They go on only with the same
gVisor and the same system: after an update of the server's programs they may start
again, and the agent is told.

Machines have no network card. What programs reach goes through a proxy of the server, which
never leads to the server itself, to private networks or to the metadata service of a cloud.
Packages that it fetched are kept once for all rooms, in `downloads` of the profile, 10 GB at
most.

### Back up and restore an instance

Stop the server and wait for `Simmis desktop closed`. Copy the entire
`${XDG_STATE_HOME:-$HOME/.local/state}/simmis/desktop` directory, preserving
permissions. Protect the backup like the live instance. It includes the
initial admin account, private room content and Memory history. Include
each Memory's adjacent `-lfs` directory. History contains only the pointers
to those files.

For recovery on a new host, prefer the same absolute state path. The
full-text index stores its segments in Datahike, but its disposable cache
can still be recreated at the old path. If you move the profile, keep that
location private and writable and verify search in both chat and Memory.
Run restore rehearsals in isolation from the original instance.

Restore the copy under the chosen state root at `simmis/desktop`. Set
`XDG_STATE_HOME` to that root before starting the same release. Supply
external configuration separately, including the public URL, Git remote
configuration and provider settings. For a rehearsal keep the copy isolated
from live integrations. Verify sign-in, membership, a file revision and a
previous decision before directing traffic to a replacement. Avoid running
two copies of the same organization with live workflows enabled.

### Upgrade

Back up as above before starting a new release, and keep the backup until you
have checked the new one with it. Simmis is alpha: a release may not open the
profile of an earlier one, and there are no migrations. Then start with a fresh
profile, or restore the backup and go on with the earlier release. Without the
backup, that one may refuse files which the newer one accepted.

## Sign in automatically while developing

On a trusted development machine with fictional data only, launch with

```sh
SIMMIS_DEV_AUTOLOGIN=1 ./scripts/desktop.sh --built
```

This gives **any client that can reach the loopback port** the admin's access
without a password, including the ability to request an MCP session. Do not
forward the port or enable this on a shared machine. The server refuses to start
this way together with `SIMMIS_URL`, or unless the admin's email ends in `.invalid`. Restart without the
setting to require passwords again.

## Stay signed in

Under a public https address the sign-in page offers **Stay signed in on this
device for 30 days**. An update or restart of the server then signs you out of
nothing you notice: the page loads again and goes on. Use it only on a device
that is yours. Signing out ends it in every tab, and a new password ends it on
every device.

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
The launcher retains the profile lock. Set `SIMMIS_NREPL_PORT=47888` to also
attach an editor to the server over nREPL, on the loopback interface unless `SIMMIS_LISTEN` says otherwise.
Shadow writes the port of its own nREPL to `desktop/.shadow-cljs/nrepl.port`.
In the JVM terminal try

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
