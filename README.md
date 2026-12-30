# Simmis

Simmis is a collaborative desktop where people and agents share conversations, files and running programs. A team can turn a discussion into a wiki page, test a change to a workflow, and review what an agent did before accepting its work.

Imagine a shop deciding how much stock to order. The team keeps supplier notes and sales records in a shared **Memory**. An agent can write a demand model on a branch, run it against a fixed revision of those records and submit the code for review. The team can compare the estimates, ask for a revision or reject the approach. The experiment and its evidence remain available either way. [Juniper House](doc/experiments.md) explores this workflow with a fictional business.

**Local evaluation only.** Use fictional data and a fresh profile. Existing alpha profiles are unsupported.

## Start with Docker

On Linux, with Docker Compose:

```sh
docker compose up -d
docker compose exec simmis cat /data/simmis/desktop/account.edn
```

The second command shows the generated admin account. Open [Simmis](http://127.0.0.1:47295/) when it is ready, in less than a minute, and sign in with it. Agents can run Python and Node.js in sandboxes there. [Run Simmis in a container](doc/deploy.md) has the settings, how to **develop with a Clojure REPL in the running server**, and how to put it on a server with https.

## Start locally

Without a container, agents run no Python or Node.js. Use Linux, JDK 25 (as in the container), Clojure CLI, Node 22 or newer, npm, Git, OpenSSL and `flock`. From the repository root, run

```sh
npm ci --prefix desktop
./scripts/desktop.sh
```

The first build and JVM startup can take several minutes. The launcher prints the path to the generated admin account. Open [Simmis](http://127.0.0.1:47295/) when the server reports that it is ready. Stop it with Ctrl-C.

- **Restart** with `./scripts/desktop.sh --built` to reuse the compiled browser bundle. Omit `--built` after changing the frontend.
- **Keep or isolate your work.** The default profile is `~/.local/state/simmis/desktop`. Set `XDG_STATE_HOME` to choose another state directory. Only one host can open each profile at a time.
- **Change ports** with `SIMMIS_DESKTOP_PORT`. Set it to `0` to pick a free port and use the URL the server prints. Keep the host on loopback.

## Try it without a model account

To start with fictional data, [install a sample room](examples/) through MCP.

### Review a change together

1. Sign in with the account in `account.edn`. You are the first admin. Choose **+ Add room** and create one, such as *Orders*.
2. Open **People** at the bottom of the sidebar and create an account for a colleague. Open the invitation link in a private window and choose a password.
3. In the room, open **Room settings** and add your colleague. As the colleague, open the room's Memory and a note such as `AGENTS.md`. Change the text, choose **Save in a draft**, then **Compare or propose** in the band above the page, and **Propose**.
4. In your own window, open **Proposals**, compare the versions and choose **Accept**. Watch the colleague’s note update. Everyone in the room can propose, but only its owner decides what is accepted.

The proposal links back to the room, where you can discuss it before deciding.

### Inspect an agent Run

Open **My assistants**, a private room everyone has. In **Room settings**, set **Room model** to **Local rehearsal**. Return to the conversation and send `@var summarize the meeting`. Open **Room context → Activity → Runs** to inspect the Run and its budget.

Rehearsal returns a scripted response and costs nothing. It lets you exercise dispatch and inspect the result without sending a prompt outside the machine. [Live model routes](doc/room-agents.md) require separate configuration. A provider may receive older room messages, internal Run traces and content from authorized Memories.

## Use the runtime from Clojure

A local project can depend on the runtime directly. Point `:local/root` at
the runtime directory in a checkout and keep the sibling `starter/` project
available. The runtime has no dependency on the desktop client or examples.

```clojure
{:deps {is.simm/runtime {:local/root "../simmis/runtime"}}}
```

For a Git dependency use the repository URL, a pinned commit SHA and
`:deps/root "runtime"`. See [room programs](doc/room-programs.md) for a
REPL walkthrough.

## How the pieces fit

- **Rooms** bring together people, agents and programs. A room starts with its own Memory and can attach others. A subroom has its own membership. Nesting it in the sidebar does not grant access.
- **Memories** hold versioned files. Markdown pages can carry typed properties, links and executable Clojure cells. [Geschichte](https://github.com/replikativ/geschichte) manages file history on [Datahike](https://github.com/replikativ/datahike), so programs can also query [records and relations](doc/memory.md) at a fixed revision. Operators can enable [reviewed Git pulls and pushes](doc/memory.md#git-synchronization) per Memory.
- **Agents and Runs** have different lifetimes. An agent can keep files and a REPL across requests. A Run is one bounded execution in a fork of that workspace. [Dvergr](https://github.com/replikativ/dvergr) manages execution, tools and funding. A successful Run advances the agent’s workspace. Publishing changes to shared Memory requires [review](doc/proposals.md).
- **Room programs** can wait for messages or scheduled work across many Runs. They use [Spindel](https://github.com/replikativ/spindel) tasks and ask the host to perform effects. The host supplies permissions, budgets and handlers. That separation lets a test substitute recorded or simulated results for live calls.
- **Timelines** let you inspect earlier messages, revisions and decisions.

### What a new room contains

The first commit in a new room’s Memory includes an offline copy of selected files from [dvergr-sandbox](https://github.com/replikativ/dvergr-sandbox). Open `AGENTS.md` to read the agent instructions or `user.clj` to inspect the supplied Clojure helpers. Opening a room does not execute these files. Each room can change its copy independently through the usual review process.

## Program Simmis

The browser and the local Model Context Protocol (MCP) client use the same [server operations](runtime/resident/is/simm/desktop/operations.clj). You can work through either interface or run a room program independently.

**From an MCP client**, use the [read-only relay for one Memory](doc/mcp.md#read-one-memory). For full account access, configure a stdio server with `python3` and the absolute path to [scripts/desktop-mcp.py](scripts/desktop-mcp.py). Use the running host’s state directory and port. The bridge signs in with `account.edn`, or with the file you pass as `--account`. Start with `simmis_rooms`, then call `simmis_workspace` with the `id` of a room it lists. See the [MCP walkthrough](doc/mcp.md) for commands, permissions and retry behavior.

**From Clojure**, read the [team program](runtime/resident/is/simm/rooms/team.clj). Its loop waits for an assignment, exposes a checkpoint, requests an effect and commits the new state. The [REPL example](doc/room-programs.md#run-a-room-program-at-the-repl) runs it with local handlers, without a browser or provider.

## Further reading

[User and developer guides](doc/README.md) · [Specification](doc/spec.md) · [Building and testing](CONTRIBUTING.md) · [Apache License 2.0](LICENSE) · [Bundled material and licenses](LICENSES/README.md)
