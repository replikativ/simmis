# Run the Simmis resident desktop

The Spindel v2 desktop starts with a shared team, a private research studio,
[personal assistant rooms](room-agents.md) and a
durable intake process. A reviewer and a colleague can use the same workspace
through the browser or a local MCP client. See the [migration map](desktop-migration.md)
for what is still missing.

**Use fictional data only.** A fresh profile starts with 500 synthetic units.
The host installs a simulated suggestion handler. Approval records a decision.
It makes no legal determination, sends no message and calls no external model.
[Studio Runs](room-agents.md#iicd--governed-runs-and-contextual-attention) have a local rehearsal
and a separately enabled external route.

## Launch

Use Linux, JDK 22, Clojure CLI, Node 22 or later, npm, OpenSSL and flock.
From the repository root run

```sh
npm ci
npm ci --prefix desktop
./scripts/intake-desktop.sh
```

The first build and JVM startup can take several minutes. The launcher prints
the path to the private reviewer account and the server prints the ready URL.
Open [the desktop](http://127.0.0.1:47295/?workspace=inbox). Use the email
and password from the local account file. Ctrl-C stops the server. Reuse
the bundle with `./scripts/intake-desktop.sh --built` after an unchanged build.
Set `SIMMIS_DESKTOP_PORT` to use a different loopback port.

### Optional local reviewer login

On a trusted development machine with fictional data only, launch with

```sh
SIMMIS_DEV_AUTOLOGIN=reviewer ./scripts/intake-desktop.sh --built
```

This gives **any client that can reach the loopback port** reviewer access
without a password, including the ability to request an MCP session. Do not
forward the port or enable this on a shared machine. The ordinary launcher
requires credentials. Restart without the setting to restore that behavior.

A fresh tab signs in automatically. A reviewer tab that receives an expired
session after restart reloads and signs in again. Unsaved drafts can be lost.
Sign out to stay on the login screen in that tab across reloads, including
when testing as the colleague. Open a fresh independent tab to resume automatic
login. The browser uses the usual session and never receives the account password.

Run `./scripts/test-resident-desktop.sh --built --autologin` for the isolated
browser exercise. The normal rehearsal always disables the setting.

The profile is `${XDG_STATE_HOME:-$HOME/.local/state}/simmis/team-desktop`.
Keep this directory private and at a stable path. It is independent of the
older desktop and workbench. No old accounts, budgets or data are imported.

The reviewer uses `account.edn`. Open an independent browser session for
`colleague.edn`. Both can see all fictional enquiries in this team. Only
the reviewer can assess, decide and change membership. Withdrawing access
ends the colleague's session. A fresh login is needed after restoration.

## Room panes

The reviewer sees **Team room** and **Memory** in the shared team, plus
**Research studio** and **Studio notes** in a separate private store.
The colleague sees only the shared room. The private studio has its own
conversation, checklist and receipts, with no intake worker or assessment
grant. Campaign comparisons under **Research** remain shared.

Open **Studio notes**, use **Duplicate Studio notes** in the tab bar, edit
both copies and swap columns. Drag a tab onto another to exchange their
positions. Expand **Document context** to see the revision and jump to chat. Each pane retains its own draft and both
observe the same committed revision. Switching tabs changes the set of rooms
requested by the subscription. A restored or linked tab must survive a fresh
roster check. A link such as `?workspace=memory.studio~1` identifies a copy,
and contains no access grant. The browser stores layout preferences locally.
The [IndexedDB experiment](browser-replica.md) is a separate test build.

### Compare a private room and a shared Memory

1. Sign in as the reviewer and choose **+ Add team**. Name it **Case
   review**. Open it under **Teams**. It has its own Dvergr store and an
   editable notes page. The local Guide is available. Creating a room grants no model or tool access.
2. Open **Room context** and **Attach from Team room · read only**.
   Select **Use Memory by default**. **Open checklist** now follows that
   path. The private room's own notes still appear under **Memory**.
   **Document context** shows the rooms through which you can reach this
   Memory. The colleague sees the team path only.
3. Shift-click a different destination to open it alongside. Duplicate a
   document into a third column. Each stack has its own active tab. Use the
   move button with the keyboard, drag tabs to exchange them, or swap the
   first two stacks. **Join columns** keeps the focused pane. Context opens
   below split panes. Resize it with the divider or its Up and Down keys.
   A wide single pane also offers a right dock.
4. Pin the shared path. Detach it in **Case review**. The pin goes away.
   Reattaching produces a new reference. Choose a default explicitly after
   removing the old default. Proposals in the original team remain there.

Each room retains a native checklist and a main-branch Geschichte file
store. An attachment exposes the approved checklist when one exists, plus
that Memory's files and their history. The originating conversation, pending
proposals and intake wallet stay with the original room.

### Browse without leaving a conversation

Select the triangle beside a Memory to load its top-level entries. Expand
folders inline or use ↳ to focus a folder and the breadcrumbs to climb back.
Enter part of a filename or path and press Enter. Search covers the whole
Memory. Clear the search to return to the tree. Each open branch or search
uses one of 16 active directory requests. The host sends up to 100 entries
per page. Listing and searching read the published tree metadata and never
fetch Markdown bodies. The host still walks the tree for these operations.
Opening the Memory title shows its overview with the complete path list.

Click a file to open a document tab in the focused column. Click again to
reuse that column's tab or Shift-click to open alongside. The same filename
under two different folders has two addresses. A read-only route under a
Memory carries its own room and grant generation. Use **Document context**
to inspect its linked teams, revision and indexed backlinks. Backlinks cover
up to 100 matching paths. The host indexes wiki occurrences on publication, excluding literal examples
inside code and comments. See [Memory identity](memory-identity.md) for the
headless outline and block lookup contract. Start with a fresh development
profile. Stores with commits predating the index require a separate rebuild.
The Markdown reader displays common formatting and code. Write
`[[Procedures/Follow-up|callback procedure]]` to show **callback procedure**
as an inline link to `Procedures/Follow-up.md` in this Memory. Use the
exact path from the Memory root. Missing targets remain inert. The current
reader opens the page only, even when a heading fragment is present.
Embedded HTML and external images stay inert. Open **•••** next to the
title for **View source**, **Edit file** and **Discuss revision** when available.
Revision history opens separately. For notes with a leading Markdown
`# Title`, the first heading appears once in the document header.

For an Obsidian vault, treat this as a Markdown subset. A link label works
independently of YAML aliases. Front matter is preserved as text. There is
no basename search across folders, short Obsidian block IDs, attachment import or
GitHub synchronization in this desktop. The text write limit is 32 KiB per file.

Use the plus row under each section to create a private resource at the root.
Use the plus beside a parent to preselect it. A child Memory is independent
of both a folder inside a Memory and a read-only attachment to a room.

### Give a paragraph its own identity

Hover or tab to the left margin of an ordinary note. Select the handle
beside a paragraph, list or fenced cell. **Make block** saves an identity
in the file. The diamond opens its details in **Document context**. Use
**Copy block reference** to paste a link into another note in this Memory.
Replace the word `block` after the pipe with a human label. Save the note
and click the link to jump to its target. **Move block** moves the whole
group, including nested groups, into an existing file. The same link
continues to work. A path-only link still opens its original file.

For typed annotations use **All files → Schemas → Set up CRM** in a Memory
without a managed schema. Select a diamond and **Add block properties**.
For example, selecting Customer exposes inherited Person and Party
properties. These annotations describe a passage. To create a business
record, use **Contacts & matters**. See [the editing contract](memory-identity.md)
for the Clojure and MCP operations and limits.

### Edit and run a notebook

Open a Markdown file in a room's own Memory as the reviewer. Click directly
in a Clojure cell or a paragraph to edit it. Click another region to continue
in the same draft, including the prose below a cell. One editor is active at a
time. Switching regions starts a new native undo history. Save commits the
whole file. **Inline** reveals Markdown syntax on the active line.

Click a resolved wiki link to open its target. Use Back to return to your
draft. Inside the active editor, Alt-click the link to place the caret or
use the arrow keys to edit its spelling. **Markdown** also lets you edit
links in the full source.

In space-indented bullet lists use Tab and Shift+Tab to move an item
with its children, Enter to continue and ordinary undo to reverse an edit.
On a blank or plain line Tab indents and Shift+Tab removes indentation.
Press Escape followed by Tab to move focus out of the editor.
**Markdown** switches to the entire draft with line numbers, including the
title and fences. **Back to note** returns to the rendered note. With
unsaved text the server parses the draft for display without committing
it. You can continue editing inline. If a block delimiter is incomplete,
correct it in source before switching back. Use **Edit file** to start directly in that mode. Type `[[` for suggestions from the first 100 paths.
Use tree search for other paths. **Save file** commits to Geschichte.
**Autosave** is opt-in for an existing file and waits for its preceding
receipt. A changed head stops autosave. Review the other version before
continuing. **Continue on latest** is available only if the saved text of
this file has stayed identical. A draft is local to its tab and session.

For a synthetic example, save the following as `Reports/Intake.md`.

~~~~markdown
# Review queue

These are fabricated counts for a staffing exercise.

```clojure
(def queue [["Ready for review" 7] ["Missing contact" 3] ["No summary" 2]])
(simmis.report/bars ["Queue" "Cases"] queue)
(reduce + (map second queue))
```
~~~~

Click directly in an ordinary Clojure cell. Press Ctrl+Enter (Cmd+Enter on
macOS) or click **Run cell** to evaluate it without closing the editor. Empty
or nested fences can open the whole file for editing instead.

* **Run cell · private draft** sends the displayed code to the personal room
  REPL. Its private execution receipt retains the code. Running does not save
  the file. If enabled, autosave continues independently. For drafts over
  4,000 characters, save first.
* **Run cell · line …** runs the unit admitted at the saved revision.
  **Show executed code** reveals the exact input behind a result. Editing
  the input marks the earlier output as a previous result.

Saving never evaluates code. The personal REPL history retains recent
receipts after a draft is closed. For the original example expect a
bar chart and 12. During a rerun the previous result stays visible when available. In **Document context → Personal REPL**, enter
`(simmis.report/table ["Queue" "Cases"] queue)` and press Ctrl+Enter. Open
the result in the history. The cell and scratch prompt share your private
Dvergr document session for this room. Other rooms and Guide have separate
interpreters. A restart or quarantined session loses definitions. The
receipts survive. Reading a page or receipt never evaluates code.

A report accepts a vector of 1–10 unique, nonblank column names and a vector
of 1–50 equally wide row vectors. Cells may be strings, finite doubles, safe
integers, booleans or nil. Use up to 60 characters per heading, 240 per text
cell and 4,000 across text cells. Bars require a label and a nonnegative
number. Only one report can be emitted per evaluation. Controls and markup
cannot be embedded. A report is private execution output. Citing a revision
shares the source location with people who already have access. It does
not publish results.

The server selects up to 24 closed `clj` or `clojure` fences or the entire
saved `.clj`, `.cljc` or `.bb` file. All run in the same SCI dialect.
Other source types are for editing and inspection. Managed records,
standalone Memories and read-only mounts have no saved execution action.
The worker uses a three-second cooperative timeout and bounded output.
Use trusted fictional inputs only. SCI in the server JVM does not provide
process isolation. Interrupted work has an unknown outcome. Inspect the
original command before considering a fresh evaluation.

### Read and discuss work

Open **My assistants** to try Vár. In **Room context → Add an agent**, add
a local reviewer and choose when it should respond. The [agent walkthrough](room-agents.md)
covers multiple replies, mentions, isolation and recovery.

In a team or thread, type `/` to quote the latest visible post or draft a
Guide request. Enter selects a suggestion. Enter again sends the draft.
Shift+Enter inserts a newline. **Cite file** browses attached Memories and
inserts a path pinned to its grant generation and revision. Search by path
with Enter. Check the draft before sending. **Guide activity** records the
program identity and checklist used for that reply, even if fields change.
Public activity groups expose up to 32 action descriptions with status.
Prompts, private reasoning and tool payloads stay out of the projection.

Hover over a message or use Tab to reveal **Reply** and the thread action.
Touch layouts keep the controls visible. Guide status lives in Room context.

**Earlier messages** expands the visible history from 50 to 200, then pages
backward. Expansion pins the upper boundary. Use **Newer messages** to
advance or **↓ Latest** to follow live messages again. The reader's place
is local to the mounted transcript. In **Campaigns**, discuss a completed
comparison in Research studio, post the draft, then choose **Inspect
comparison** to reopen its evidence without starting another run.

### Rehearse a fictional consultation

1. Choose **+ Add memory**, enter **Practice files** and choose **Studio
   notes** as its navigation parent. Open the new Memory. There is no
   additional chat or implicit grant. Only the reviewer owns this Memory.
2. Select **New file**. Save `Notes.md`, then `Procedures/Welcome.md`
   with the text `Review [[Notes]]`. Follow the link, edit the note and
   use **Revision history** to reopen an earlier version. Historical files
   are read-only. **Return to latest** opens the live file.
3. Choose **All files**, then **New form template**. Review the example JSON in the Markdown
   editor and save it under `Types/matter.md`. Enter **Priya Example**,
   choose **In review** and create the record. Both the browser and MCP use
   the same validated save. Records live at `Records/<uuid>.md`. The schema
   defines required text and choice fields. A changed definition leaves
   existing records readable against their pinned schema. Migration needs a
   separate decision. There is no automatic link to a real case or mailbox.
4. In **Research studio**, open **Room context** and attach **Practice
   files** read-only. Open the attachment and select **Welcome.md**.
   **Discuss revision** adds a reference to the conversation draft. Review
   and post it. Following the reference opens that exact revision through the
   current attachment. Detaching invalidates the path and leaves the owner's
   original intact. The message text itself remains part of room history.
5. In chat, send `@guide intake name contact`. The local Guide identifies
   the missing field. Send `@guide research callback delays` for a research
   outline. Open its thread and type a reply. The thread tab addresses the
   root automatically. **Reply** can select a particular descendant and
   cancelling that selection returns to the root. The room retains its own
   draft. The Guide only sees an explicitly addressed message. It has no provider,
   tool, document or wallet grant. It cannot make an intake decision.
6. Open **Room context** to inspect the actual SCI Guide, pause or enable
   it, and browse the separate imported room starter. The host verifies the
   [pinned bundle](../starter/is/simm/documents/starter_bundle.clj) offline.
   It imports source once and preserves local changes across reopen. Importing
   `user.clj` never executes it. Only bundled speakers run here.

Use fictional examples in a private room for case records. Files in the
Team room and their history are readable by both demo identities. The local
reviewer can commit files directly. The checklist still uses proposal review.

## Walk through the team workspace

* **Inbox** shows a fictional consultation email and open work. Assess the
  email and open the resulting enquiry. The source and version determine
  its identity. Repeating the import recovers the existing case.
* **Team room** shows chat, recent decisions, available assessment units
  and membership controls. Propose a checklist change in **Memory** from
  the colleague session. Approve it as reviewer and observe both screens.
* **Campaigns** compares weekly budgets in EUR for Kettle & Pine. A blocked
  warehouse changes the profit estimate. Save a candidate. In **Research**,
  reject it, branch a comparison and save another plan. Inspect the evidence
  and the parent ID. Neither approval nor rejection purchases advertising.

The [study fixture](../runtime/resident/is/simm/desktop/warehouse.json)
extracts scenarios and demand draw count from
[Foerster Marketing's recorded report](https://github.com/replikativ/foerster-marketing/blob/6214db991e8e29512cb7fe85174d25f1eddef5c2/results/kettle-and-pine/warehouse/report.json)
under the [Apache 2.0 license](licenses/foerster-marketing.txt). Simmis adds
the source commit and report digest. Run `python3 scripts/warehouse-fixture.py`
with that repository adjacent to verify the projection. The comparison uses
four weeks of spending and five of carryover. The upstream study pairs the
1,000 demand draws with capacity samples in 4,000 simulations per state
(seed 101). This desktop does not refit the model.

## Local MCP

With the desktop host running, configure a stdio client to execute
`python3` with the absolute path to [desktop-mcp.py](../scripts/desktop-mcp.py).
Use the same state directory and port as the launcher. By default this
uses the **colleague** account. For tests only, `--reviewer` gives the client
the full demo reviewer identity. There is no separate delegated agent identity.
A program with local filesystem access to both accounts can read both.

Discover tools with `tools/list` and accessible rooms with `simmis_rooms`.
The directory lists authorized paths and their generations. For a linked
read, pass `room`, `memory` and `generation` to `simmis_document`.
The reviewer can call `simmis_create-room` with a UUID command, title and
the current directory version as basis. The UUID also identifies the new
room. An optional `parent` names an existing room in the directory. The new
room is still private and receives its own conversation and store. Navigation
does not grant membership, delegate funds, fork an interpreter or copy files.
Use the returned `native` ID for its Memory. Never infer it from the room ID.
Use `simmis_link-memory` with a new command, basis, destination room,
source Memory and mode (`attach`, `default` or `detach`). Recover these two
administrative receipts in `studio`. A room's native checklist remains the
explicit target of workspace, propose and resolve even when a different
read-only path is the navigation default.

Pass `"room": "studio"` to workspace, post, propose, resolve and receipt
for the reviewer-only room. Omitting the room selects `team`. The room scopes
the command ID, so always retry against the original room. Read `simmis_workspace` for the checklist
basis, then submit `simmis_propose` with that basis, a new UUID in `command`
and the replacement `text`. Keep the exact request for retry. The human sees
the proposal in Memory. `simmis_receipt` checks the caller's own team command
ID. Enquiry assessment and decision have their own journal. Retry those with
the original event or command and revision. The host rechecks rights for
every operation. The reviewer can explicitly use a private SCI document
session. The Guide has no interpreter or network grant.

### Collaboration operations

Use the identifiers and generations returned by `simmis_rooms`. In a trusted
Clojure host, remove the `simmis_` prefix and pass the keyword to
`is.simm.desktop.operations/invoke!`. The browser uses this same catalog.

| Operation | Arguments and result |
|---|---|
| `simmis_create-memory` | UUID command, title, current directory basis and optional parent Memory. Read direct ownership from `owned`. |
| `simmis_files` | Memory ID and generation. Include room for an attachment. Omit room for direct ownership. Optional path and revision select one file. Use `focused` with a path to receive only linked file metadata alongside the document, backlinks and history. Use `folder` (root `/`) or `search` for metadata and pass `next` as `after-path` to continue. Reuse `if-head` only for an identical request. |
| `simmis_save-file` | Same scope, UUID command, path, text and observed revision as basis. Empty stores use `"empty"`. Reuse the entire command for retry. Secondary attachments are read-only. |
| `simmis_file-receipt` | Check your command in the authorized Memory without writing. |
| `simmis_workspace` | Optional room, thread root UUID and exclusive before-message UUID. Pass the returned `older` cursor for another page. Use `anchor` instead of `before` to include a specific public message at the end of the page. Thread results also carry the authorized root. Optional `limit` is 1–200, default 50. Reuse it with `anchor` set to `newer`. The final forward page may overlap. |
| `simmis_evaluate` | Reviewer only. Pass room, native Memory ID, generation, path, the document revision as basis, one saved unit ID from `document.units` as unit and a new UUID command. |
| `simmis_repl` | Reviewer only. Pass room, text and UUID command for a scratch expression. |
| `simmis_execution` | Query your own receipt by room and command. Check execution status and optional report. An admission receipt alone does not establish success. |
| `simmis_post` | Room, UUID command, text and optional reply-message UUID. Mention a named agent, use `/ask @handle` for manual responses or start with `@guide` for the Guide. |
| `simmis_ask-model`, `simmis_model-run`, `simmis_stop-model` | Explicit private room request, status and cooperative cancellation. See [Studio Runs](room-agents.md#iicd--governed-runs-and-contextual-attention). |
| `simmis_add-agent`, `simmis_set-agent` | Manage local assignments using the workspace agent-version as basis. See [room agents](room-agents.md). |
| `simmis_program`, `simmis_set-guide` | Inspect the bundled source and empty effect table. Change enabled state with room, UUID command, enabled boolean and current guide-version as basis. |
| `simmis_source` | Room for starter metadata. Add path and revision for verified source at the installed head. |
| `simmis_recover` | Explicitly finish your interrupted room installation in studio or your local speaker post in the original room by command ID. A passive receipt only confirms the original entry. |

Markdown is limited to 32 KiB per file. [Typed wiki pages](memory-properties.md)
share one definition with standalone forms and Datahike tables. Open a type
path through `simmis_files` to query its rows with `property` and `equals`.
Read a page with `as-type` to preview the assignment before saving.

## Run a room program at the REPL

From `runtime/` start `clojure -M`. This runs the [team program](../runtime/resident/is/simm/rooms/team.clj)
in an isolated SCI resident. The two host operations simulate execution and
acknowledgement locally. No model or desktop session is needed.

```clojure
(require '[dvergr.room.resident :as r]
         '[is.simm.rooms.host :as rooms])

(let [ops {:execute {:invoke (constantly :completed)}
           :ack {:invoke (fn [request] (println "Acknowledged" request))}}
      opts (rooms/resident :team (rooms/source :team) ops nil)
      session (r/open! (assoc opts :initial []))]
  (try
    (prn (r/step! session {:id 1 :request [:delegate :research]}))
    (prn (r/step! session {:id 2 :request [:wait]}))
    (prn (select-keys (r/observe session) [:state :position]))
    (finally (r/close! session))))
```

The first step returns `:completed`, the second returns `:wait`. The observed
state is `[[:delegate :research] [:wait]]` at position 2. Each step feeds
one input to the same Spindel task. The [campaign host](../runtime/resident/is/simm/rooms/team_host.clj)
validates the current lead, enforces ordering and bounds work in the real
exercise. This example uses volatile state. A durable resident also needs
host-controlled storage, workflow ID and revision.

For an embedded desktop host, call `is.simm.desktop.operations/invoke!` with
the host, authenticated actor, operation keyword and arguments. For example,
`(ops/invoke! host actor :workspace {:room "team"})`. Obtain the host and
actor inside a trusted session. A separate REPL can use the stdio MCP bridge
to interact with the running desktop without opening its stores again.

## Rehearse intake corrections

1. Choose **New enquiry**. Enter a fictional name and reason for consultation,
   leave contact blank and choose **Check enquiry**.
2. Enter `alex@example.invalid` and choose **Check changes**. Review the
   suggestion and approve or decline it.
3. Open **History** and inspect the sequence of events. Use **Split columns**
   to see both perspectives, pin History and reload. A history entry opens
   the corresponding enquiry.
4. In a second signed-in tab edit the same enquiry. When another revision
   arrives, the first tab preserves dirty fields until you choose the latest
   revision. Unsaved drafts are in memory. **Retry submission** reuses the
   pending command if a response was interrupted.

## Application boundary

The [launcher](../scripts/intake-desktop.sh) holds an exclusive profile lock.
The [host](../runtime/resident/is/simm/desktop/intake.clj) restores journal
owners before accepting requests. A stable grant receipt prevents a new mint
on each boot. The host selects the stub and transfers only the remaining
balance. A paused desk needs supervised recovery. See [delivery and
recovery](intake-room.md#continuous-intake-and-restart).

The local [server](../desktop/src/is/simm/desktop/server.clj) derives the actor
from the local session. It accepts same-origin EDN requests and local JSON MCP calls on loopback.
Sessions expire after eight hours or a host restart. The browser keeps the
session and unresolved synthetic command in tab storage. Layout preferences
are saved per actor. A pending command can survive sign-out in that tab
and can be reconciled on the same account. Do not use a shared browser.

Spindel observes committed changes. The server captures the notification
cursor before reading the room. A long poll wakes on change or after 20 seconds
to reconcile service health. Where Web Locks are available, tabs on this
origin take turns waiting on the same cursor so idle subscriptions leave
HTTP/1.1 connections free for actions. Each tab fetches its own authorized
projection. Initial reads and commands bypass the lock. Browsers without
Web Locks still poll independently and many tabs can delay writes.
The journal position determines which changed
enquiries to send. A gap or reconnect causes a fresh read. The browser can
retry a command explicitly. Merely viewing a queue cannot start work or debit
a grant. History is enquiry history, separate from experiment ancestry.

## Test

Run `npm ci` at the repository root. Install the Markdown reader and browser test dependencies with `npm ci --prefix desktop`. Set `CHROME_BIN` to the executable
if Chrome or Chromium is outside the PATH. Run
`./scripts/test-resident-desktop.sh` to build the production bundle. Use
`--built` to exercise existing assets instead. The rehearsal
creates a temporary profile and checks live updates, a lost approval
recovered through MCP, interrupted chat, membership withdrawal, campaign
lineage, host restart and duplicate email import. The regular demo profile is untouched.

Run `clojure -M:test -m is.simm.desktop.suite` from `runtime/` for host, source, conversation and file tests.

For pure state, layout and notification tests only, run
`clojure -M:test -m is.simm.desktop.test-runner` from `desktop/`.

## Contacts and matters

Use fictional data in a private writable Memory. Open **All files** and
choose **Set up CRM**. Reopen the catalog at `Schema/managed.edn`.

1. Select **Person**, expand **Customize Person** and add the text property
   `preferred-language`. Add a derived role such as `subscriber` to see the
   same property on its form. New properties are optional.
2. Select **Customer**, click **New record**, then add **Partner**.
   Fill in the name once and set Customer status to Active. Add a wiki link
   in the notes. Save, follow the link and check the backlink.
3. Under **Contacts & matters**, choose **Customer**, filter Customer status
   by the exact value Active and save a view named Active clients. Open
   `Collections/Active clients.edn` to repeat that selection on current data.
   Saved columns are fixed at creation. Open history for a past result.
4. Create a **Matter**, search for a client by name or record ID and select
   the result. Add a Document or Deadline referencing that matter. A due
   value is text. The demo sends no reminders and makes no legal decision.

The Clojure entry point is `is.simm.desktop.operations/invoke!` on an
authorized workspace. MCP exposes the same operation names prefixed with
`simmis_`. Use `rooms` for the route and generation, then `files` for the
head. A standalone owner omits room. Supply a fresh command UUID and the
observed head as basis for each change. Retry an ambiguous write with the
same arguments. Inspect `file-receipt` after reconnecting.

* `install-crm` and `extend-crm` write `Schema/managed.edn`. Extensions
  take `as-type`, `property` and `kind` (role, text, integer or ref).
  A ref also takes a target role.
* `files` on that path returns `document.domain` with role memberships,
  field UUIDs and a table. Use `as-type`, optional `property` and `equals`,
  then `after-path` from the previous table's next cursor. Pin the revision
  across pages. Send comma-separated `editing-roles` and optionally
  `reference-search` to request choices for an editor.
* `save-entity` writes `Entities/<uuid>.md`. Its text is a JSON object with
  roles, values keyed by field UUID, and body. Values are strings or lists
  of strings. References use record UUIDs. `save-collection` takes the role
  and optional equality filter at `Collections/<name>.edn`.

## Room workflows and evidence

In **Room context**, inspect Guide and open **Guide checklist**. Review and
install `contact summary consent`. Send `@guide check contact summary`.
The local speaker reports the missing key. It cannot verify the values.
The `program` operation exposes the source and version. Use that version
as basis for `install-checklist` or `set-guide`. The original post pins the
installation receipt, including when delivery resumes after a restart.

In **Campaigns**, **Run comparison** starts an offline Studio experiment.
Open a case to inspect its Attempt, parent Run, worker and settlement.
Select an earlier comparison by date, download the summary or start a
Research studio draft. Review the draft before posting. Three cases
cannot establish a winner. The recorded warehouse study is independent.

Use `benchmark` with room `studio` and a command UUID. Check
`benchmark-receipt` for admission and `scorecard` for the report, optionally
by exact ID. Observing a result starts no work. Resume an interrupted
comparison with the same command. Restart recovery can publish a certified
result without rerunning its workers.
