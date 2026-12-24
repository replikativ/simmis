# Calling Simmis from MCP and Clojure

With the desktop host running, configure a stdio client to execute
`python3` with the absolute path to [desktop-mcp.py](../scripts/desktop-mcp.py).
Use the same state directory and port as the launcher. The client gets the rights
of the account in `account.edn`, or of the EDN file with `:email` and
`:password` you pass as `--account`. There is no separate delegated agent
identity. A program with local access to such a file can use that account.

Discover tools with `tools/list` and accessible rooms with `simmis_rooms`.
The directory lists authorized paths and their generations. For a linked
read, pass `room`, `memory` and `generation` to `simmis_document`.
Anyone can call `simmis_create-room` with a UUID command and a title. The UUID
also identifies the new room. An optional `parent` names a room they can
read. The new room is private to them and receives its own conversation
and store. Navigation does not grant membership, delegate funds, fork an
interpreter or copy files. Use the returned `native` ID in `simmis_rooms` for its
Memory. Never infer it from the room ID.
Use `simmis_link-memory` with a new command, destination room, source Memory and
mode (`attach`, `default` or `detach`). Supply `permission` (`read`, `propose`
or `write`) to change access, which attaches it again. A new attachment
defaults to `read`. Changes to people, rooms and Memories belong to no single
room, so look up their receipts by `command` alone. A room's native checklist remains the
explicit target of workspace, propose and resolve even when a different
read-only path is the navigation default.

## Submit a checklist change

Read `simmis_workspace` with the `room` id from `simmis_rooms`. Pass the returned checklist
basis, a fresh UUID string in `command`, the same room and replacement
`text` to `simmis_propose`. Look up the command with `simmis_receipt`.
If an acknowledgement is lost, reuse the exact request including the room
and UUID. Use a new UUID for a new intent. Checklist changes and
[proposals for files](proposals.md) have operations of their own.

## Collaboration operations

In an embedded host use an authenticated actor from the current session.

```clojure
(require '[is.simm.desktop.operations :as ops])
(ops/invoke! host actor :workspace {:room room-id})
```

The [operation catalog](../runtime/resident/is/simm/desktop/operations.clj)
defines the browser, MCP and Clojure interfaces. For an external process use
the stdio bridge instead of reopening a running desktop's stores.

| Operation | Arguments and result |
|---|---|
| `simmis_create-memory` | UUID command, title and optional parent Memory. Read direct ownership from `owned`. |
| `simmis_add-member`, `simmis_remove-member`, `simmis_transfer` | UUID command, room and person id from `settings.people`. For the room's owner. Remove yourself to leave. `simmis_transfer` also takes a `memory` instead of a room. |
| `simmis_create-token`, `simmis_revoke-token` | An access token for [Git](git.md), with a UUID command, a name and optional `days`. The reply has the secret as `token`, only the first time. Read yours from `settings.personal.tokens`. |
| `simmis_read-proposal`, `simmis_decide-proposal` | A [proposal](proposals.md), by `memory` and `id` from `proposals` in `simmis_rooms`. Reading one gives its versions, commits and changed files, and with `path` and `side` (`before` or `after`) the bytes of a file, and with `effects` what it changes by name and what else uses that. `checks` are the programs that ran on exactly this version. Pass the `tip` you reviewed and a `decision`: `accepted`, `rejected` or `withdrawn`. |
| `simmis_add-person`, `simmis_invite`, `simmis_set-role`, `simmis_set-status` | For admins. The first two return a one-time `invitation`. Open `/#join=` followed by it to choose a password. A retry does not return it again. |
| `simmis_allow-programs`, `simmis_set-programs` | Let agents [run Python or Node.js](room-agents.md#let-agents-run-python-or-nodejs). First an admin with `enabled`, then the owner of a room with `programs`, a list of `python` and `node`. |
| `simmis_files` | Memory ID and generation. Include room for an attachment. Omit room for direct ownership. Optional path and revision select one file. Use `focused` with a path to receive only linked file metadata alongside the document, backlinks and history. Use `folder` (root `/`) or `search` for metadata and pass `next` as `after-path` to continue. Reuse `if-head` only for an identical request. |
| `simmis_code` | Memory ID and generation, with the room for an attachment, a `name` and a `question`: `definitions`, `uses`, `impact` or `history`. See [what uses this?](code.md). |
| `simmis_save-file` | Same scope, UUID command, path, text and observed revision as basis. Empty stores use `"empty"`. Reuse the entire command for retry. Direct changes require Write on this exact path. |
| `simmis_file-receipt` | Check your command in the authorized Memory without writing. |
| `simmis_workspace` | Room, optional thread root UUID and exclusive before-message UUID. Pass the returned `older` cursor for another page. Use `anchor` instead of `before` to include a specific public message at the end of the page. Thread results also carry the authorized root. Optional `limit` is 1–200, default 50. Reuse it with `anchor` set to `newer`. The final forward page may overlap. |
| `simmis_evaluate` | Owner of the room only. Pass room, native Memory ID, generation, path, the document revision as basis, one saved unit ID from `document.units` as unit and a new UUID command. |
| `simmis_repl` | Owner of the room only. Pass room, text and UUID command for a scratch expression. |
| `simmis_execution` | Query your own receipt by room and command. Check execution status and optional report. An admission receipt alone does not establish success. |
| `simmis_post` | Room, UUID command, text and optional reply-message UUID. Mention a named agent, use `/ask @handle` for manual responses or start with `@guide` for the Guide. |
| `simmis_ask-model`, `simmis_model-run`, `simmis_stop-model` | Model request, status and cooperative cancellation. See [agent Runs](room-agents.md). |
| `simmis_add-agent`, `simmis_set-agent` | Manage local assignments using the workspace agent-version as basis. See [room agents](room-agents.md). |
| `simmis_program`, `simmis_set-guide` | Inspect the bundled source and empty effect table. Change enabled state with room, UUID command, enabled boolean and current guide-version as basis. |
| `simmis_source` | Room for starter metadata. Add path and revision for verified source at the installed head. |
| `simmis_recover` | Explicitly finish your interrupted room creation, without a room, or your local speaker post in the original room by command ID. A passive receipt only confirms the original entry. |

See [Memory](memory.md) for typed pages, [linking](linking.md) for historical
reads and [workflows](workflows.md) for recurring work.
