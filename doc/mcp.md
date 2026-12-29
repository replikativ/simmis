# Calling Simmis from MCP and Clojure

## Read one Memory

Room settings → Agents manages resident Simmis agents. External assistants
connect from the command line. This connection lets the assistant call Simmis.
It does not install tools on a resident agent.

Start the desktop. On the owner's machine, choose the exact room, Memory and
attachment generation from the directory. Use the owner's account file only for
management. Granting access discloses **all published text and file names** in
the Memory to anyone who can use this client, including its model provider.
Use a separate OS identity for an untrusted client. Give it only the generated
credential in a protected file and the [relay](../scripts/room-mcp.py).

```sh
python3 scripts/room-mcp.py choices --account ./account.edn
python3 scripts/room-mcp.py grant Hermes ROOM_UUID MEMORY_UUID GENERATION ./hermes.key --minutes 60 --account ./account.edn
python3 scripts/room-mcp.py list --account ./account.edn
# Configure this command as the client's stdio server
python3 scripts/room-mcp.py serve ./hermes.key
python3 scripts/room-mcp.py revoke CLIENT_UUID --account ./account.edn
```

In a client that accepts an `mcpServers` map, use absolute paths on the
client machine. Replace both example paths with the ones you chose.

```json
{"mcpServers":{"simmis":{"command":"python3","args":["/opt/simmis/scripts/room-mcp.py","serve","/private/hermes.key"]}}}
```

For Hermes use the `mcp_servers` section in its YAML configuration.

```yaml
mcp_servers:
  simmis:
    command: python3
    args: ["/opt/simmis/scripts/room-mcp.py", "serve", "/private/hermes.key"]
```

Use one grant per assistant. The relay can restart with the same key until
the grant ends. Reconnecting starts a fresh protocol session.

The relay connects to loopback. Use `--port` before the subcommand to change the
port. Start with `simmis_rooms`. Pass the returned room ID as `room`, Memory ID
as `memory`, and `generation` to `simmis_files`. Specify a text `path` or list
a `folder` (default `/`). Continue with `after-path` set to `next` and the returned
`revision`. A changed head requires a new listing. Clients get no other tools.
Access expires after at most eight hours and stops on restart or revocation.
Listing shows request counts and last use. Delete obsolete credential files.

By default, the signed-in account can grant access. The SHARE prompt in
the CLI alone cannot distinguish a person from account automation. Keep
account files and full-account sessions away from the client.

## Pair a local reviewer

On a personal Linux desktop you can require a second terminal for every
new limited MCP grant. Pair only the Simmis person who controls the Linux
account running the host. **Any process running as that OS user can answer.**
Keep agents and automation under a separate OS identity with no access to
the host account, its terminal, settings or socket. Use a private terminal
without recording. Anyone with a full-account credential still has the
ordinary rights of that account.

Find **Settings → Person ID**. Create a directory under your private runtime
directory and set the following on the desktop host before starting it.
Replace the example ID with your own. Check that the launcher passes the
setting through on every start. Omitting it restores account-only issuance.

```sh
mkdir -m 700 "${XDG_RUNTIME_DIR:?}/simmis-review"
export SIMMIS_REVIEW_SOCKET="{\"1a27c604-4b33-42aa-b4cc-3730e9a0d5fb\" \"$XDG_RUNTIME_DIR/simmis-review/review.sock\"}"
```

In a separate terminal on the same machine, run this once per decision.

```sh
python3 scripts/review.py "$XDG_RUNTIME_DIR/simmis-review/review.sock"
```

When it says it is ready, run `room-mcp.py grant` as above. Verify the room,
Memory, IDs, duration and provider exposure. The requester chooses the label.
Type the reference from **your own grant command** into the reviewer. Never
take a reference from the label, chat or a message. Press Enter to decline.
Check the result in the initiating terminal. Listing and revoking work without a reviewer.

The reviewer waits two minutes for a request. Each decision has its own
two-minute deadline. A missing reviewer, refusal, stale session or changed
permissions prevent issuance. The same pairing can [rehearse a private mail
preview](mail.md#preview-mail-for-a-room).

## Full account access

With the desktop host running, configure a stdio client to execute
`python3` with the absolute path to [desktop-mcp.py](../scripts/desktop-mcp.py).
Use the same state directory and port as the launcher. The client gets the rights
of the account in `account.edn`, or of the EDN file with `:email` and
`:password` you pass as `--account`. There is no separate delegated agent
identity. A program with local access to such a file can use that account.

Discover tools with `tools/list` and accessible rooms with `simmis_rooms`.
The directory lists authorized paths and their generations. For a linked
read, pass `room`, `memory` and `generation` to `simmis_files`.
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
room, so look up their receipts by `command` alone.

To suggest a change to a note, use `simmis_propose-file`. If an acknowledgement
is lost, reuse the exact request including the room and the `command` UUID. Use a
new UUID for a new intent. See [file proposals](proposals.md).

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
| `simmis_save-draft` | Save an edited text file in a [draft](proposals.md#drafts): UUID command, `memory`, `path`, the whole `text` and as `basis` the revision that you edited, with `room` and `generation` for an attachment. Pass the id of a draft as `proposal` to add to it. |
| `proposal` in commands for files | The id of a draft or an open proposal. `simmis_files` then reads the Memory as it would be with it. `simmis_save-file`, `simmis_save-entity`, `simmis_extend-crm`, `simmis_install-crm`, `simmis_edit-block` and `simmis_arrange-files` change it there, or begin a draft with `new`. As `basis` pass the `revision` that you read with the same `proposal`. `conflicts` in the reply of `simmis_files` names what the Memory changed too. `simmis_arrange-files` with the `kind` `keep` settles that as the proposal has it. |
| `simmis_read-proposal`, `simmis_decide-proposal` | A [proposal](proposals.md), by `memory` and `id` from `proposals` in `simmis_rooms`. Reading one gives its versions, commits and changed files, and with `path` and `side` (`before` or `after`) the bytes of a file, and with `effects` what it changes by name and what else uses that. `checks` are the programs that ran on exactly this version. Pass the `tip` you reviewed and a `decision`: `accepted`, `rejected` or `withdrawn`, for a draft `proposed`, with an optional `title`, or `discarded`. |
| `simmis_add-person`, `simmis_invite`, `simmis_set-role`, `simmis_set-status` | For admins. The first two return a one-time `invitation`. Open `/#join=` followed by it to choose a password. A retry does not return it again. |
| `simmis_allow-programs`, `simmis_set-programs`, `simmis_set-network` | Let agents [run Python or Node.js](room-agents.md#let-agents-run-python-or-nodejs). First an admin with `enabled`, then the owner of a room with `programs`, a list of `python` and `node`. With `simmis_set-network` the owner chooses [what they reach](room-agents.md#choose-what-programs-reach): `reach` is `off`, `packages`, `sites` with a list of `sites`, or `any`, which an admin allows with `any_site`. |
| `simmis_ask-erasure` | Ask an admin to [erase a large file for good](memory.md#erase-a-large-file-for-good): UUID command, `memory`, `generation`, `path` and `revision`, with `room` for an attachment. An admin decides in the browser only. |
| `simmis_set-room-memory` | For admins. How much of the server's memory [the code of agents](desktop.md#limit-the-server-memory-of-a-room) may keep, in `megabytes`: in one `room`, or without it in every room. Omit `megabytes` to follow the others, or the default. `of` is `code`, or `programs` for those that keep running. |
| `simmis_files` | Memory ID and generation. Include room for an attachment. Omit room for direct ownership. Optional path and revision select one file. Use `focused` with a path to receive only linked file metadata alongside the document, backlinks and history. Use `folder` (root `/`) or `search` for metadata and pass `next` as `after-path` to continue. Reuse `if-head` only for an identical request. |
| `simmis_code` | Memory ID and generation, with the room for an attachment, a `name` and a `question`: `definitions`, `uses`, `impact` or `history`. See [what uses this?](code.md). |
| `simmis_save-file` | Same scope, UUID command, path, text and observed revision as basis. Empty stores use `"empty"`. Reuse the entire command for retry. Direct changes require Write on this exact path. |
| `simmis_file-receipt` | Check your command in the authorized Memory without writing. |
| `simmis_issues` | The [issues](desktop.md#issues) of every room you can read, with `who` can be asked in each, and the last closed ones. Each has a `version` and what you `can` do. |
| `simmis_raise-issue`, `simmis_change-issue`, `simmis_settle-issue` | Room, UUID command and a title, or an `issue` with its version as `basis`. `owner` and `helpers` are ids from `who`. An empty `owner` or `due` removes it. Settle with `solved`, then `agreed` or `reopened` by whoever raised it. |
| `simmis_screen-pictures`, `simmis_clear-screen` | The pictures of a [screen you shared](desktop.md#share-your-screen), by room and `share`: their times, or with `at` one of them as base64. Clearing deletes them and the recorded speech, once the share has ended. |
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
