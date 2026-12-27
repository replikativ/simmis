# Building a client or extension

## Authority

Use the [same operations](mcp.md) for desktop interactions and automation.
The server determines the actor from the session. Send the exact room,
Memory and attachment generation returned by the authorized directory.
Direct ownership omits the room. A parent in the sidebar grants no rights.
A change to an attachment can invalidate an existing route. Reopen the
directory and clear stale results when authorization changes.

Each instance serves one organization. [Invite people](desktop.md#people-and-rooms)
and wait for them to join before adding them to rooms.
Keep personal preferences, organization membership, room assignments and
system policy separate. A user with access to a Memory can read the
whole Memory. Place confidential data in a separately authorized store.
Filtering a table or choosing which fields appear in a card only changes
the presentation.

## Writes and receipts

Read the current basis before changing a resource. Generate a command ID
once per intent and retain the request until its outcome is known.
After a disconnect look up the receipt or retry with the identical payload.
If the basis changed, compare with current state before issuing a new
command. A model admission, answer, wallet settlement and adopted file
are distinct observations. Use the [review operation](proposals.md) to
publish an agent edit. See [recurring work](workflows.md) for delivery
semantics and [linking](linking.md) for pinning source evidence.

## Money and memory

An agent needs money to call models and server memory to run code. Dvergr
defines both, as [budgets and capacities](https://github.com/replikativ/dvergr/blob/main/doc/spec-v2.md#7a-capacities-added-2026-12-25):
money is spent, memory is held for a time and given back. A fork of a room
has money of its own and shares the memory of its room.

Simmis adds who decides and who sees it:

* Admins set the limits of [memory](desktop.md#limit-the-server-memory-of-a-room).
  The organization stores one for every room, and rooms may have their own,
  which wins. Without either, Dvergr's default applies. Simmis gives the limit
  to Dvergr when it opens a room and when an admin changes it.
* Programs that run in machines hold memory of their own, with its own
  limit. The server provides this capacity to Dvergr as `:programs`, only where
  it has machines, and the operating system enforces it. Their copies on
  disk are another, `:program-files`: at its limit no other program starts, and each
  copy reserves its space before it is written.
* The owner of a room decides what its programs reach outside, within what admins
  allow. Dvergr's [gate](https://github.com/replikativ/dvergr/blob/main/doc/tools-and-sandbox.md#a-way-out-for-programs)
  enforces it and asks Simmis at every connection, so a change needs no restart. The
  choice belongs to the room, never to a frozen copy of its programs. Calls through
  the gate are not undone or replayed with a Run.
* Programs belong to the workspace of an agent like its files. After a restart
  they go on from where the last settled Run left them, or the agent is told
  that they ended.
* Everybody in a room sees what it holds and its limit. A client shows this
  quietly and speaks up only when the room is full.
* The amounts say what is held now. They are no records: do not store them or
  bill for them. Those of code are estimates, so do not show them as exact.

## Design for the activity

Start with what a person is doing. A meeting begins in the room, stays
connected while people navigate, and returns its evidence to that room.
Keep the composer for conversation. Put recovery tools such as file import
beside the activity they support. Give icons a keyboard-accessible name
and a brief explanation before the user acts.

* Let the operator connect a service once. Reuse the room’s current
  authorizations. Keep capture, sharing with a room, sending to a model
  and adopting changes separate. Make the audience visible before sharing.
* Use a stable identity across retries, reloads and clients. Show outcomes
  and interventions inline. Derive status and links from the underlying
  Run and proposal. Keep discussion and longer evidence in the thread.
* Keep recording indicators and stop controls reachable when the user
  changes tabs. Release devices when the session or room access ends.
  Never infer consent from opening a view.
* Treat generated screens, transcript text and speaker labels as data.
  Only host-authorized actions can dispatch work. Give the reader a path
  from a proposed claim to its evidence, including uncertainties.

## Rendering

Keep drafts and selection local. Make passive reads safe to repeat.
Render controls from server-authorized state. For example, opening an
old automation message should show the current status of the referenced
activation. Copying its Markdown should never create a working approval
button. Use the [desktop REPL](desktop.md#develop-with-a-warm-repl-and-shadow)
to iterate on a view.

## Optional directory replica

The desktop can serve a narrow replica for sidebar folder navigation.
Build the optional module from `desktop` with
`clojure -J-Xss4m -M:build -m shadow.cljs.devtools.cli release directory`.
Set `SIMMIS_DIRECTORY_REPLICAS=1` on the desktop server. Without that flag
the existing projection remains the default. The same fallback applies to
large trees, unavailable workers, failed storage or an invalidated root.

After building the desktop and directory worker, run
`./scripts/test-desktop.sh --built --directory` from the repository root.
It uses a disposable profile to check a cold read and a second read from
IndexedDB. Both must verify access with the server.

There are two different commits. The source Geschichte revision identifies
the published file tree. A separate immutable Datahike commit indexes only
its paths, parents and sizes. The server keeps up to eight such directories
in memory. It builds them on demand, with a maximum of 4,096 files and
4 MiB of encoded objects per directory. The host rebuilds
the directory on head change under the host lock. Measure that cost before
enabling it broadly. It never serves arbitrary objects from a Memory or
room database. Those can include private stages, internal mail or receipts.

A dedicated worker opens the directory at the issued commit. Konserve Sync
pull reads missing EDN objects through the desktop's authenticated POST
transport. The worker uses a frontend-only IndexedDB tier. The JVM and
worker share the folder query and paging code. The server checks the exact
attachment, generation and current head for each object and again before
the UI accepts a warm result. A changed head invalidates the read. The client
uses disposable cache names per access route, clearing them on session and
policy changes. A crashed tab may leave downloaded names on disk. This mode
is intended for development on a trusted device. Full files, private room
data and Scriptum remain server-side. This is not a general-purpose
replication endpoint.
