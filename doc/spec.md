# Specification

What Simmis is, what it promises, and the one way in which it does each thing. The
[guides](README.md) explain how to use it. Read this page before you change something.

* Rules have numbers, so that code, tests and reviews can name them. A number is never used again.
* A rule without a mark holds today. It names a test, or the code and "no test". A **Gap** says
  where it does not hold yet.
* **Planned** is agreed and not built. A guide must not describe it as if it were.
* What is not decided is under [Open](#open).

A change that breaks a rule, closes a gap or builds something planned changes this page in the
same pull request. A [test](../runtime/test/is/simm/desktop/spec_test.clj) checks that the names here exist.

## What it is for

People and agents work together in rooms, on files that keep their history. On top of that,
businesses share simulations that have been checked, and build their own models and automation on them.

Four things describe a business, and everything else is a view of them:

| | says | example |
|---|---|---|
| Type | what there is | a tool, a loan |
| Action | what we can do | lend a tool |
| Model | what happens by itself | customers arrive, a ferry is late |
| Page | how people see it | the tool with its loans and a button |

An action computes a change and does not make it. So the same action works for real, in a proposal and in
a simulation. These principles keep the whole simple:

* **P1** Operations in Clojure are the contract. The browser, MCP and Git are ways to use them and
  allow nothing more. No test: `operations/invoke!`
* **P2** There is one mechanism for each concern, listed [below](#one-mechanism-for-each-concern). What replaces another
  one deletes it in the same pull request. Simmis uses only public Dvergr APIs.
  If a capability is missing, extend its owner in Dvergr first. Private Vars,
  undocumented hooks and mutable Room internals are outside the contract.
  While Simmis is alpha, nothing converts old data. No test.
* **P3** Forks and worlds are how Simmis works inside. People see proposals, drafts and
  copies. No test.
* **P4** What nobody has set up is not shown, and has a safe default: the owner decides, and agents ask. No test.
* **P5** Perspectives are global by default. Opening one from the sidebar starts
  with everything the signed-in person may see for that purpose. A room is an
  optional filter. A shortcut in a room may open the same perspective scoped to
  that room. Show the scope and give people a way back to the global view.
  Switching tabs preserves an explicit selection. Selecting several rooms changes
  only the person's view. It gives no room, agent or integration any new access.
  `session_test/history-is-visible-and-path-scoped`, `workspace_google_test/team-calendar-follows-changes`
  **Gap** Accounting lists the available books but still opens the first book's
  report. Books with different units must not be silently added together.

## Words

| Word | Meaning |
|---|---|
| Perspective | A system-wide view of the work a person can see, optionally filtered to one or more rooms |
| Instance | One running Simmis with its people, rooms and admins |
| Organization | A room and the rooms that follow it (N2). **Gap:** the guides and some screens still mean the whole instance. |
| Room | People, agents and a conversation, with one owner |
| Memory | Versioned information with one owner. Capabilities describe how to use it. File Memories can attach to rooms. A private conversation Memory shows selected mail while access lasts (R13). A shared mirror gives a room read access to one approved external version (R18). |
| Conversation | A room thread or a group of messages at a source. Showing mail together with a room keeps their audiences separate (E7–E9, E14). A Telegram group shares the main chat (E11). |
| Block | A part of a page: a section, a paragraph, a list item. The page is the outermost one. |
| Record | Something with types and properties. Today that is always a page. |
| Proposal | A branch of a file Memory that waits for a decision. One accepts or rejects it. |
| Draft | A proposal before it is proposed. Nobody is asked to decide about it. Text that is not saved yet is called unsaved. |
| Run | A limited piece of work of an agent |
| Model | The rules of a simulation. What agents run on is always called a language model. |
| Simulation | One running history of a model |
| Copy | A second history that begins somewhere in a simulation |
| Credit | What pays for agents |
| Book | The business accounts of a file Memory |

## Who provides what

| Concern | Provided by |
|---|---|
| Time, waiting, forks of running programs | [Spindel](https://github.com/replikativ/spindel/blob/main/docs/guarantees.md) |
| Messages, Runs, their budgets and sandboxes | [Dvergr](https://github.com/replikativ/dvergr/blob/main/doc/spec-v2.md) |
| Chance, inference and what a result vouches for | [Foerster](https://github.com/replikativ/foerster/blob/main/doc/programming-model.md) |
| Files, commits, branches, merges | [Geschichte](https://github.com/replikativ/geschichte) |
| Data and queries | [Datahike](https://github.com/replikativ/datahike) |
| Accounts that add up | Kontor |
| People and rooms, who may, who decides, types, actions, models, what people see | Simmis |

Simmis relies on the contracts of these libraries and does not repeat them. What a library lacks is
added there.

## Rights

* **R1** One function, `organization/can?`, says how people, rooms and Memories are related, and who
  may do what because of it. It denies what it does not know. Everything else that checks can only take
  away from its answer. A membership lookup must match both the room and the person at the same
  database value. Looking up one owner follows the room's owner reference and checks
  management rights at that value. A suspended owner cannot act.
  `organization_test/every-principal-action-and-resource`
  `organization_test/membership-agrees-with-the-room-at-each-value`, `organization_test/owner-at-each-value`
* **R2** Admins manage people. This gives them no way into a room or Memory.
  `organization_test/admins-cannot-reach-private-content`
* **R3** One reaches a Memory by owning it, or in a room that has it attached to read, to
  propose or to write. A request names the way that it uses. `organization_test/sharing-a-memory-through-a-room`
* **R4** Access is checked again whenever something is done, and work that is waiting for it is refused.
  Who gets access back does not get back what was refused.
  A mounted Memory checks its grant at each registry commit. The owner directory
  and a prepared agent catalog may survive a credit write only when Datahike
  certifies the same directory inputs. Changed or absent tracking falls back to
  the current value. Assignment and Memory roots are checked separately.
  `memory_mount_test/a-hold-preserves-the-directory-but-never-a-withdrawn-grant`
  A plain message is admitted when the room accepts its exact content and place
  in the log under the current grant. Its write may finish after withdrawal.
  This grants no right to read the result, retry, reply or start a Run. Each
  further action checks current access. Replies, mentions, addressed deliveries
  and review comments stay on the synchronous path. The server acknowledges
  success only after publication. A retry while the outcome is unknown keeps
  the same command id. At most 64 plain posts per desk can await publication
  outside admission. A full desk refuses new plain posts without queuing.
  Run launch and withdrawal share the organization fence. A withdrawal skips
  idle rooms, rechecks active Runs under the room monitor and cancels those
  that lost authority. A handover also resets the transferred room.
  `server_test/withdrawal-while-a-plain-post-commits`,
  `scenarios_test/interrupting-the-waiter-keeps-the-booked-slot`
  A simulation that somebody watches checks every two seconds.
  Reconnecting retires the earlier connection. Pending admission and actions still waiting to enter
  the simulation on that connection cannot follow the viewer into the new one.
  `organization_test/admitted-work-stops-when-access-changes`, `access_test/a-detached-memory-is-closed-at-once`
  `live_test/a-reconnect-retires-the-previous-connection`
  A fixed audience review expires when membership, a member's account status
  or room ownership changes, even if reversed. An explicit review that follows
  membership checks active readers at use. It expires on owner suspension or
  transfer, even if reversed. Neither policy grants Memory access or revives
  an individual reader's expired admission.
  `organization_test/an-audience-review-ends-even-when-the-same-people-return`,
  `organization_test/following-membership-still-requires-a-current-reader-and-owner`
* **R5** An agent reads a Memory only if the person that it works for and the owner of its room may
  both read it. `organization_test/agent-authority-follows-both-people` On their next Run, agents
  reach the file Memories their room can reach. See E8 for conversations. A Run keeps its
  original ceiling for every path, including those outside the prompt.
  Withdrawal or replacement closes that path. An agent can read all or part of a large file by
  its path at a published revision. Its rights are checked again before returning the bytes.
  Opening a query source selects a published Memory commit. Each use
  rechecks the grant and resolves that exact commit, without taking the
  file writer's lock. Opening two sources separately does not guarantee a
  simultaneous snapshot across independent Memories.
  `files_test/a-pinned-query-does-not-wait-for-publication`,
  `files_test/interrupted-preparation-does-not-leak-to-the-next-edit`
  An idle workspace may attach a newly authorized Memory before its next Run.
  A revoked or missing attachment cannot resolve to scratch or to a host path.
  A new Run can omit a withdrawn attachment. The change cannot drop a guard
  from an existing review or erase what the agent already learned (R9).
  `memory_fs_test/an-absent-memory-never-resolves-to-private-scratch`,
  `memory_mount_test/withdrawal-closes-a-cached-mount`,
  `memory_mount_test/reject-dirty-origin-and-missing-binding`,
  `run_tools_test/an-agent-reads-selected-large-file-bytes`
  `run_proposals_test/an-authorized-attachment-beyond-the-prompt-can-be-proposed`
  `discovery_test/a-runs-rights-have-a-ceiling-even-outside-the-prompt` `asking_test/an-agent-reaches-what-its-room-gets-later`
* **R6** A room or a Memory is handed over only to somebody who can read it already. Private rooms are
  never shared. `organization_test/private-rooms-are-never-shared`
* **R7** A link names a place and gives no access. `layout_test/shared-links-never-follow-a-new-grant`
* **R8** A hidden file is hidden in every version, for everybody, and leaves on no way.
  Git LFS stops serving a Memory while it has hidden files.
  `hidden_test/hidden-everywhere-until-shown`,
  `git_server_test/hidden-files-leave-by-no-clone`,
  `git_server_test/large-files-belong-to-one-shared-repository`
* **R9** What agents keep and what a room records of them can quote every Memory that they used. The
  records are open to who may read all of those, and to the owner for the time that the room was theirs. When
  a room changes hands, its agents start with a fresh workspace.
  `asking_test/what-an-agent-keeps-is-not-for-everyone`, `asking_test/a-new-owner-starts-with-fresh-agents`
* **R10** A personal GitHub connection belongs to one person. Only that person can
  choose it for a Memory they manage. Room access, administration and handing over
  a Memory give nobody else the use of it. Replacing a token ends outstanding
  reviews. Removing the connection or suspending the person ends its use everywhere.
  The host keeps the token encrypted outside Memories and uses it only to read the
  selected GitHub repository. `git_exchange_test/github-credential-lifetime`,
  `git_exchange_test/personal-github-access`
* **R11** The room calendar works without a connected account. Day, Monday through
  Sunday week, month and year use one interval in the selected time zone for
  recorded messages, timed events and authorized scheduled checks. Default to
  UTC. Timelines can switch to the browser's named zone, including across room
  filters and message pages. Resolve both midnights independently. Published
  journal pages and all-day events keep their written dates in every zone.
  Weeks use daily pages. A skipped date keeps its civil entries and has
  no timed activity. `temporal_test/local-calendar-boundaries`,
  `temporal_test/skipped-date-keeps-navigation`, `conversation_test/public-window-and-addressed-replay`
  `temporal_test/weeks-cross-month-and-year-boundaries`, `upkeep_test/scheduled-wiki-uses-published-neighborhood`
  Timelines opens across readable rooms (P5). The calendar combines their
  events, visible checks and a bounded page of messages. Each item keeps its
  room identity. Open a room for its journal and message paging.
  `room_calendar_test/only-selected-readable-rooms-compose`
  A room may have several named calendars. Current readers see each shared
  label even when the calendar is empty or unavailable. Approval, refresh and
  removal are independent per calendar. A stale or failed source serves no
  events and makes the combined schedule incomplete. The earliest expiry
  applies to the combined view. `room_calendar_test/named-sources-outlive-empty-event-lists`,
  `room_calendar_test/freshness-after-sequential-reads`
  A room assistant may offer a timed entry under its answer. A suggestion
  reserves nothing. Only the person who asked, while still able to contribute,
  can edit and add the entry, decline it or undo the addition. No standing
  permission applies. Show the title, both times with explicit offsets and
  any suggested participants to the room. Limit the elapsed time to 24 hours
  and keep both local and UTC endpoints within years 1 through 9999.
  Replay decisions from the room journal. Include accepted entries in Timelines,
  the room's team gap checks and calendar downloads. Personal and group checks
  retain their separate scopes. A room entry never changes a connected calendar.
  `reading_test/a-scheduling-suggestion-needs-its-requester`,
  `room_calendar_test/room-entries-preserve-coverage`,
  `work_test/a-room-entry-survives-restart`, `temporal_test/room-entry-export-range`
  Adding a room entry alone never issues a meeting invitation or authorizes transcription. `server_test/a-calendar-is-read-through-the-selected-room`,
  `room_calendar_test/one-complete-room-schedule`, `workspace_google_test/team-calendar-follows-changes`
  Show overlapping events once per agenda and count them on each covered day.
  Week by hour uses the same visible schedule and selected zone. Split timed
  blocks at clock changes and keep occurrence times intact for downloads.
  Within each date the agenda orders timed events by instant, including
  through a repeated hour. `room_calendar_test/local-dates-and-clock-changes`,
  `room_calendar_test/agenda-keeps-chronology`
  Show concurrent events side by side, split events across midnight and keep
  all-day dates separate. A selection opens the corresponding day.
  `room_calendar_test/weekly-event-columns`, `workspace_google_test/team-calendar-follows-changes`
  End times are exclusive. All-day dates stay fixed. Timed events can also show
  local time. An ambiguous wall time needs an explicit offset. A partial schedule
  cannot establish availability. `room_calendar_test/calendar-instances-use-their-own-offset`,
  `room_calendar_test/busy-weeks-stay-bounded`
  After adding an entry, its contributor may request a separate copy on
  the primary calendar of one personal account. Require a calendar write
  connection independent of all read grants and a fresh R16 decision over
  the exact account, event and zero to ten explicit guest addresses. Never
  infer guests from participant names. Recheck uninterrupted membership,
  session, entry and connection before dispatch. The provider receives the
  title, times, an opaque identifier and any explicit guests. Keep the
  destination and invitation decision out of the room and agent history.
  Persist a private encrypted claim before dispatch. A confirmed or uncertain
  submission blocks another copy of this entry across accounts and restarts.
  A definitive rejection allows a new decision. Undo removes the room
  entry only. No automatic updates, cancellation or retries.
  `server_test/calendar-copy-needs-its-own-decision`,
  `server_test/calendar-review-binds-the-guests-and-the-account`,
  `workspace_google_test/calendar-write-is-a-separate-connection`,
  `workspace_google_test/primary-calendar-through-local-service`,
  `session_test/calendar-copy-replies-follow-other-tabs`
  A room assistant may look for gaps of at least a requested duration in
  its own room's shared calendars. Recheck the requesting person's read
  access and sharing on each call. Exclude helpers, maintenance and personal
  calendars. Missing, expired or incomplete coverage means unknown. Every
  listed event blocks time. A gap implies neither personal availability nor
  a reservation. `reading_test/a-room-assistant-looks-for-gaps`, `temporal_test/only-complete-schedules-have-gaps`
  Team, personal and group checks accept either one interval of up to 24 hours
  with explicit offsets (UTC results) or working hours across up to seven
  dates in a named zone (local results with offsets). Select weekdays
  explicitly or default to Monday through Friday. End dates are exclusive.
  Resolve each day's boundaries independently. Reject skipped or repeated
  boundaries. All-day events block their listed dates in the search zone.
  Require complete coverage across the search before returning any gaps.
  Report the oldest observation time in UTC. `temporal_test/working-hours-follow-local-dates`
  In My assistants, the owner can show a connected account's primary calendar
  and discover additional readable calendars privately. Discovery returns names
  and choices bound to the account revision. Check the provider list again on
  selection and refresh. A rename updates the displayed name on refresh and
  preserves the selected source and its event identities. Confirm each calendar
  independently with the current password or the paired terminal (R16). Only the owner's desktop Timelines can
  include it. A personal choice never creates a shared team calendar.
  `room_calendar_test/discover-readable-calendars`, `room_calendar_test/secondary-calendar-rechecks-visibility`,
  `workspace_google_test/calendar-read-consent`
  Personal event data never enters room history, agent context, MCP or the
  shared calendar offers. Show private and confidential events as Busy.
  For each displayed calendar, a separate decision under R16 can allow gap
  checks by the owner's assistants in My assistants. Only an owner request
  there may select personal scope. Exclude helpers and automatic work. Check
  current grants at use. Compute across only those calendars, separately from
  team calendars. Return up to five gaps per query, an indication
  of further gaps and the oldest observation time. Missing, partial or stale
  coverage gives no answer. The model sees these results and they can remain
  in history. Revoking checks leaves the private view intact. Stopping the view,
  disconnecting, losing the grant or restarting the host ends both permissions.
  `reading_test/personal-gaps-use-the-home-owner`,
  `server_test/personal-calendar-belongs-to-my-assistants`
  A calendar owner can separately approve group checks for one shared room
  under R16. The choice covers current and future members, while the owner
  remains a member. The approval binds one uninterrupted membership and one
  displayed calendar. Leaving and rejoining requires a new decision.
  Stopping a room grant leaves other grants and the private view intact.
  `server_test/common-gaps-need-each-members-permission`
  A person asking a room assistant can name one to nine other members by
  handle. Include the requester automatically. Exclude automatic work and
  helpers. Recheck all memberships and approvals at use. Use only calendars
  approved for that room by these people. Everyone needs at least one.
  Missing people, approvals or complete coverage give the same unknown
  response. Return up to five common gaps, whether more exist and the oldest
  observation time. No individual breakdown, titles, addresses or calendar
  labels enter the reply. Gaps can reveal schedules and answers can remain in
  room history. `reading_test/group-check-includes-the-requester`
  A person may download one listed occurrence or the displayed schedule
  as an iCalendar snapshot. Export only visible titles and times. Private
  details remain masked, all-day ends stay exclusive, and an occurrence
  keeps the same opaque UID across room filters. Identify partial coverage
  before download. Downloads are independent copies and cannot be recalled.
  `room_calendar_test/calendar-identities-survive-filtering`,
  `workspace_google_test/team-calendar-follows-changes`
  With a personal connection (R16), only its owner who also owns the room can
  start sharing the offered team calendar. A separate terminal decision covers
  the calendar, public label, visible fields and all current and future room readers.
  Stop sharing, a change of owner or permission, or a host restart ends it.
  An old refresh cannot publish after sharing ends.
  `server_test/a-room-calendar-needs-its-own-decision`
* **R12** A file copy from a connected source is an independent import. The
  operator can still review and stage a Drive batch offline. With a personal
  permission (R16), the host offers a fixed selection and destination. Only
  the account holder can preview it, into an unattached file Memory they own.
  Preview reads metadata only. A separate paired decision names the files and
  versions, destination paths and Memory, and permits independent retention.
  Recheck the account, selection and destination before saving one bounded
  batch as a draft (C6). A failed or stale import publishes no draft. Disconnect
  cannot recall an approved copy. Only ordinary proposal acceptance changes
  the published Memory. No automatic deletion or write back.
  `workspace_google_test/connected-import-makes-a-draft`,
  `organization_test/private-import-destinations`,
  `drive_import_test/a-connected-batch-is-bounded-and-rechecked`,
  `drive_import_test/selecting-a-drive-is-explicit-and-paginated`,
  `drive_import_test/independent-imports-can-be-versioned-in-a-memory`,
  `workspace_google_test/nested-drive-folder-import`
* **R13** Each connected mail copy is a private, read-only conversation Memory.
  Each offer binds one person, provider, address, scope and file. A Gmail
  account copy requires an explicit offer separate from any folder. Its
  bounded window excludes drafts, spam and trash. Only that person
  can open it. Each tab keeps its own search and thread. Disconnecting ends pending
  reads and invalidates old links even after reconnecting. Other folders stay open.
  Suspension ends access to all of them. No room, agent or administrator inherits
  access. Capabilities grant no rights. A private conversation Memory has no file
  operations, room attachment or default. Provider credentials and message bytes
  stay out of the organization database and file Memories.
  A Gmail offer pins the Google account key. Export checks the same account
  and primary address before reading the cache and again before publishing.
  A replacement account at the same address needs a new connection.
  Refresh checks the selection again before reusing a body. A newer copy time
  alone leaves an open thread readable. A changed copy requires reopening it.
  An incomplete IMAP sync cannot replace a published copy.
  A host can separately offer manual Gmail refresh for a dedicated file.
  The paired owner confirms one replacement of that private copy, including
  small attachments. The default limit is 50 messages. A private offer
  can specify a window of 50 to 200 messages within the same 4 MiB.
  Changing the window requires a new connection and schedule. Show the
  limit before approval. A configured Gmail window requires consent to
  read mailbox change metadata. List the current scope on each refresh.
  Reuse unchanged bodies across pages only with continuous history or
  individual membership checks. An expired private cursor requires fresh
  checks. Keep room review and controlled verification limited to 50
  messages. Missing history still ends controlled access (E8).
  `mail_import_test/incremental-private-window`,
  `server_test/wider-private-copy-keeps-the-room-review-limit`
  Check the active session, connection
  and temporary Google grant (E8) before each request and at publication.
  Withdrawal before replacement preserves the old copy. Disconnect ends
  access but leaves the plaintext file on the host. Refresh grants no
  scheduled access, room disclosure or sending rights.
  `server_test/refresh-a-private-gmail-copy`, `mail_import_test/refresh-a-pinned-window`
  The paired owner can separately approve a seven-day schedule for a
  host-enabled Gmail selection or local Briefkasten folder. Refresh at most
  once every 15 minutes per schedule. This continues after logout and
  restart. Check the original connection before fetching and replacing
  the file. Stop, expiry or disconnect prevents a pending replacement.
  Keep credentials outside the browser and schedule. The schedule grants
  no sharing, sending or extended use of the temporary Google grant.
  `server_test/standing-private-mail-sync`
  The owner may privately preview one message, a thread or the current
  folder or account copy. Show the active readers of a nonpersonal room
  they own. Default to a fixed audience each time a room is chosen. Following
  membership is independent of adding future messages. Show
  sender, visible To recipients, subject, date, text including quotations and
  any incomplete-copy warning. Omit attachments. The preview saves nothing
  in the room and grants no access. With a paired terminal (D1), the owner
  can rehearse confirmation of that preview. A change to the copy, connection,
  room or current readers cancels a pending decision even when following
  membership. Only a separate review can attach selected Gmail text (E8).
  `organization_test/selected-conversation-reference`,
  `server_test/a-mail-account-copy-is-a-distinct-source`,
  `mail_import_test/gmail-account-is-an-explicit-separate-copy`,
  `mail_import_test/gmail-account-continuity`,
  `mail_import_test/gmail-rechecks-the-selected-window-before-reusing-bodies`,
  `mail_import_test/incomplete-mirror-and-missing-or-changed-content-cannot-publish`,
  `server_test/refresh-discards-an-invalid-or-idle-copy`,
  `discovery_test/conversation-targets-stay-out-of-file-workspaces`,
  `server_test/private-mail-selection`, `organization_test/mail-consent-ends-with-the-account-epoch`,
  `session_test/mail-is-only-requested-while-visible-and-connected`
* **R14** Whoever signs in with a password can stay signed in on that browser for 30 days, also when the
  server restarts. The organization keeps only a hash of the cookie. It works under the public https
  address alone. Signing out ends it in all tabs of the browser. A new password or a suspension
  ends it everywhere, and being active again does not bring it back.
  `server_test/a-browser-stays-signed-in-over-a-restart`
* **R15** Whoever reads the mail of an account can choose a new password for it, with a link that works once,
  for an hour. An admin can have one sent to that address, but never sees it, since it opens private rooms. Asking for one
  does not tell whether there is such an account, and changes nothing. The new password signs out every other browser.
  A restart ends all links. Whoever runs a server without a mail account finds them there.
  `server_test/a-forgotten-password`, `server_test/account-mail-without-a-mail-account`,
  `server_test/account-mail-needs-an-encrypted-connection`

* **R16** A signed-in person can connect external accounts in Personal settings,
  one permission at a time. The host enables a provider and permission once
  for the instance. Each person chooses their own accounts. This includes
  people who join later. Confirm a connection with the current Simmis password
  and sign in with the provider. For a person paired under D1, the terminal
  must approve instead. A failed or missing terminal cannot be bypassed.
  Accept the callback only on the path registered for that provider.
  The verified primary address must match. Each permission belongs to its
  owner and a stable provider identity. Renewal can replace a credential
  without replacing the grant or resurrecting a disconnected account.
  Only the host keeps the credential, encrypted. It survives sign-out and restart.
  A connection alone starts no work and shares nothing. Checking it verifies the
  same account and permission. Removing access here, changing identity or permission,
  or suspending the owner ends its use. Reconnecting cannot resume an old approval.
  A private mail sync (R13) or a personal or team calendar (R11) can use a matching
  read connection by separate approval. Gap checks for My assistants and each
  shared room need independent approvals tied to that calendar view. Revocation
  needs no confirmation.
  A calendar write connection cannot start a copy or an invitation by itself (R11).
  Each real reply (E9) still needs its own review and separate sending permission.
  A definitive provider rejection ends that permission even if the person has
  left the check. A temporary outage allows a retry. An open conversation offers
  sending only while the required connections are available.
  `workspace_google_test/instance-connectors-isolate-people`,
  `workspace_google_test/drive-accounts-are-selected-in-settings`,
  `server_test/private-external-permissions`, `server_test/connected-mail-sync`,
  `server_test/connector-permissions-are-independent`, `server_test/permanent-and-transient-refresh-errors`

* **R17** A private file mirror follows one fixed selection and one connected
  person's permission (R16). The owner browses drive and folder names
  and chooses each location in Settings. Bind
  each choice to the owner and current permission. Saving a selection
  downloads no files. Removing it ends access through that mirror.
  The owner confirms each manual refresh as in R16, or a schedule under R19. Keep
  encrypted versions in a separate Geschichte repository. Publish a complete
  inventory with explicit skips and its checkpoint together. Interrupted
  work cannot replace the head. A newly authorized attempt may reuse complete
  encrypted downloads only for the same grant, selection, file, representation
  and revision after rechecking the current source. Drop stale work on
  removal, restriction or reversion. Follow file IDs across renames and remove
  missing or restricted content from the current tree. Check the session,
  grant and source again for each preview. Never serve a previous revision
  or fall back to cached data on failure. Disconnect closes the mirror.
  One person can follow several drives under one account or connect several
  accounts. Each selection has its own history and checkpoint. Removing
  a permission closes every selection under it, including pending previews,
  while other accounts stay available. Filter paths only within the checked
  inventory. Filtering keeps the original one-minute expiry. Leaving Settings
  clears the preview and filter together.
  Reconnecting starts a separate history. Encrypted data stays on the host.
  Only a separate R18 attachment can give a room access. No Git, agent,
  simulation or write access through a read connection. A separate personal
  permission can publish one approved change (R21). A local merge for
  manual upload (R23) cannot use that permission. Keeping an independent
  copy still requires R12. Google Drive, Dropbox and OneDrive work with
  personal connections. Dropbox checks current visibility even when
  its change cursor is quiet. OneDrive checks the configured directory
  and stable account ID. Never send credentials to a download redirect
  or retain a temporary download link. SharePoint discovery needs a
  separate delegated permission. Show libraries only from sites selected
  by the host and accessible to this person. Check the site and library
  again on each use. A folder refresh must stay within its selected subtree and
  reject an incomplete listing or a change during transfer.
  `workspace_google_test/selected-sharepoint-libraries-follow-user-access`,
  `workspace_google_test/google-drive-through-local-service`,
  `workspace_google_test/onedrive-through-local-service`,
  `workspace_google_test/graph-downloads-follow-one-private-link`,
  `workspace_google_test/dropbox-oauth-through-local-service`,
  `workspace_google_test/dropbox-rechecks-identity-permission-and-sharing`,
  `workspace_google_test/folder-pickers-follow-provider-identities`,
  `workspace_google_test/folder-inventories-reject-unrelated-results`,
  `workspace_google_test/choose-private-mirrors-without-host-mappings`,
  `workspace_google_test/one-person-can-follow-several-drives-and-accounts`,
  `session_test/private-file-previews-leave-with-settings`,
  `drive_import_test/private-mirrors-can-recover-from-a-long-gap`,
  `workspace_google_test/resumable-private-mirrors-check-every-reused-revision`,
  `workspace_google_test/larger-mirror-inventories-stay-bounded`,
  `workspace_google_test/mirror-metadata-checks-run-in-bounded-groups`,
  `workspace_google_test/unreadable-scratch-is-replaced-before-staging`,
  `workspace_google_test/a-private-mirror-publishes-a-complete-revision`,
  `workspace_google_test/file-services-follow-the-same-private-history`,
  `workspace_google_test/connected-import-makes-a-draft`

* **R18** After a private refresh, the owner can review one version for
  a room they own. Show the room, fixed readers, mirror name and included
  files. Confirm with the same password or paired terminal as R16. A new
  approval creates a read-only Memory attachment. Keep only its opaque
  reference in the organization. Never register the private repository as
  a room filesystem. Exclude skipped files, credentials and provider IDs.
  Room Settings lists opaque attachments. Before disclosing names or text,
  check the exact room path, fixed audience, active grant, selection,
  approved head and current source. Check access again before delivery.
  Allow only the bounded R17 preview. Clear it on leaving the room settings
  or after one minute. Withdrawal, a roster or ownership change, a new
  mirror version, removing the selection, disconnecting or restarting ends
  access. Restoring membership cannot restore approval. Readers can copy
  what they see. Sharing grants no history, Git, agent, simulation or write
  access. The private mirror remains independently usable.
  `organization_test/selected-mirror-reference`,
  `workspace_google_test/sharing-a-checked-mirror-with-one-room`,
  `workspace_google_test/a-mirror-listing-checks-each-disclosed-name`,
  `workspace_google_test/instance-connectors-isolate-people`,
  `session_test/shared-file-previews-leave-with-the-room`

* **R19** A person can approve automatic private refreshes for one saved
  mirror through R16. Check every 15 minutes for seven days, including
  after sign-out or restart. Keep the instruction and progress encrypted.
  Show the owner when the next attempt is due, the last successful refresh
  and any failure. Pause scheduling if stored approvals cannot be read.
  Do not replace an unreadable roster. Recheck the selection and grant while reading
  and before publishing. Withdrawal during a refresh prevents publication.
  Expiry, disconnection, suspension or removal ends the schedule. Never
  reuse it after reconnection. A new version remains private and ends
  approval for the previous one under R18. No scheduled write back.
  A verified provider notification may bring a check forward for matching
  approved accounts. Coalesce duplicates, limit starts to once every 30
  seconds per selection, and recheck authority at execution. A notification
  supplies no files, cursor or authority. Polling covers missed events.
  `workspace_google_test/notifications-only-accelerate-approved-mirrors`,
  `workspace_google_test/schedule-storage-recovery-and-independent-workers`,
  `workspace_google_test/approved-mirror-refresh-resumes-and-cancels`,
  `workspace_google_test/instance-connectors-isolate-people`

* **R20** The owner of a private mirror can review a proposed replacement
  for one complete UTF-8 text or Markdown file. Bind the immutable review to
  that person, selection, current grant, Geschichte head, provider file ID,
  revision, path and exact text. Identify the file by ID during review.
  Preserve LF or CRLF and exclude mixed line endings. Show both versions. A review
  expires after one minute and can be confirmed once, using R16. Recheck
  access and the source after confirmation. Only then offer the reviewed download
  containing the target and proposed replacement. The document carries no
  permission. Downloading never changes the mirror, a room or the provider.
  Never use a truncated preview, binary or converted export.
  `workspace_google_test/only-complete-plain-files-offer-a-replacement`,
  `workspace_google_test/folder-pickers-follow-provider-identities`,
  `workspace_google_test/instance-connectors-isolate-people`

* **R21** The owner may choose **Merge and sync** for one R20 proposal or
  replace a complete provider file of any format within the 16 MiB mirror
  limit. Never replace a converted export. A whole-file review binds the
  same target and expiry as R20, showing the replacement name and both byte
  lengths and SHA-256 digests. The original name stays unchanged.
  Require independent read and write permissions for the same provider
  identity (R16). Bind both to the review. Approval by password or paired
  terminal authorizes one merge, one conditional replacement and a refresh.
  A download decision, room attachment or schedule never authorizes a write.
  Offer this operation only on connectors that can enforce the reviewed
  revision during the write. Dropbox also checks the file ID and path,
  refuses automatic renaming and treats deletion as a conflict.
  `workspace_google_test/accepted-mirror-changes-publish-once`,
  `workspace_google_test/local-recovery-is-independent-of-provider-format`,
  `workspace_google_test/merge-and-sync-from-settings`

  Merge against exactly the reviewed private Geschichte head. Commit the
  encrypted replacement and its attempt record together before sending.
  End previous room access (R18). Keep the provider checkpoint unchanged
  until a verified refresh. Local acceptance and sync have separate outcomes.

  | State | What establishes it |
  |---|---|
  | Awaiting upload | The owner merged for manual upload (R23). The reviewed provider revision remains current. |
  | Unverified | The local merge committed. The request may be in flight, interrupted or awaiting read-back. |
  | Synced | A refresh finds the same provider file ID at a new revision with the exact accepted bytes. A later revision retires this status. |
  | Conflict | The provider refused the update, the file disappeared or became restricted, or a new revision differs from the accepted bytes. |

  Refresh follows the provider and retains an unresolved local commit
  independently. List unresolved files first. After checking current
  access, show both versions when available and let the owner download
  either one. Keep the provider version by closing exactly this
  attempt, or review the local bytes against the new revision for sync.
  A new proposal can also resolve it. Recheck by reading
  after a restart or lost response. Never automatically resend a write.

* **R22** A private mirror owner can copy one checked original into
  a new draft in an unattached file Memory they own. Require R16 approval
  for the file, destination and independent retention. Recheck the source,
  destination and basis before writing through R12 and C6. Disconnecting
  cannot recall the copy. Only the accepted head of such a Memory may
  supply a replacement to R21. Review the source Memory, path and revision.
  A change in source authority or revision invalidates that decision,
  even if temporary room access has already ended.
  `organization_test/private-import-destinations`,
  `workspace_google_test/merge-and-sync-from-settings`

* **R23** The owner may merge a reviewed replacement for manual upload.
  Apply R21's file limits, exact review, single-use approval, local commit,
  end of previous sharing and read-back checks. R22 still applies to a
  Memory source. Distinguish this decision from download and automatic
  publishing. Never obtain a writer or send a replacement for it. Retain
  the accepted bytes for a checked owner download. A later refresh can
  confirm the upload only at a new revision of the same provider file
  with matching bytes. This can resolve an earlier conflict. Simmis
  never sends another replacement without a new decision.
  `workspace_google_test/local-recovery-is-independent-of-provider-format`,
  `workspace_google_test/manual-replacements-follow-provider-revisions`,
  `workspace_google_test/instance-connectors-isolate-people`

## Pages and blocks

A file Memory is a folder of ordinary files. People can also edit them in Obsidian, in other editors and through Git.
Simmis reads each page in Markdown as a tree of blocks. It keeps no blocks of its own that such a
file would be exported from, so every part of the tree has a place in the text:

| In the text | In the tree | What gives it an identity |
|---|---|---|
| The page | The outermost block | `simmis-id` in its header, otherwise its path |
| A heading | A block that holds what follows, up to the next heading of its level | The comments `<!-- simmis:block uuid -->` and `<!-- /simmis:block -->` around the whole section |
| A paragraph | A block | ` ^uuid` at its end, a block reference as in Obsidian |
| A list item | A block that holds the items indented below it | ` ^uuid` at the end of its own text |
| A whole list, a table, code | Its items, or one block | The same comments around it |
| `[[Page#^uuid]]` | A link from the innermost block around it | |
| The header | The types and properties of the page | |

* **B1** The text is what is stored. The tree, the links and the records are computed from it in the
  same commit (C8), so nothing about a page is known that its text does not say.
  `files_test/a-page-is-a-tree-of-blocks`
* **B2** Any page in Markdown can be read as blocks. Nothing has to be marked for that, and headers from other programs
  are left alone. `files_test/a-page-is-a-tree-of-blocks`
* **B3** Changing a block changes its part of the text, and the links that need it. All other text stays
  exactly as it was. `files_test/structural-edits`
* **B4** A block gets an identity in the text when somebody asks for one, to link to it or to move it. Every other
  block is known only by its place in one version of the page. After a save, block selection waits
  for the page with the saved text and its positions. `files_test/items-and-sections-are-blocks`
* **B5** A link to an identity finds the block wherever it is now, also if another editor moved it, and in an
  earlier version where it was then. `files_test/indexed-outline-and-durable-addresses`
* **B6** An identity is there once in a Memory. Text that repeats it is refused.
  `files_test/indexed-outline-and-durable-addresses`. **Planned:** what is copied in the editor of Simmis gets an
  identity of its own.
* **B7 Planned** What stands for itself, such as a customer or a tool, is a page. A part of it, such as a line of an
  order, can be a block with types and properties. It is then the same kind of record as a page: in tables,
  as the target of references and for actions. There is no second kind of typed data.
* **B8 Planned** The properties of a block stand at the block, as text that people can read. So
  they go with it when it is moved, in every editor.

## Changes

* **C1** `Schema/managed.edn` is the only place that defines types. A page can have several. What
  does not fit its types is refused, whoever writes it. `git_server_test/records-in-a-clone`
* **C2** An action states in one sentence what it does and computes the changes. The
  server checks them against the types and makes all of them or none. `actions_test/lending-a-tool`
* **C3** An agent asks before each action, unless the owner of the room allowed that
  action there. This ends when the action or the owner changes, and never allows more than D2 does.
  `requests_test/the-owner-can-allow-an-action-in-a-room`
* **C4 Planned** What costs money or leaves Simmis always asks, unless a person allowed it with a
  limit, which the server counts.
* **C5** A yes holds for what was shown. If the same action would now do something else, it
  shows that and asks again. `requests_test/an-agent-asks-and-a-person-decides`.
  The same holds for the actions in a draft. They change its files at once. If the Memory has changed
  since, the server runs each again after what the draft has before it. When one is refused or would
  change something else, the proposal says which and why, and it can be accepted only once somebody
  took that action out. `draft_pages_test/an-action-in-a-draft`,
  `draft_pages_test/an-action-that-was-overtaken`, `draft_pages_test/an-action-that-would-do-something-else`
* **C6** A draft becomes a proposal only when a person proposes it. Until then the Memory stays as it
  is, nobody is asked to decide, and the room hears nothing unless somebody writes in the draft's
  thread. Those who could read the proposal can read it. An agent asked there makes its next version,
  and what the agent adds beside it is a draft too. If somebody saved in the draft meanwhile, both
  are in it. Only if they changed the same lines, the agent's version becomes a draft of its own.
  `git_server_test/a-draft-is-quiet-until-a-person-proposes-it`,
  `proposal_revision_test/an-agent-continues-a-draft-without-proposing-it`.
  What an agent changes for a person who does not decide about the Memory is a draft of this person.
  For a person who decides, and in recurring work, it is a proposal.
  `asking_test/the-owner-reviews-what-an-agent-wrote-for-somebody-else`
  A draft or an open proposal has the same pages, tables, forms and files as the Memory. They show the
  Memory as it is now with the proposal in it. While preparing a new view, the host returns a loading
  state and withholds the old pages. What one saves there is its next version, and whoever may
  not change it gets a draft of their own that builds on it. The host may keep the pages of that save,
  but they are the same as those it makes again from the proposal, such as after a restart.
  `draft_pages_test/a-draft-is-the-same-after-a-restart`,
  `draft_pages_test/a-draft-has-the-pages-and-forms-of-the-memory`,
  `draft_pages_test/who-may-not-change-a-proposal-builds-on-it`, `session_test/pages-in-a-draft-read-and-write-in-it`.
  Where the Memory changed the same lines, they show those of the proposal and name the file. It can be
  accepted only after somebody has settled that. Types that both added are combined, and so are the
  lines that tell Git of large files.
  `draft_pages_test/a-draft-shows-the-memory-as-it-is-now`, `draft_pages_test/what-others-did-to-the-same-files`,
  `draft_pages_test/a-large-file-in-a-draft`
  An action in a draft is run again when the Memory has changed and before the draft is accepted (C5).
  A saved table has to name types and properties of the Memory (C1), also when it comes through Git.
  `draft_pages_test/a-saved-table-in-a-draft`
  Cells run only in the Memory.
* **C7** A change names the version that it began from. If somebody was faster, it is refused, and
  nobody's work is replaced silently. An agent that caught up with a Memory proposes only
  its own changes since that revision, even when the workspace has a different history.
  When catch-up requires a private write, a read-only workspace keeps its
  version and reports that the Memory has advanced. A fresh workspace opens
  the latest authorized version.
  `files_test/exact-source-history-and-acknowledgement-recovery`, `memory_fs_test/propose-after-catching-up`
* **C8** A commit, its records, links and search appear together or not at all.
  `acceptance_test/a-commit-its-records-links-and-search-appear-together`,
  `git_publication_test/git-merge-publication`
* **C9** A command has an identity. Repeated, it returns its first result. With other content it is refused.
  `organization_test/commands-are-retried-safely-and-audited`
* **C10** Undo is a new change on top. History is never rewritten.
  `arrange_test/files-are-deleted-and-brought-back`
* **C11** A file of more than 16 MiB is kept beside the history, which has a Git LFS pointer to it. It
  is read by the rights to the pointer, checked again for every part of a video. Uploading replaces nothing
  that was saved meanwhile. `large_test/a-large-file-is-beside-the-history`,
  `server_test/large-files-and-tickets`, `git_server_test/large-files-with-git-lfs`
* **C12** A large file is erased for good when the owner of its Memory or room asks and an admin approves. Its bytes
  are then gone from every version, and the history says that it was erased. Nobody else, no assistant and no
  single step does it, and the admin sees only what the request says. Whoever brought a file from Telegram can have it erased
  by themselves (E17), unless the Memory had it before.
  `erasure_test/a-large-file-is-erased-for-good`
* **C13** With less than 256 MB free on the disk nothing new begins: no messages, files, rooms, proposals or Runs. What makes
  room, ends work or takes a right away still works, and so does reading. A database that could not write takes nothing any more until the
  server is started again, so none is to meet a full disk. `large_test/nothing-new-begins-when-the-disk-is-full`

## Conversation

* **E1** What somebody says in a room begins a thread, and the answer stands in it. What an assistant
  remembers does not depend on that. `reading_test/an-assistant-follows-the-discussion`
* **E2** In a shared room only a mention starts an assistant in a thread, whatever its **Answers** setting
  says. In **My assistants** plain text does too. `session_test/a-thread-asks-as-its-room-does`
  In the desktop composer, an explicit `/ask @assistant` may name other
  room members in the question. Ordinary mixed mentions stay room posts.
  `session_test/direct-assistant-is-explicit`
* **E3** In the thread of a proposal a request makes a new version, so it always needs a mention. Anything
  else there is a comment and starts nothing. `session_test/a-thread-asks-as-its-room-does`
* **E4** A proposal is discussed in the thread of the request that it came from, if that made only this one.
  `proposal_revision_test/a-proposal-of-a-later-question-is-discussed-under-it`
* **E5** An assistant is told the titles of its room and of the Memories that it may read there. A change of
  a title refuses no waiting request. `discovery_test/the-catalog-summarizes-and-the-model-sees-titles-rights-and-counts`
* **E6** What is said in a transcribed call is there for the people of the room and for the assistants they
  ask, while the call goes on. It is quoted to an assistant and starts none. The transcript of the call takes its
  place. The journal of the room never has the words. `screens_test/a-call-is-read-while-it-goes-on`
* **E7** The Conversations view lists each visible room thread once. The thread
  whose visible post arrived last comes first. A reply brings the thread forward even
  if its date is older. Chat and Conversations open the same thread and use the same composer.
  `conversation_test/conversations-by-latest-visible-post`
* **E8** A private mailbox stays personal. In the opt-in Gmail pilot, a
  separately confirmed selection has its own read-only attachment. It grants
  no file rights. Only the fixed readers can use its exact room path while
  the source still vouches for the reviewed content, identity and time limits.
  Recheck before delivery, even on a cache hit. The organization stores only
  opaque references. An attachment alone cannot restore a lost review.
  In the pilot, the latest Conversations page lists up to 30 authorized
  mail selections separately from native threads. Check access before
  showing even a subject or count. Opening a selection shows only approved
  text. The original has no composer or attachments. E9 keeps suggestions separate. The owner can
  remove the selection from the room. Discard the view when leaving it,
  on loss of access or when its freshness window ends.
  The paired owner may enable temporary Google checks on one connected
  Gmail Memory. Bind the one-use sign-in to the browser, active Simmis
  session and connection revision. Check the exact read-only grant, account
  key and verified primary address before accepting it. Keep the access
  token in memory for at most 15 minutes, bounded by provider expiry and
  the initiating session. Ending Google access leaves the private copy
  connected. Disconnecting the copy also ends Google access.
  Before a controlled Gmail read, the owner separately confirms the exact
  private preview, intended room and fixed readers, access to mailbox-wide
  change metadata, freshness and retention limits. Rehearsal grants nothing.
  A desktop check uses one confirmation for one comparison and discards
  the verified text and cursor afterwards. The browser gets only the outcome.
  The operator may enable sharing per Gmail offer for synthetic mail.
  One message or the messages in one thread from that copy, up to 50,
  can be shared with the fixed readers of one room the person owns.
  The terminal asks separately to verify and then to share. Bind both
  answers to this attempt and recheck the preview and audience at commit.
  Only sharing authorizes repeated checks of that selection, about every
  30 seconds while attached. Each has its own history cursor and a maximum
  age of one minute. Removing one leaves independent selections alone.
  Keep verification and approval in memory. End access when either initiating
  session ends, the grant expires or the host restarts. Shared text grants no access
  to agents or delegated clients and starts no delivery to other services.
  Reading the provider grants no room access. Only the same verified text
  can be offered for the room decision. A changed connector grant or roster
  ends access. Recheck before and after every provider request.
  The Gmail verifier checks the selected IDs directly and follows mailbox
  history between checks, starting before the first read. Leaving the approved
  scope even briefly ends the authorization. Unrelated mail does not change
  the room view. A gap in history, failed or late verification, changed
  selection or disconnect also ends that authorization. Start the deadline
  before the first request. Expiry, withdrawal and mailbox shutdown discard
  verified text and approvals before interrupting the ongoing verification. Late
  results cannot restore access. An idle selection expires even if a private
  file read is blocked. A later successful check, including after restart,
  needs a new authorization and room decision.
  `mail_import_test/gmail-verifies-the-exact-selection`, `mail_import_test/gmail-history-follows-the-selection`,
  `server_test/google-access-is-bound-to-the-connected-account`,
  `server_test/google-check-through-a-private-preview`,
  `server_test/gmail-room-checks-follow-only-an-approved-selection`,
  `server_test/independent-gmail-selections-during-refresh`,
  `server_test/gmail-reads-need-a-separate-decision`,
  `server_test/gmail-withdrawal-interrupts-a-stalled-response`,
  `server_test/gmail-withdrawal-is-final`, `server_test/controlled-mail-stops-with-the-mailbox`,
  `server_test/controlled-mail-through-one-room`, `organization_test/selected-conversation-reference`,
  `session_test/room-mail-is-transient-and-bound-to-the-visible-window`
  **Planned** A room can attach a live conversation
  Memory to read selected messages for an approved audience. Review the exact
  selection, future updates and audience policy independently. Adding a reader to
  a room with standing access requires confirmation of that disclosure. Check the selection and the
  specific attachment before revealing even a count (R1–R4). Showing a source separately,
  in Conversations or interleaved in Chat changes neither rights nor delivery.
  Room agents and delegated clients get no automatic access (R5, R9, D1). Withdrawal closes
  the source, including earlier versions. File history, branches, defaults and books apply
  to file Memories only.
* **E9** In the Gmail pilot (E8), a reader who can post in the room can start a
  discussion of an approved selection. Each attachment has one room thread, even after a
  retry or restart. Its first post identifies no sender, recipient or message. The source
  and that post start no assistant or paid work. Each reader needs current access to open
  the source. Withdrawal removes the link and leaves the room's own comments in place.
  Comments follow the usual room rules and stay in the room.
  `conversation_test/a-local-discussion-survives-interruption`,
  `conversation_test/simultaneous-discussions-share-one-neutral-root`,
  `upkeep_test/wiki-follows-room-after-activation`, `server_test/controlled-mail-through-one-room`
  In a private mail Memory (R13), its owner can simulate a plain text reply to one
  message. Show the sending account, target, subject, one explicit recipient and text.
  The reviewed version can produce one simulated result. Editing retires that version,
  even if the same text is restored (C5). The reply stays in the private copy's cache,
  separate from the messages. Changing the copy, losing the connection or dropping the
  cache ends the simulation. No mail leaves Simmis and no permission to send is created.
  `server_test/private-replies-are-only-simulated`
  On a host-enabled private copy, a separate action offers real Gmail
  or implicit TLS SMTP submission to one explicit recipient. The paired
  sender confirms the precise reviewed version. Recheck the original at
  the source and revalidate the session, draft and copy before claiming.
  Persist uncertainty before dispatch. Never retry that version. Block
  further sends from this sender after an uncertain result, even across
  restart, until the sender independently acknowledges it. Provider
  acceptance does not confirm delivery.
  `server_test/private-delivery-through-the-desktop`,
  `server_test/reviewed-private-mail-delivery`, `mail_import_test/reply-target-and-envelope`
  A reader who may contribute can suggest plain text for one message in
  a shared selection. The same readers can see, edit and discard the suggestion
  in that selection. Keep only the latest version and editor in memory, under
  the same authority and expiry as the source. Preserve the version after
  discard to reject stale writes. A suggestion grants no access to the mailbox
  and never enters room history, file proposals, agent context or external chats.
  Only the mailbox owner on an offer with delivery enabled may enter a
  recipient in private. Use the same terminal review, original check, claim
  and recovery as private delivery. Bind the room, target and suggestion
  version through the claim. Editing, even back to identical text, or losing
  source access before the claim cancels approval. A claim consumes the
  suggestion. Readers see neither the recipient nor the delivery outcome.
  For either reply from a Gmail copy, check the live thread after confirmation
  and before claiming, including when submitting through SMTP. Only the unique
  latest message by Gmail time is eligible. Never include newly discovered
  mail in a fixed selection. Mail can still arrive after the check. Briefkasten
  checks only the original in the local snapshot. Use test mail only.
  An attachment never forwards posts (C4, C5, D8).
  `google_test/gmail-reply-and-later-correction`,
  `server_test/google-check-through-a-private-preview`, `desktop/test/shared-reply.cjs`
* **E10** A call is written down and, with a recorder, its video recorded unless somebody in it turns that off, or the room is set otherwise. Everyone is told
  before they join, also of a recording that somebody ended and that still runs. Each can be turned off without the other. The no of one person counts for the whole call, and what is
  still said is then refused. Both end as files in the Memory of the room, a recording as one that can be erased (C12).
  `screens_test/a-call-is-read-while-it-goes-on`, `upkeep_test/room-call-history`, `upkeep_test/a-recording-comes-into-the-memory`
* **E11** The main chat of a room and its Telegram group are one conversation. What people say
  in the main chat, and what assistants answer there, goes to the group as "Name: text", with no
  further step. Threads, cards, notices and work steps stay in the room. Corrections and
  deletions follow. What anybody in the group writes is shown in the room at once, without joining.
  The bot tells the group so, and how to be left out. Nothing from before the connection or from
  while it was interrupted goes out. Each message is recorded before it is sent and never sent
  twice. One that may not have arrived is listed until the owner has looked. The room keeps its
  composer. Where a message was written is shown beside it. An assistant that answers in the main chat
  is told who else reads it.
  `server_test/a-room-and-its-telegram-group-are-one`,
  `session_test/external-group-stays-with-the-open-room`
* **E13** On a host with a key, an admin who owns a nonpersonal room connects it in its settings
  with a bot of its own. Everybody in the room sees who connected it, people outside do not. A room
  can have one Telegram group or Slack channel, and a bot serves one room. An administrator of
  the group adds the bot within ten minutes with a challenge used once. The owner then sees the
  group and its readers, is told once that everybody in the group will read the main chat, and
  confirms. A paired terminal also confirms this. What goes wrong is said in Simmis.
  The connection continues after logout and restart. The bot, its membership and the owner's rights
  are checked again first. One encrypted snapshot per room lies outside of Memories.
  `server_test/independent-room-connections`, `server_test/pairing-that-nobody-finishes-says-so`

* **E14** A paired room owner can attach one operator-designated public
  Slack channel per room for up to 30 minutes. Each channel belongs to
  one room. Confirm the workspace, bot, channel, room, fixed readers
  and expiry before reading history. Verify
  the bot's identity and membership and exclude private, archived and
  shared channels. Replace a memory-only view of up to 15 recent top-level
  texts on each refresh, shown among the posts of the main chat. Use `conversation_source/admitted`.
  Clear access on lost session, changed readers, detach, restart, expiry,
  failed revalidation or stale data. Never send, fetch a thread, feed an
  agent or copy these posts into the room record.
  `server_test/a-reviewed-slack-channel`
* **E15** What came from the group belongs to the room. Its readers are the members of the room at
  the time, so a person who joins reads it and one who leaves does not. It stays until its owner
  erases it or the room or its attachment ends. A failure, a removed bot or a disconnection only
  stops the exchange. Disconnecting drops the token. Going on needs the same bot in the
  same group. If the room or the admin role changes hands, the exchange stops. If
  the room did, nobody reads the messages until its new owner, an admin, takes them over.
  Older messages lie in sealed pages beside the snapshot and outside of all
  Memories. An edit or a withdrawal reaches them too. Somebody who sends /forget
  is gone from Simmis and left out until they ask to come back. The owner can do the same for a person
  who cannot ask the bot. No assistant, search of Simmis or export reads what came from people
  who have not linked an account.
  `server_test/a-kept-telegram-history`
* **E16** A person of the room can link their Telegram account by saying which author in the group they are. It counts
  once the group was told, the author can end it there, and a linked account cannot be taken over. From then on what they write in the group is said by them in the
  main chat, with their rights and like every post there read by assistants. That is their
  consent to the use of AI. A message that names an assistant or the bot, begins with the name of an assistant, or answers one,
  is a request of that person. So is one that names nobody, if an assistant takes it by its **Answers** setting. A1, A3 and A4 decide who may start it, with whose rights and who
  pays. A message that waited ten minutes for a busy room starts nothing. Who names or answers an assistant without a linked account is told each time how to link it. Unlinking or leaving the room ends this, also for edits in Telegram of what was said before. After /forget the bot also deletes what it said for them, as far as it remembers.
  `server_test/a-room-and-its-telegram-group-are-one`
* **E17** A file that a linked person sends to the group is saved as theirs in the Memory
  that attachments of the room come from, and named in their message, which waits for it. Whoever connected the group lets
  people of the room add files so, but not replace any. If this owner could not hide files in that Memory again, it is the room's own. What is said in a voice message
  stands in the message, which asks an assistant like a written one. A longer recording gets a page beside it. Files of
  others are only mentioned. Pictures, sound, video and other files that nobody edits here lie beside the history, however small.
  After /forget they are erased for good. Documents, texts and pages of what is said are ordinary files, so /forget
  deletes and hides them. What others brought or saved later under the same name stays. A file that a person names in a message of the main chat is sent after it, as far as
  Telegram takes it. What an assistant names is not. `server_test/a-room-and-its-telegram-group-are-one`

* **E18** A web page linked in a message of a person gets a card with its title and picture. Showing it makes no
  reader's browser contact the site: the server asks, once for all readers, and keeps the card for up to a day. It asks for https addresses
  that stand in a message the reader can see, and never for one inside a private network.
  A video plays only after a click, which contacts YouTube.
  `server_test/a-linked-page-has-a-card`, `link_card_test/only-public-sites-are-asked`, `link_card_test/a-site-is-asked-once`
* **E19** A message is Markdown, as written. The box shows its formatting while one types, and changes nothing about it.
  `server_test/a-message-looks-as-it-will-while-typing`

## Decisions

* **D1** An agent of a room does not edit a Memory. It proposes, or asks for an action (C3).
  The full-account MCP bridge acts as that person. A limited MCP client may only list and
  read published text in one selected Memory through one room until revoked or expired.
  By default the signed-in account can issue these grants. When paired, each
  new grant also requires the local terminal. The host shows the scope and
  duration. It accepts one answer for this request within two minutes and
  rechecks the session, permissions and request before issuance. A missing
  reviewer blocks the grant. Revocation always works without the terminal.
  `server_test/private-review-socket`, `server_test/paired-client-grant`,
  `server_test/an-assistant-reads-one-memory-until-disconnected`
  After acceptance, readers can
  fetch the merged history from the shared Git repository. The review branches stay private.
  `git_server_test/an-agents-branch`
  Git LFS files belong to one shared repository. Readers may download them and
  people who may propose may upload them. Uploading a file creates no proposal.
  Reviewers may also download those files through the private review repository. It never writes to that store.
  `git_server_test/large-files-belong-to-one-shared-repository`
* **D2** Whoever may change a Memory decides about its proposals: its owner, the owner of the
  room that it came with, and everybody in a room that has it attached to write. They may
  also accept what they proposed themselves. `organization_test/sharing-a-memory-through-a-room`
* **D3** A decision holds for the version that was shown, and only once. If there is a newer
  version, one has to look at that first. The Memory may have changed elsewhere, and what was
  accepted is merged into it as it is now. `acceptance_test/acceptance-conformance`,
  `git_server_test/two-people-with-git-alone`
  If a Run started with an empty Memory and somebody saved first, the Run can
  propose new files on that revision. Every file must have a new path that
  conflicts with no file or folder. If any path conflicts or the tree cannot
  be read, all the work stays private.
  The proposal identifies the Run and the revision used for review. If acceptance
  succeeded but its reply was lost, retrying after reopening the Memory returns
  the same decision and revision. `acceptance_test/a-run-that-started-empty-needs-independent-additions`,
  `helper_review_test/two-writers-in-one-memory`
  The incoming pack byte limit applies to each upload. Acceptance transfers the
  combined proposal without applying that limit again. Within one store a proposal
  can share chunks, and each new blob still counts toward the object limit.
  A proposal based on the new head after acceptance transfers only what is missing.
  `git_publication_test/a-local-transfer-shares-chunks-and-counts-the-blob`,
  `git_server_test/a-proposal-after-acceptance-sends-only-its-new-objects`
  A refused upload or failed fetch releases its temporary storage.
  `git_server_test/accepting-several-pushes-has-no-network-byte-limit`,
  `git_server_test/upload-capacity-and-temporary-files-are-released`,
  `git_exchange_test/bounded-network-and-disposable-fetch`
  An owner can import a GitHub branch into an empty Memory without a
  configured remote. The preview names the branch and commit. Approval checks
  both again. Only if requested at preview does approval keep a connection to
  that branch. Each later pull needs a fresh review and must preserve the last
  imported commit in the branch's history. Disconnecting keeps files and history.
  GitHub imports and pulls cannot push. They use no credentials unless the
  owner explicitly chose a personal connection at preview (R10).
  `git_exchange_test/public-github-import`, `git_exchange_test/connected-github-pulls`
  A link to a file in a proposal keeps the proposal and the path, and is read with current
  permissions. It shows the last version. Older ones are compared on the page of the proposal.
  `layout_test/a-tab-of-a-memory-stays-in-its-draft`
* **D4** One function answers "Is this decided, and if not, what is missing?". Accepting a proposal, its
  page and the answer to an action all ask it. So far a yes of one person from D2 is enough.
  `decision_test/what-is-missing`, `git_server_test/two-people-with-git-alone`
* **D5 Planned** A room can write down how it decides: who has to agree to which kind of change,
  up to which amount, and who may object until when. Without this, D2 holds.
* **D6 Planned** Agents may explain these rules and say what is missing. Only the server counts
  and applies them. No agent agrees or objects in the name of a person.
* **D7 Planned** The rules name what it takes to change them. They cannot be changed like
  another page.
* **D8 Planned** Three questions stay apart: how people and rooms are related (R1), whether
  something is decided (D4), and whether there is money for it (M1). A library for relationships
  such as [EACL](https://github.com/theronic/eacl) can take over the first behind `can?`, once
  rules need more than members and owners.
* **D9** Findings inform reviewers. Only configuration on `main` makes a check required.
  Registered SCI tests and native command lines come from `main`. Machine checks run
  on disposable copies of the proposed merge, offline and under the home room's program
  permissions and limits. Reading a review never starts a machine. Required checks
  must pass again on the exact merge before publication. Each version keeps summaries of submission and acceptance checks.
  Only the room owner can authorize extra paid repair Runs for a request, up to the
  smaller of the request and Memory limits and at most two. A repair never accepts a proposal.
  `git_server_test/checks-of-a-pushed-branch`, `git_server_test/required-tests-of-the-merge`,
  `proposal_checks_test/named-checks`, `proposal_checks_test/machine-policy`,
  `proposal_revision_test/bounded-automatic-repair`

## Rooms that follow rooms

Rooms are flat: no room is inside another one. A project team has a room of its own, and the company has one that
the others follow. An organization is such a room together with the rooms that follow it.

* **N1** The sidebar can show a room under another one. This is only for order and gives no access in either
  direction. Whoever cannot read the upper room does not see that there is one.
  `organization_test/names-grouping-and-defaults`
* **N2 Planned** A room can follow the rules of another one (D5), such as a limit for spending. It can be
  stricter, never looser. If it follows several, the strictest holds.
* **N3 Planned** Following gives no access. The followed room sees the name of a room and whom to ask, if that room
  wants to be found, and none of its content.
* **N4 Planned** Both owners agree before a room follows another one. Placing it there in the sidebar (N1) does
  not mean that.
* **N5** Dvergr has rooms in rooms, such as the copies in which agents work, and there an agent
  may act on the rooms below its own. Simmis never passes on the order of N1 as that. No test.
* **N6 Planned** A room can offer a file Memory to the rooms that follow it, to read or to propose. Their owners
  attach it, and the owner of the Memory need not be a member there.

## Agents

* **A1** Every agent Run is admitted in one place, `model_turn/command!`, for one person, one agent and one payer.
  Before launch, the room writer checks the current workflow owner and commits the
  opening payment with the command, Run ID and hold ID in one fresh journal slot.
  A duplicate confirms the original admission and cannot launch the Run again.
  `runs_test/crash-cuts`, `run_money_test/paid-admission-recovery`
  For an ordinary desktop text request or preview, up to four requests per instance can
  prepare the conversation and open Memory summaries outside admission. A full set
  returns `:busy` without queuing. Preparation grants no rights and spends nothing.
  At admission the session must still be active and the desk, directory revision,
  assignment and model settings must still match (R4). A changed conversation or
  Memory is read again. The live workspace check, funding and journal entry remain
  inside admission. The Run checks its evidence and authority again before dispatch.
  `server_test/model-inputs-are-not-an-admission`
* **A2** A Run whose outcome is unknown is not started again, and an answer is published at most once.
  The asker can recover the Run ID from the original command even after a restart, without
  dispatching work. `runs_test/recover-the-run-id-from-its-command`,
  `runs_test/completed-execution-without-a-journaled-answer-is-never-redispatched`
* **A3** A room runs one agent at a time. That agent can hire helpers, which get only the
  Memories that it hands them. `runs_test/stop-before-physical-join`,
  `run_tools_test/a-hired-run-gets-the-memories-it-is-handed`
  Owners see a bounded tree of same-room descendants on recent Runs. The Run ledger
  supplies each outcome independently of the coordinator's answer. The watcher
  tracks every descendant start in order. Only refresh requests can coalesce.
  One worker per active hire can hold one pending refresh. Detach the watcher
  and drain the worker before leaving the hire, including on failure.
  `runs_test/helper-events-invalidate-only-the-active-family`,
  `runs_test/a-failed-helper-wake-does-not-change-the-hire-outcome`
  For a failed helper the tree can also name a known failure reason and explain
  it in fixed words. Raw errors and unknown reasons stay out of the tree.
  `runs_test/helper-failures-use-only-known-reasons`
  The owner may request an additional opening hold for simultaneous hires. Existing credit
  and room limits still apply. `run_money_test/concurrent-helpers-can-have-a-larger-opening-hold`
  For a revision the owner may instead limit the entire Run, including its helpers.
  This limit binds the preview. The room holds up to that amount once, without
  refills or automatic repair.
  `draft_evaluation_test/a-limited-revision-cannot-refill-between-calls`
* **A4** Others than the owner start an agent only if the owner allowed it, and a new owner decides again.
  The owner sees in the room who asked without being allowed. `session_test/the-owner-sees-who-could-not-ask`
  They can ask for the next version of a proposal only if it is their own.
  `asking_test/the-owner-decides-who-may-ask`
* **A5** Recurring work belongs to who approved it. It stops when their access changes, also if
  they get it back. `automation_test/returning-ownership-does-not-renew-an-activity`
* **A6 Planned** Every Run has a deadline, and ends in one way: Dvergr cancels it and waits for it.
* **A7** In the [review room program](agent-workflows.md), a verdict needs the assigned Run's
  acknowledgement of the current request and revision. A correction supersedes both. The host
  supplies the events. This example grants no right to publish.
  `review_test/a-review-follows-the-current-assignment-across-runs`
  In a measured exercise the program records one assignment before the host asks
  an agent. Reopening it can inspect the Run and check its next draft version.
  A missing receipt cannot start another Run. A correction before or during the
  check invalidates the measurement. A score never counts as a reviewer's verdict.
  `review_host_test/the-room-scores-one-revision-after-reopening`,
  `review_host_test/a-missing-receipt-cannot-trigger-a-second-ask`,
  `review_host_test/a-correction-during-the-check-discards-the-measurement`
  The room owner can select a check when asking for the next draft. The choice
  binds the room, Memory, draft version and tip, path and checker basis. A
  change before admission invalidates the choice. The Run records the outcome
  for the asker while they can still see the proposal and file. Reopening
  after interruption cannot commission more work. The default model check
  measures repeatability (S7). The coordinator can also program its own
  experiments within the Run. Those scores carry no independent authority.
  `draft_evaluation_test/a-measured-revision-through-mcp-survives-restart`,
  `draft_evaluation_test/a-model-comes-with-a-repeatability-check`,
  `draft_evaluation_test/a-coordinator-programs-an-experiment-inside-a-run`
  In a private exercise the owner may approve a limited revision and a verified
  simulation batch together. The agent can program the generator, competing
  policies and measurements in the model. The journal follows the same batch
  on that revision across restarts. Only a settled, repeatable batch can proceed
  to the independent checker. The model's measurements cannot award a pass.
  `review_host_test/a-generated-experiment-resumes-with-an-independent-check`
  The owner may run the exact program in a draft as the coordinator. The preview
  binds its source, draft tip, request, timeout, authority and family spending
  limit. Dvergr executes it in a disposable workspace. Only a new draft version
  can proceed to measurement. Reopening a review never repeats the program.
  `review_host_test/a-reviewed-program-can-run-its-own-team`
  The owner can inspect the saved draft source and preview the same request in
  the desktop or through MCP. The editable page (C6) can include newer Memory
  changes. Approval covers the saved version shown in the comparison. Saving
  another version invalidates it. Only explicit confirmation starts a Run. A named
  output selects the file for an optional independent check, even if the file
  was absent from the original diff. It grants no rights and places no limit on
  other edits. A chat link to a file changed by a Run opens the Memory page
  with its pending proposal.
  `draft_evaluation_test/a-workflow-preview-binds-the-output-and-check-through-mcp`,
  `session_test/a-workflow-can-launch-only-from-its-reviewed-file`,
  `draft_evaluation_test/sharing-an-agent-does-not-share-workflow-approval`,
  `draft_evaluation_test/saving-the-workflow-page-invalidates-an-earlier-preview`,
  `layout_test/chat-links-name-files-as-agents-do`
  For a workflow producing a model, the owner may include a verified S7
  batch before the selected check. The preview binds the simulation settings,
  engine and authority. After publication the instance follows the Run from
  the room journal, without holding the coordinator or hiring it again. Only
  the exact successor and a settled repeatable batch can proceed to scoring.
  Reopening resumes observation. A stopped batch needs an explicit owner
  resume on its recorded attempt. The room distinguishes replay from scoring.
  `draft_evaluation_test/a-published-workflow-can-finish-its-experiment-after-reopen`,
  `session_test/simulation-progress-and-checks-have-distinct-outcomes`
* **A8** Only the person the Run works for may steer it. A command enters the journal once.
  A program with fixed inputs can be stopped. It takes no mid-Run instructions.
  `session_test/steer-only-the-assignment-in-this-thread`
  In the request thread, the asker can explicitly add guidance while the Run is active.
  Posting to the thread remains a separate action.
  With Dvergr live messaging, accepted guidance also wakes a coordinator waiting for helpers. The waiting
  flag belongs to this live Run. A recorded step means the host supplied the text, and a reply
  from a helper needs its own evidence. `runs_test/supervise-at-the-next-model-step`
* **A9** A failed revision leaves the preceding proposal and its thread available after restart.
  The next revision can start from that version. A decision about the old version cannot accept the new one (D3).
  A request pinned to a preview names the exact draft or proposal tip and status. A later edit
  or promotion to a proposal requires a new preview before starting that revision.
  `proposal_revision_test/a-pinned-revision-request-survives-only-the-same-draft`,
  `proposal_revision_test/a-failed-revision-keeps-the-last-proposal`
* **A10** A coordinator can [review a helper's changes](agent-workflows.md#one-thread-two-decisions)
  to a Memory and merge the reviewed version into its own work or discard it before ending its Run.
  After another merge, a coordinator can prepare selected text edits in a fresh
  helper fork for a separate review. A change to any declared input or output
  blocks preparation. Both forks still need an explicit decision.
  Only the coordinator proposes that work. Deciding about the proposal still follows D2 and D3.
  `proposal_revision_test/a-coordinator-reviews-a-helper-before-a-person-reviews-the-proposal`,
  `helper_review_test/two-writers-in-one-memory`, `helper_review_test/preparation-is-all-or-nothing`
* **A11** The code and files of an agent live in one workspace, and nobody runs code in there but the agent. What a Run
  leaves there is private and waits for the next one. It ends when the agent is paused or removed.
  A Run takes a private version of each attached Memory. On success its
  workspace receives those versions, including any uncommitted files.
  The room cannot publish them by merging a workspace. Only an accepted
  proposal changes the shared Memory. A restart reopens scratch and stages
  authorized Memories on demand. An interrupted Run's checkpoint protects
  the last completed step and its original versions for review. Only an
  authorized workspace holding these Memories can resume that work.
  During shutdown the owner keeps the room and borrowed Memories open
  until its workers stop, the ledger drains and its workspaces unload.
  `memory_mount_test/shutdown-keeps-borrowed-memories-until-unloaded`,
  `run_proposals_test/interrupted-composite-checkpoint`,
  `memory_mount_test/forks-carry-files-and-never-into-the-memory`,
  `run_tools_test/a-paused-agent-keeps-nothing-it-did-not-propose`
  What different people asked for stays apart in proposals of their own. Where one contains work of
  another, it says that it builds on it. `asking_test/what-people-asked-for-stays-apart`
  A Run can explicitly include trusted file Memories when loading code in its REPL.
  The selection lasts for the call. Definitions stay in the workspace. Each source
  read sees that Run's own edits and checks its current access, also in a helper.
  Attaching a Memory alone never loads its code. A Run can inspect the source
  and digest of the SCI library shipped with Simmis. The linter uses that same source.
  Workspaces without programs can still load the library and use functions
  such as workbook analysis. `office_test/workbook-forks`,
  `kondo_test/lint-the-same-library-that-runs-in-sci`,
  `run_tools_test/a-run-composes-the-shipped-library-with-its-own-code`,
  `run_tools_test/a-run-selects-shared-sources-and-helpers-use-their-own-forks`
* **A12** An admin allows programs, and the owner of a room chooses which, what they reach, and the image that they are from.
  Only the operator of the server adds images. The programs of a room never run with other files than those of its image, and
  another image ends what runs. The selected image can name extra commands to tell agents about
  when programs are enabled. These names give no additional rights. `room_memory_test/the-owner-chooses-an-image`,
  `room_memory_test/the-owner-chooses-what-programs-reach`, and with gVisor `machines_test`
  A Run can inspect its current program settings and shared capacity through the same
  authorization as the shell. A [foreground command](room-agents.md#check-one-command)
  can report its exit and the observed contents of named files separately. These
  observations grant no rights and certify no proposal. The Run can complete even
  if a command failed. `run_tools_test/a-run-checks-the-command-and-its-files-separately`
* **A13** During a long assistant Run, Dvergr may summarize older completed steps
  using the Run's model and budget. This is on by default for direct requests,
  threads and one-off model requests. The owner can turn it off for an assistant
  without starting a new conversation. The preview and the Run record the choice.
  Summaries change neither room posts nor what the assistant may read. If the next
  step still cannot fit, the Run stops. Wiki upkeep and reviewed programs keep
  their own rules.
  `run_money_test/long-direct-run-compacts-on-its-own-route-and-wallet`,
  `runs_test/summaries-can-be-disabled-without-starting-a-new-conversation`,
  `runs_test/focused-thread-dispatch`

## Money

* **M1** Credit is moved and held, never copied, and cannot go below zero. A crash loses none.
  The organization holds the owner's credit separately. An uncertain opening write
  stops admission until the room reopens. Recovery checks the payment link of each
  interrupted admission before settlement. A hold that never reached the room
  returns in full. Later refills need no new admission. `run_money_test/paid-admission-recovery`
  A subscription's temporary hold may need to cover its full output at list price. The person's
  available credit and the room budget still bound the hold. `models_test/a-subscription-can-need-more-than-the-usual-hold`
  `credit_test/every-coin-is-somewhere`, `credit_test/a-crash-loses-no-money`
* **M2** The owner of a room pays the language models of its agents, and can set a limit for each month.
  Admission quotes the owner's available credit within that room's limit. Only the
  organization writer reserves it. The writer recalculates both limits on its current
  database value for one UTC month, including open holds. It can reserve less than
  quoted or refuse. A definite refusal leaves the room available.
  `credit_test/admission-rechecks-spending`, `run_money_test/a-refused-hold-keeps-the-room-open`
  For a settled Run with helpers, the owner sees the total including helpers and the coordinator's
  own charge separately. The total comes from the ledger even when the helper list is shortened.
  `asking_test/a-room-has-its-own-limit`, `run_money_test/the-room-pays-for-the-coordinator-and-its-helpers`
* **M3** Admins see how much of an allowance was used, and not in which rooms.
  `credit_test/admins-set-the-limits`
* **M4** An entry in a book never changes. It can be reversed by a second one. Agents read a
  book and cannot post. `books_test/a-memory-keeps-its-book`,
  `memory_tools_test/an-agent-reads-the-book-of-a-memory-and-cannot-post`
* **M5** Credit and books are separate. Credit belongs to the instance, a book to its Memory. No test.
* **M7** What a room used of the server is written down by the hour, for the person who owned the room then. It is
  never counted twice, also after a restart. A crash loses at most the last minute, and of what is held on disk
  the last hour. Admins see the total of a person, and not the rooms (as in M3). Nothing is charged for it yet.
  `usage_test/usage-is-counted-once`, `usage_test/what-is-held-counts-by-time`,
  `usage_test/owners-see-their-rooms-and-admins-only-how-much`
  **Gap:** what Memories take on disk is not counted.
* **M6 Planned** An agent can ask to post an entry, as an action under C4.

## Simulations

A model is a file with three functions that only compute: `init`, `step` and `view`. Everything that
is called a simulation in Simmis becomes a use of these.

* **S1** What somebody does is on disk before anybody sees what comes of it.
  Only inputs that the simulation took and recorded are confirmed. A paused simulation
  with a full queue or a step that fails reports discarded inputs separately.
  Looking back is read only. Scene input and pause or continue cannot change the
  present from history. Return live or make a copy to play.
  `live_test/a-copy-starts-between-two-acts`
  `worlds_test/a-killed-server-loses-nothing-that-was-confirmed`
  `live_test/a-paused-branch-never-blocks-its-viewer`, `live_test/a-failed-step-confirms-none-of-its-inputs`
* **S2** A copy shares the past with its original and nothing after, and goes on exactly as the
  original would. At every tick, rules see the same map order in a live world, a trial
  and a copy as they would after saving and reopening it.
  Collection keeps the set of branches fixed until the sweep finishes.
  Existing branches can still record inputs and save ticks.
  `store_test/collection-keeps-the-branch-set-stable`
  A simulation review records the exact store versions in that copy, along
  with the source and evidence selected by its host. Adopting a version
  never imports the interpreter that ran it.
  `history_test/approved-store-merge-does-not-adopt-the-interpreter`,
  `room_test/nested-review-and-recovery`,
  `store_test/a-copy-shares-the-past-and-nothing-after`
  `worlds_test/a-copy-between-saves-makes-the-same-next-choice`
* **S3** Other rules, another room, another place of the file or another Memory make another simulation.
  Each version of an open proposal has its own playtest. Players and agents must
  still be able to read the proposal and the Memory in the room. Both files come
  from the same recorded commit. Deciding the proposal closes access at the next check.
  A scene can declare bounded media in its sibling `NAME.assets/` directory.
  The desktop and the agent camera supply only the declared files from the
  selected source. A playtest pins those bytes to the same commit as the scene.
  Missing media stops loading. Scene assets have no effect on model identity.
  A Run can inspect the same validated declarations before reading any files.
  The SCI library can collect the declared bytes from the Run's filesystem or
  a supplied reader, preserving subdirectories and enforcing the same size limits.
  `world_tools_test/load-only-declared-media-in-the-run`
  The camera keeps its browser's launching thread alive through capture.
  If the caller stops, it waits for cleanup before another capture can start.
  `camera_test/the-browser-owner-outlives-caller-interruption`
  A Run can also render supplied model and scene text with declared asset bytes
  through the same trial and camera. It receives the picture and digests for
  the scene, supplied frames, declared media and PNG without a file write or model call.
  A failed trial reports the phase and, when available, the line in the rules.
  A stack overflow is reported as `StackOverflowError` even when the JVM adds a diagnostic.
  `world_tools_test/a-trial-says-what-is-wrong-and-where`,
  `worlds_test/a-trial-identifies-stack-overflow-with-or-without-a-jvm-message`
  The trial returns its last three public frames, or fewer when unavailable.
  When the summary shortens a map, it records the omitted count as text
  so an agent can save and read the summary as EDN. The frames keep the full view.
  `worlds_test/a-large-trial-summary-can-be-read-back-as-edn`
  A Run can draw several scenes from them or supply synthetic frames. A frame
  digest identifies the bytes. It proves neither origin nor replay. Drawing
  supplied frames never creates a room trial or a decision.
  A viewer can inspect their copy, tick, latest input status and local console.
  The desktop never forwards these logs to the room. A Run can exercise controls
  on its camera's last frame and inspect bounded console output and emitted inputs.
  These are untrusted observations. They change no simulation.
  `world_tools_test/scene-actions-are-bounded-and-composable`,
  `camera_test/exercising-controls-in-one-camera-session`, `desktop/test/browser.cjs`
  `world_tools_test/a-run-can-read-the-composition-and-reuse-public-frames`,
  `world_tools_test/a-supplied-frame-is-data-for-the-camera`,
  `world_tools_test/capture-a-draft-from-supplied-data`,
  `world_tools_test/the-sandbox-receives-bytes-without-a-file-write`
  Scenes can address a region of one loaded image in pixels. A region outside
  the image fails. The viewer and the camera use the same texture coordinates.
  Scenes can smooth motion between public ticks on one live copy. Playback never
  changes the model or confirms inputs. Pausing, looking back or changing copies
  shows the selected frame immediately.
  `desktop/test/scene-motion.cjs`
  `camera_test/a-camera-sample-settles-buffered-motion`
  `live_test/rooms-and-rules-have-simulations-of-their-own`
  `git_server_test/a-playtest-pins-the-pair-until-the-proposal-is-decided`
  `git_server_test/a-playtest-pins-its-media-and-rechecks-access`
  `world_tools_test/a-scene-declares-bounded-local-media`
  `world_tools_test/a-camera-reads-the-runs-own-media`
  `camera_test/a-scene-gets-only-its-declared-assets-before-the-first-frame`
  `camera_test/a-camera-can-draw-a-region-of-one-sheet`
  `world_tools_test/observing-a-copy-reads-only-its-public-view`
  A Run can measure supplied still images and combine them with shapes on a
  bounded canvas or texture sheet. It gets the digest and dimensions of each
  input and the output. These operations cannot open files or URLs. Only the
  existing workspace permissions let it save the bytes. A Run can ask for the estimated
  hold for a picture before sending it to a model. A quote neither reserves funds nor
  guarantees admission. An unknown estimate never means free.
  `art_test/compose-in-the-runs-interpreter`, `art_test/jpeg-and-input-bounds`,
  `art_test/a-webp-still-goes-into-a-png`, `art_test/check-the-pixel-budget-before-decoding`
  `run_tools_test/a-run-can-replay-the-picture-recipe`
  A draft using `stage` can show two to six
  angles in one picture, with one model call only when a question is asked.
  `art_test/a-sheet-in-the-runs-interpreter`, `camera_test/several-angles-of-one-frame`,
  `world_tools_test/several-angles-use-one-question`
* **S4** Copies are never merged. A person can save one action tried at the start of a published model in a new
  draft (D3). The action and inputs come from the recorded trial, at its Memory revision. A reviewer who can
  still read the Run sees the figures behind the first draft and comparable trials in that answer. Acceptance
  checks the action again (C5). **Gap:** selecting several steps or a decision made during live play.
  `work_test/order-stock-from-a-copy`, `desktop/test/work.cjs`
* **S5** Rules reach no files, no network, no clock and no chance except the one that Simmis gives them, which
  is the same for the same seed, step and name.
  `worlds_test/rules-know-no-chance-of-their-own`
* **S6** "With" and "without" a change begin from the same state and have the same luck.
  `worlds_test/what-somebody-tries-is-kept-as-a-copy`

When an agent tries a scene, the camera can return a short sample of its HTML text.
This is untrusted output from the scene. It gives no assurance about what people can see.
Asking a model about the picture is a separate, funded call under M1 and M2.
`camera_test/html-text-comes-from-the-last-frame`, `world_tools_test/a-picture-is-looked-at-only-when-asked`

An agent can observe named fields of the public view of one copy at one tick.
It can also ask for the last 1–8 ticks with recorded inputs through that tick.
Each gives the count and the same fields immediately before and after, where
those frames are still available. The history adds no input values or identities.
For a published simulation, the workspace rules must match and the camera uses the
workspace scene. For a playtest, both the room owner and the initiator must be able
to read that proposal. The camera uses the scene of that version. Observation
creates no copy. The frame omits viewer presence and other copies. `world_tools_test/observing-a-copy-reads-only-its-public-view`
A ticket alone never starts a simulation. The live connection service releases its viewers when it stops.
`live_test/only-a-connected-viewer-advances-the-simulation`,
`live_test/an-unfinished-reconnect-cannot-keep-an-old-viewer-playing`,
`live_test/stopping-the-transport-releases-its-viewers`

* **S11** A background batch belongs to one open playtest version, room,
  Memory attachment and continuous grant of its owner. The owner can start it
  directly or through an assignment acting for them. It computes only the model,
  without an agent, scene, viewer or copy. Dvergr Jobs own its attempts.
  The completed seed count and its figures are saved together. An explicit
  resume starts a new attempt after the old one stopped and continues in seed
  order. Only a completed and settled attempt gives final means. From two seeds
  onward it also reports sample standard deviations and estimated standard
  errors of the means. All three use the same saved prefix. A new version
  cannot use the old result as its own.
  `batches_test/a-batch-belongs-to-one-version-across-restarts`,
  `batches_test/a-batch-tool-call-can-be-checkpointed`

What makes a simulation something that others can build on:

* **S7** A background batch can check repeatability. Its record names the playtest commit,
  model, seeds, inputs and engine versions. With `verify=true` each seed runs twice from
  initialization. The study declaration must agree across both executions and all seeds.
  A difference in the declaration, any state or the final metrics refuses the batch,
  even after a restart. Only a completed, settled check can report `repeatable?` true.
  `batches_test/replay-includes-init-intermediate-states-and-final-metrics`,
  `batches_test/a-mismatch-refuses-the-batch-across-restarts`
  **Planned:** apply the same check to a recorded history of a live simulation or copy.
* **S8** A model can declare numeric assumptions with defaults, ranges, units and source
  revisions. A trial reports them alongside the results. A comparison names what the
  coarse model omits and subtracts its metric from the finer one in the same view.
  A source citation grants no access. Simmis checks the declaration's form. People
  review whether the model uses the assumptions and the comparison makes sense.
  `study_test/a-study-travels-with-its-model`, `study_test/invalid-declarations-fail-at-load`,
  `study_test/a-pair-must-use-two-real-numbers-from-the-same-view`
* **S9** A completed simulation batch identifies its model, inputs, seeds, count and
  figures. Its explanation distinguishes sampling error from forecast accuracy.
  A trial reports how many steps it spot-checked. Only a verified batch checks full replay.
  A study explains what the returned Foerster contract vouches for. Without one
  it makes no claim about model evidence. An identifier grants no access.
  `result_test/explain-only-the-returned-contract`, `result_test/the-result-identifies-what-was-computed`,
  `world_tools_test/the-example-of-the-guide-works`, `batches_test/a-batch-belongs-to-one-version-across-restarts`,
  `freight_test/freeze-before-scoring`, `shop_test/demand-and-nested-rooms`
  **Planned:** for controlled evidence check current replay rights and visibility of
  derived results separately. A past replay cannot authorize either.
* **S10** A study can compare fixed predictions with later observations. The host checks the
  accepted forecast before requesting evidence. Every named model faces the same cases and loss.
  Only a second, later, accepted proposal with the exact comparison counts as a checked result.
  This says who reviewed those errors, without certifying the model, source or secrecy of a holdout.
  `evaluation_test/paired-loss-on-exactly-the-frozen-cases`,
  `study_review_test/review-belongs-to-two-exact-decisions`, `freight_test/freeze-before-scoring`
  **Planned:** controlled release of previously unseen evidence by an independent evaluator.

* **S12** Results describe the public view of the selected copy at the tick
  on screen, including in history and in a playtest. The live copy can have
  moved on. A missing measure is never filled from a different tick.
  A model can give display hints in `simmis-interface`. Without them the
  desktop still presents the measures. A summary chooses what appears first,
  and all returned measures remain available. Labels, grouping, units, rounding
  and a visual comparison change only presentation. They neither change the
  numbers used for inference and replay nor certify comparability under S8.
  The declaration is public data in the model version and follows S3.
  Differences between models belong in Results. Local playback and console
  diagnostics stay with the viewer. An operation that fails or has an unknown
  outcome follows V1 and V2 independently of its scientific results.
  `world_tools_test/results-describe-the-frame-without-rounding-the-model`,
  `desktop/test/browser.cjs`

* **S13** A model can name ordinary inputs in `simmis-interface`. These are
  public field descriptions, independent of layout. The desktop, a custom
  scene and a trial can all supply the same typed value to `step`. A model
  can also accept other events. The rules still check every input. No
  declaration grants permission, changes an assumption or runs an action.
  An edit in Inputs stays local to the displayed model and copy. Only Apply
  submits it, through the same viewer queue and sequence as a scene input.
  A changed copy or model cannot receive that edit. History shows the value
  at that tick and is read only. A receipt confirms recording under S1.
  Read the next public view to find out what changed.
  `world_tools_test/an-input-is-the-same-event-in-a-run-and-a-batch`,
  `live_test/an-edit-stays-with-its-copy-and-model`, `desktop/test/browser.cjs`

## What people see

* **V1** A control appears only if the server allows it, and the server checks again when it is used.
  `session_test/offered-commands-follow-the-room`
* **V2** Whatever somebody does has a visible answer. If it is not known whether it worked, Simmis says so and
  repeats nothing by itself. `session_test/an-interrupted-command-is-looked-up-and-not-repeated`
* **V3** Unsaved text is never replaced or closed without asking.
  `session_test/typing-during-a-save-stays-unsaved`
* **V4** The screens use the [words](#words) of this page. **Gap:** approve, fork, world and workspace are still on some.
  No test.
* **V5** Show the answer beside the work. When a durable problem needs a decision elsewhere,
  offer a short way back to its source. Derive it from what the person can see now. Remove
  it when resolved or access ends. Opening it moves focus, grants no access and repeats no
  command. Keep connection status separate. Do not keep a second history of notifications.
  For private mirrors (R17, R19, R21), count affected locations once each. Include conflicts,
  unverified and manual uploads, unreadable status, unconfirmed schedule changes and two or
  more consecutive failed scheduled checks. Keep filenames and provider details at the source.
  `session_test/attention-follows-the-current-owner-view`,
  `workspace_google_test/merge-and-sync-from-settings`.

* **V6** Forms for properties, actions and simulation inputs share field
  descriptions and controls. Each source owns the meaning of a field, its
  identity, checks and submission. An agent can inspect the property
  descriptions of the same published revision it can query. A matching name
  grants no access and creates no connection to a record.
  A personal notebook and a simulation can compose the same bounded cards,
  tables and bars. A notebook records the result of an explicit evaluation.
  A simulation report belongs to the displayed public frame, including in
  history and playtests. A zero-second preview of model source shows only
  the opening frame, before any step or input. Opening a report runs no code from it, sends
  no input and changes no measurement (S12, S13).
  `collections_test/every-kind-of-property`, `actions_test/lending-a-tool`,
  `notebook_test/private-evaluation`, `world_tools_test/one-report-in-a-run-and-a-public-frame`,
  `world_tools_test/preview-the-opening-frame-before-any-step`,
  `freight_test/freight-report-follows-the-same-day`, `desktop/test/browser.cjs`.

* **V7** A desktop refresh takes its wake cursor before reading. The server may share the latest
  public page at one room database value. Across values of the same open desk it may
  reuse only a completed, retained page with the same Datahike dependency token.
  Acquiring the workflow enrolls the room slug and all message, activity and tool-use
  attributes in that transaction. A missing or changed selector or token requires
  a fresh read at the new value. The token never certifies access, the journal or
  viewer-specific fields. The page retains only timeline fields, public activity
  labels and visible reply and thread references. It drops raw tool data and reasoning.
  A page over 524,288 UTF-16 units of message text is served without retention. An edit,
  deletion or desk close retires the slot even when preparation is late or the commit
  acknowledgement is lost. Recent activity follows the last twelve eligible command IDs
  in journal order, counting a replaced receipt only once, both live and after replay.
  Session and directory preparation share one organization value. Capture under
  admission takes a fresh value for the viewer and room checks and retries if
  preparation is stale. Final validation takes another fresh value, even for
  an unchanged session. No observed value authorizes a later command.
  `server_test/one-organization-value-per-stage`
  At one organization value, a session may reuse its
  directory and readers of a room may share its member list. The server can share names and
  public contact fields across viewers at that value. Account details, usage and live settings
  remain per viewer. A cache hit does not write the slot. Readers can share an in-progress
  calculation at the same value, outside admission. A new value never waits for an older
  calculation. For the latest chat, admission captures the room and organization values,
  journal, viewer and current cache slot. After leaving admission the reader decodes the
  public page. Readers may share its public rows only at the same journal
  value and name directory. A change to either recomputes the rows even if
  the page token is unchanged. Apply rights, ownership, Run summaries and
  private evidence separately for each viewer.
  `conversation_test/latest-rows-follow-the-journal-and-directory-independently`
  A later edit
  retires that slot even if decoding has yet to start. Unfinished call captions depend
  on a live speech file, so those rooms still render under admission.
  The desktop renders history and thread windows from the same pinned inputs
  outside admission. A cursor, thread or explicit limit bypasses the latest-page
  cache. Compact lookups and conversation lists remain synchronous.
  All full windows of a room in one observation share the viewer's activity.
  Admission samples live controls and checks proposal visibility. Deferred windows
  derive the funds display, schedule and Run families outside admission from the
  pinned organization and room values. The family limit counts only Runs reachable
  through same-room parent edges. A displayed balance never approves spending.
  `server_test/owner-activity-uses-one-pinned-read-across-windows`
  `server_test/history-windows-use-the-pinned-room-outside-admission`
  A room's latest chat, explicit windows and calendar
  timeline in one observation use the same pinned journal and room database pair.
  Calendar message scans and the merge across rooms run after leaving admission.
  Calendar sources, appointments and planned activities are captured under admission.
  Private calendar delivery receipts are joined to the viewer's rendered cards before
  compaction. Direct operations keep their synchronous path. Readers can use an open
  Memory while another opens. Preparation reads book titles once per visible open Memory.
  A cold open can still require a read at admission. A newly created book can appear
  on the next refresh. The desktop requests at most three visible rooms.
  If the organization value changed during preparation, the desktop reader releases
  admission and its rendering slot and prepares again within the same deadline.
  At that exact value it can reuse the catalog's management decisions and the viewer's
  access revision. Handoff checks the session and room delivery owners again. It recomputes
  access at a different organization value, even if the directory version is unchanged.
  A queued handoff keeps only a weak reference to the organization value.
  A workspace reads the published room journal position before taking the room database
  value. Slots are contiguous and the writer publishes each position only after commit.
  When the next slot is absent at that value, the workspace can read the two together
  without taking the room monitor. The desktop reader takes a publication wake before
  checking the pair. If any commit is ahead of publication, it drops the whole capture,
  leaves admission and returns its rendering slot. On installation or closure it retries
  with current authority and the original wake cursor. A lost acknowledgement closes
  that owner. A direct workspace read can still wait on the room monitor.
  This orders the journal with the room value only. A post can precede its Run's
  publication receipt, and live controls and balances can advance independently.
  Rights, names on messages, Run details and live controls are applied for the current
  viewer. Run summaries read traces at the page's room value and check each referenced
  Memory at most once for this viewer at one organization value. Those decisions expire
  with the page. A new post can arrive on the next refresh.
  Before sending, a changed session, access revision, room delivery owner or edit marker
  invalidates a pending answer, including a calendar-only read. The adapter checks after
  encoding and any revocable queue, at the last controlled handoff. It also checks the
  calendar grant and expiry at that point. This does not synchronize independent stores.
  `server_test/calendar-and-chat-pin-one-room-value`, `server_test/revalidate-at-handoff`,
  `server_test/publication-wait-yields-to-other-rooms`,
  `files_test/published-stores-are-readable-during-an-open`, `server_test/book-titles-follow-room-access`,
  `conversation_test/recent-commands-follow-the-journal`, `conversation_test/shared-page-keeps-only-timeline-facts`,
  `conversation_test/an-edit-retires-even-a-late-preparation`, `conversation_test/only-public-references-are-shared`,
  `channel_test/independent-projection-bases`, `channel_test/only-a-completed-page-crosses-snapshots`,
  `conversation_test/latest-page-follows-the-tracked-room-value`, `server_test/latest-page-outside-admission`,
  `runs_test/an-answer-keeps-the-steps-behind-it`, `server_test/workspace-reads-an-acknowledged-prefix`,
  `server_test/observations-during-a-post-and-deletion`, `server_test/observing-while-access-changes`
* **V8** The desktop can keep its directory, public contacts, room members, attribution
  names and latest chat pages only when the server names the same prior content for
  that viewer, access revision and section. A digest of a shared collection can stand
  for that exact immutable collection only. An update to one field replaces it independently.
  Personal settings, balances and Run controls always come from the new answer.
  A page may advance by one post.
  A missing room disappears. A missing predecessor requires a fresh view. An answer to an old
  subscription cannot advance the cursor. Private mail, calendar and external status keep their
  own freshness checks. Clients that do not send view heads get full pages.
  A tab holding a shared wait represents every other tab on that cursor and wakes on
  every post. An independent reader may skip a plain append only if it can follow an unbroken sequence
  of wakes and its visible rooms, windows and calendars exclude the affected room.
  Unknown interests, searches, briefings, a missing successor and general wakes require
  reconciliation. Skips never extend the original idle deadline.
  `channel_test/subscription-pages`, `channel_test/public-roster-sections`,
  `channel_test/a-reader-only-skips-a-proven-unrelated-append`,
  `server_test/post-demand-includes-timeline-only-rooms`, `server_test/shared-and-independent-waits`
* **V9** A waiting subscription takes no rendering slot. After wake, up to 128 refreshes
  can be in progress through the end of the write, including up to eight assembling and
  encoding replies. A publication wait counts toward the 128. The 20-second idle poll,
  rendering admission and publication retries share a 28-second wait budget. Already
  running work and socket writes can take longer. A full queue or exhausted wait budget
  returns HTTP 503. The desktop reconnects with a fresh
  view. A slow socket never holds a rendering slot or the admission lock. These bounds
  apply to refresh work, not to idle connections or all HTTP requests.
  `server_test/bounded-observation`, `server_test/a-publication-retry-has-one-deadline`

## Operating an instance

* **O7** With the optional container limits, all machines of the instance together have CPU and
  memory ceilings below those of the instance. Room capacities still apply inside the pool.
  With optional room slots, Ableger caps each resident account at one equal share of the pool.
  Forks share the account. A full pool refuses new accounts before execution with a retryable
  result. A frozen machine holds no slot. Idle live machines do.
  Reject a configuration that leaves no room for the server. Limits do not guarantee a minimum
  share for a room. Keep accounting and admission independent of diagnostics.
  `deploy/check-limits.sh` runs two instances, checks the effective limits, runs a machine and
  checks that a post keeps its receipt over a restart. With `--pressure` it also checks concurrent
  writes under guest load, loss and recovery of diagnostics, scheduled work and a saved file after
  restart. `room_memory_test/programs-have-a-limit-of-their-own` checks room limits.
  On the server, each room asks Spindel to yield between work items after 5 ms, even before
  the item budget is spent. A single callback can run longer. This sets no latency guarantee.
  An instance can opt into Spindel's round-robin JVM dispatcher. Allocate one executor account
  when opening each room, keep it for its forks and close the dispatcher after all owners join.
  It orders worker entry. Inline turns, machine slots and monetary accounts remain independent.
  `scheduling_test/a-fork-submits-through-its-rooms-account`, `scheduling_test/queued-until-entry`.
  With a duration, the pressure test uses normal JVM compilation and runs a warm-up,
  a baseline, guest load and recovery. For each period it reports request latency, server
  and guest CPU use and how often the instance hit its CPU quota. It checks
  per-account CPU and memory ceilings, refuses a third account while
  both slots are busy, and checks the occupancy and refusal counters on both instances. It does
  not establish a bound on waiting time for a room when all slots are occupied.
* **O1** Liveness means the server answers. Readiness also checks free space for changes, reads from open
  databases and checks that local writers still accept work. It makes no test transaction.
  With the optional data overlay, require a pre-existing volume. Reject a filesystem reporting
  zero or more than the configured capacity before initializing the instance. The filesystem
  owns enforcement. Below the 256 MiB reserve, keep reads available, reject new posts and
  resume writes when space returns. `deploy/check-limits.sh --storage` checks this across
  two installations with separate journals.
  `server_test/health-and-measurements`, `server_test/a-server-that-cannot-write-is-not-ready`
* **O2** Measurements are off without a token. With one, the server requires it to read them. A count of
  warnings and errors carries their kind and level. Keep messages, paths supplied by people, provider
  output and secrets out of measurements and alerts. The refresh gauges count occupied slots,
  queued readers and active renders. A counter records refusals at capacity.
  `server_test/instance-and-machine-pressure`
  `server_test/health-and-measurements`, `server_test/warnings-are-counted-by-kind`. **Gap:** the test covers access but there is
  no general check on the labels of libraries.
* **O5** The server groups Konserve measurements across stores before counting. It samples active
  top-level model workers, including those waiting for helpers, and rooms blocked for recovery. It reports
  the longest silence of a worker from the start, a model step, streamed text or a change in helper wait.
  Silence alone never declares a failure.
  `server_test/store-measurements-are-grouped-before-export`, `server_test/model-progress-is-sampled-without-room-labels`
* **O3** A healthy instance can still have work that cannot progress. Distinguish a Run executing,
  waiting for someone, waiting for a service and blocked on recovery. Distinguish finishing execution from
  recording the result and settling its cost. A scheduled task is overdue only while enabled and due.
  Sample open desks without acquiring the room lock, opening a Memory or replaying history.
  Report elapsed time in a worker phase, time since publication of an unanswered request
  (using the recorded result time), and lateness from the effective schedule including idle wakeups.
  A source read is outstanding only on the clock performing it. A lost result never restarts a read.
  `server_test/outstanding-work-has-bounded-labels`, `automation_test/scheduled-waits`.
  During execution, distinguish Dvergr's tracked model calls, individual tool executions and
  checkpoint attempts of the top-level Run. Time each to exit including errors. Measurement
  cannot turn a completed call into a retry. Count pending dispatcher submissions until entry.
  Report kernel pressure separately for the instance and machine pool, and slot occupancy
  and refusals from Ableger's admission state. `server_test/instance-and-machine-pressure`.
* **O4** For failures in model workers, credit return and scheduled observations, count the operation and a bounded reason in the component
  that can identify it. Correlate the instance, time and event kind with a restricted log entry and, where
  applicable, an opaque Run or operation id there. Keep new metric labels independent of the number of rooms,
  people, files and Runs. Use the same stage and reason vocabulary for counters and the restricted journal.
  Measure personal connection and private mirror attempts by stage, outcome and duration.
  Omit identities, addresses, file details and provider messages from these measurements.
  Distinguish program restoration before hire from handover after execution, and result recording
  from reply insertion and publication acknowledgement. On recovery, reuse the recorded response
  identity. Reporting a failure must never dispatch work again or change settlement.
  `runs_test/failed-boundaries-preserve-the-error-without-logging-its-contents`,
  `runs_test/lost-publication-acknowledgement-replays-neither-hire-nor-post`,
  `diagnostics_test/independent-journals`. **Gap:** Datahike metrics still
  include database ids. Other operations do not all classify failures yet.
  Diagnosis inside Simmis follows the same rights as the underlying work. Monitoring grants no rights to
  read rooms, repeat actions or spend money.
* **O8** An instance can keep a local diagnostic journal on a separate volume. The journal
  receives selected fields from the existing log handler. It excludes message text and arbitrary
  event data. If enabled, its health and losses appear in the measurements without Run ids.
  Sample queue capacity and usable space on the journal volume independently of the data disk.
  The journal is best effort and never determines settlement or recovery. `diagnostics_test/independent-journals`.

## One mechanism for each concern

What is in the last column goes. Until then, nothing new is built on it.

| Concern | The one | Goes |
|---|---|---|
| Who may | `organization/can?`, narrowed by `memory/admit` and, for a Run, `run_authority/run-scope` | |
| Room calendars | `period/coordinates` defines the interval shown by `review.calendar/view`. `room_calendar/service` checks the room owner's approval and the account permission before refresh and display (R11). Provider adapters return a bounded schedule. `requests/project` indexes confirmed room entries for `period/room-schedule`. Only `calendar_delivery/change!` submits a reviewed copy (R11, R16). | |
| Personal connections | The organization owns the records. The host checks them in `github_credentials/authorize` and `mail/observe`. `mail_sync/service` runs separately approved private refreshes. The host manages durable, individually reviewed permissions in `external_accounts/service` (R16). It holds temporary Google access in `google_connection/service`. `room_connections/change!` routes each room to its own Telegram group (E13, E15) or public Slack channel (E14). `controlled_mail/check-once!` verifies privately and `controlled_mail/share!` requires a separate room decision (E8). | |
| Reading conversations | The desktop observes room threads (E7) and private Memories (R13) through their own readers. The controlled reader checks the approved selection and attachment together before listing or opening it in Conversations (E8). The desktop checks the same rights before starting a native room thread and when showing its link back to the source (E9). `mail/rehearse-reply!` uses the same private reader to simulate a reply. What came from Telegram or Slack is read through `conversation_source/admitted` (E14, E15). `controlled_mail/suggest!` changes the suggested wording. `mail_delivery/change!` controls private and shared email submission (E9). Only `telegram_bridge/drive!` sends to a Telegram group (E11). | |
| Operation feedback | `command_status/view` shows the current command. `ui.feedback/attention` derives links to unresolved work from authorized views and `command_status/indicator` opens them (V5). `mirror_store/attention` reads only receipt counts for the owner's view. | |
| Private file mirrors | `file_mirror/service` checks the personal permission and approval. `mirror_store/refresh!` publishes a private revision and `mirror_store/preview` reads it (R17). `room_mirrors/service` checks reviewed access to one version through `organization/mirror-path` (R18). `mirror_sync/service` manages automatic refreshes (R19). `mirror_proposal/service` reviews a proposed text replacement for download (R20) or merge and conditional sync (R21). | |
| Connected file imports | `file_import/service` binds an adapter's selection to the account and destination. `git_server/change!` creates an ordinary draft (R12). `mirror_draft/copy!` uses the same path for a single file (R22). | |
| Changing files in a Memory | `files/publish-batch!`, and `branches/accept!` for what was made on a branch | |
| Deciding | Proposals, and cards of actions | |
| Starting an agent | `model_turn/command!` uses Dvergr's public host hire API. A replay identifies existing work. | Speakers without a language model. The server says who answers a message, not the browser. |
| A review across Runs | An approved Dvergr room program, with its committed state | |
| Code of agents | The workspace of the agent. Dvergr owns its lifetime. Local catch-up revisions belong to its host state. | |
| Reading a page as blocks | `documents.blocks` and `knowledge/project` | |
| Types | `Schema/managed.edn` | |
| Moving files and their links | `arrange` | |
| Background simulation batches | Dvergr Jobs and `simulation.store` | |
| Live simulation results | Public view of the displayed frame and optional `simmis-interface` in the model (S12) | |
| Forms and reports | `presentation/field` and `memory.forms` for controls. `presentation/compose` and `ui.report` for readings (V6). | |
| Simulation inputs | Ordinary events for `step` (S1, S13). Optional field descriptions in `simmis-interface`. The desktop uses the same fields as page actions. | |
| Rules and histories | Model files with `simulation.store` | A second generator in sheets. Simulated rooms stay, see [Open](#open). |
| Health and measurements | `desktop.health`, with the paths and names of Datahike's server ([operator guide](deploy.md#checking-an-alert)) | |
| State in the browser | `sync.reader/observe!` assembles one authorized response. HTTP `/observe` carries it. `sync.channel` and the desktop check the predecessor (V7–V9). Kabel carries live simulation frames. | A second subscription loop for the same views. |

## How it is tested

Tests keep the rules of this page true. They say what people and agents can do and see, so that everything
behind it can be replaced.

| Kind | Question | How | When |
|---|---|---|---|
| Function | Is it decided and computed right? | Values in memory, every case | Every pull request |
| Room | Does a command keep the rule, also after a restart? | Operations on real stores, with a scripted language model | Every pull request |
| Screen | Can a person do it and see what happened? | The browser on a real server | Every pull request |
| Company | Does the work of a business go through from end to end? | One invented company that uses all of Simmis (T7) | Every pull request |
| Evaluation | How well do agents manage it? | Real language models, several attempts, a score | On request, and before a release |

[Proofs](#proofs) are apart from these. They check the idea of a gate, and a test ties it to the code.

* **T1** A rule is checked where it can break. If a function decides it, its cases are checked on the function, and
  one room test shows that the command asks it. The screen tests don't go through the cases again. No test.
* **T2** Room and company tests act through operations, and look at what the caller gets to see. They reach inside only for
  what no operation can cause, such as a crash between two steps. **Gap:** many read the state of the
  host or private functions. No test.
* **T3** A test sets up only what its rule needs. A company or a room is made once by ordinary commands, and each test
  gets a copy of its own in another folder. So no test sees what another one left behind, and every test also opens a
  moved instance (R9). Two tests become one only if they need the same setup and it stays clear what failed. What
  protects from crashes, or concerns access and money, stays on its own. No test.
* **T4** Tests that decide about a pull request use no real language model and no internet. They wait for an event and not for
  a time. A time limit only ends a test that hangs. No test.
* **T5** A pull request has its answer in ten minutes. When a job takes longer, it fails and lists its slowest tests, and
  one makes room instead of raising the limit. Studies and example companies, which nothing in the server uses, run
  after the merge. **Gap:** only the room tests have a limit, and the first run
  after a change of dependencies takes about two minutes longer, because it compiles them. No test.
* **T6** A fault that somebody found gets a test before it is fixed, of the first kind above that shows it. No test.
* **T7** The company tests are one invented company with the work below. People, agents and programs each do
  their own part, through operations. A test asks for nothing that Simmis cannot do for real. The server is stopped in the
  middle and goes on from a copy in another place. What came of the work is read as people read it, and not from the
  script of the agent, so that the same checks can judge a real one (T8).
  `work_test/from-an-inquiry-to-a-tool-that-came-back`, `work_test/an-invoice-is-checked-posted-and-corrected`,
  `work_test/a-colleague-leaves`, `work_test/order-stock-from-a-copy`
  The desktop opens one company after the first two stories and the stock trials. Each of its people finds in the browser
  what they may see, and goes on with the work (`desktop/test/work.cjs`).
* **T8** The [company evaluation](experiments.md#evaluate-harbour-tools) gives a real agent one job from
  T7 or the whole week in T9 in a fresh company. Stock planning requires two selectable trials and the right recommendation. A phone
  inquiry requires one customer draft for Kim with the contact details, linked tool, timing and call preference.
  Both leave the Memory unchanged until review. Lending requires an exact request for the drill, a ladder loan
  under the room permission, no duplicate loan after moving the company and separate consent for the return (C3).
  Invoice review requires the overcharge and posting status before Sam acts, then the reversal, entry count
  and signed balances after correction (M4). The agent only reads the book.
  In a handover the agent asks for a loan before Sam leaves. After Kim inherits the room and Suppliers,
  the agent starts fresh and reports the accepted notice and loan. Sam loses access and only Kim’s newly
  approved recurring work runs (R4, R6, R9, A5). Kim pays for the new Run alone.
  The evaluator plays the people and checks the result after reopening. It costs credit, varies, and never
  decides about a pull request.
  [Evaluation runner](../runtime/test/is/simm/desktop/company_eval.clj), `work_test/order-stock-from-a-copy`,
  `work_test/from-an-inquiry-to-a-tool-that-came-back`, `work_test/an-invoice-is-checked-posted-and-corrected`,
  `work_test/a-colleague-leaves`

* **T9** One working week keeps the same company through five stages. The loans use the customer
  accepted on Monday. The invoice is checked against Wednesday’s accepted trial order and the
  supplier quote. The drill return waits for the new owner. After transfer, relocation and review,
  the new owner’s agent reports the closure day, remaining loan, order quantity and corrected expense.
  The evaluator checks the records again after reopening. The days order the work without changing
  the clock. The scripted week runs in CI. The real agent is optional (T8).
  `company_eval_test/one-week-at-harbour-tools`

| Work of the company | Goes through | Needs |
|---|---|---|
| An inquiry becomes a customer record | An agent reads a message and drafts a record, a person corrects and proposes it, another accepts it, others find it (C1, C6, D3) | tested |
| A tool is lent and comes back | An agent asks, a person says yes, the owner allows it for the room (C2, C3, C5) | tested |
| A purchase order is prepared | Two packs meet the same demand. Kim proposes the one that fills every request and Sam accepts it (S4, S6, D3, C5) | Sending it to a supplier is a separate effect (C4) |
| An invoice is checked, posted and corrected | An agent compares it with the order, a person posts it, a second entry corrects it (M4) | tested, C4 and M6 for an agent to post it |
| A colleague leaves | Their rooms, Memories and recurring work get a new owner, and their agents start afresh (R4, R6, R9, A5) | tested |

At the end of each, books balance and all credit is somewhere (M1, M4), links lead to a page, everybody sees
only what they may (R1, R2), and nothing is left waiting that nobody is shown (V2).

## Open

* For [Mail and other conversations](conversation-memories.md), how people approve later
  messages and changes to the audience, how long a source can be kept, and what would
  allow an assistant to use it or a sender to deliver a reply (E7–E9).
* How to give an external assistant access to one room and authorize work with external
  accounts (D1, C4 and D8). See the [draft contract](connector-authority.md) and the
  [EACL compatibility study](eacl-evaluation.md).
* Where people and agents see that a block can have types (B7), so that it does not confuse them. This is
  settled together with how agents work on a wiki, and until then no screen or tool offers it.
* How the properties of a block are written (B8). `key:: value` is what Logseq and the Dataview plugin of Obsidian
  read. It has to survive that a type or property gets another name, as the header of a page does.
* What happens to a record in a page that others refer to, when somebody deletes its text (B7). Deleting a page like that is refused.
* Whether a page can show another page or block in place, as `![[Page]]` does in Obsidian. Today this shows pictures only.
* How people see agents that act inside a simulation. Until that is decided, simulated rooms with clocks of
  their own (`simulation.room`, `network`, `coupled`) are for programs in Clojure and have no screen.
* Who may say that somebody is affected and can object (D5), and how a refusal is shown.
* How a room stops following another one (N4), and what happens to its limits then.
* Whether people can vote, and pass on their vote. If so, that would never change rights by itself.
* Who counts as one person, when rooms of several instances decide together.

## Proofs

[Model checks](../formal/README.md) prove properties of small models of the gates, not of the code.

| Rule | Theorem | Tied to the code by |
|---|---|---|
| R4 | `dispatch-requires-authority` | `server_test/withdrawal-while-a-plain-post-commits` covers admission and later publication. |
| A5 | `slot-at-most-once`, `claimed-stays-claimed` | No test |
| V1 | `observation-trace`, `observed-progress` | No test |
| V7 | `same-prefix` | `server_test/workspace-reads-an-acknowledged-prefix` tests read order. The model covers prefix agreement only. HTTP tests cover wake-up, cancellation of access and permit release. |
| D3 | `acceptance-requires-review` | `acceptance_test/acceptance-conformance` |

The next model is the decision rule (D5 to D7). It extends the function of D4, `is.simm.decision/missing`, and is
written before the server uses it, so that the server and the proof share it.
