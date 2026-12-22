# Simmis

Simmis is a collaborative desktop where people and agents share conversations, files and running programs. A team can turn a discussion into a wiki page, test a change to a workflow, and review what an agent did before adopting its work.

Imagine a shop deciding how much stock to order. The team keeps supplier notes and sales records in a shared **Memory**. An agent can write a demand model on a branch, run it against a fixed revision of those records and submit the code for review. The team can compare the estimates, ask for a revision or reject the approach. The experiment and its evidence remain available either way. [Juniper House](doc/shop-experiment.md) explores this workflow with a fictional business.

**Local evaluation only.** Use fictional data and a fresh profile. This release candidate replaces the [archived alpha](https://github.com/replikativ/simmis/tree/archive/alpha). It does not migrate alpha data or configuration.

## Start locally

Use Linux, JDK 22, Clojure CLI, Node 22 or newer, npm, Git, OpenSSL and `flock`. From the repository root, run

```sh
npm ci --prefix desktop
./scripts/desktop.sh
```

The first build and JVM startup can take several minutes. The launcher prints the path to the generated reviewer login. Open [Simmis](http://127.0.0.1:47295/) when the server reports that it is ready. Stop it with Ctrl-C.

- **Restart** with `./scripts/desktop.sh --built` to reuse the compiled browser bundle. Omit `--built` after changing the frontend.
- **Keep or isolate your work.** The default profile is `~/.local/state/simmis/team-desktop`. Set `XDG_STATE_HOME` to choose another state directory. Only one host can open each profile at a time.
- **Change ports** with `SIMMIS_DESKTOP_PORT`. Set it to `0` to pick a free port and use the URL the server prints. Keep the host on loopback.

## Try it without a model account

### Review a change together

1. Sign in as the reviewer. Open **Team room** and use the document icon to open its Memory.
2. In a separate browser profile or private window, sign in with the credentials in `colleague.edn`, beside `account.edn`.
3. As the colleague, open **Team room · Memory**, scroll below the file browser to **Consultation checklist**, enter a change under **Write a revision…** and choose **Propose revision**.
4. Return to the reviewer’s Memory and choose **Approve proposal**. Watch the colleague’s view update. The two users share the document but have different rights to change it.

For a file review, use **Propose edit** in the file’s actions menu. Open **Proposals** to compare revisions and follow the discussion back to its room.

### Inspect an agent Run

As the reviewer, open **My assistants**. In **Room settings**, set **Room model** to **Local rehearsal**. Return to the conversation and send `@var summarize the meeting`. Open **Room context → Activity → Runs** to inspect the Run and its budget.

Rehearsal returns a scripted response and costs nothing. It lets you exercise dispatch and inspect the result without sending a prompt outside the machine. [Live model routes](doc/room-agents.md) require separate configuration. A provider may receive older room messages, internal Run traces and content from authorized Memories.

The standard desktop opens **Inbox**. The [optional business examples](http://127.0.0.1:47295/?examples=1&workspace=intake) add synthetic immigration intake and marketing campaign comparisons. The URL changes which views are visible. The host still checks permissions for each operation.

## How the pieces fit

- **Rooms** bring together people, agents and programs. A room starts with its own Memory and can attach others. A subroom has its own membership and budget. Nesting it in the sidebar does not grant access.
- **Memories** hold versioned files. Markdown pages can carry typed properties, links and executable Clojure cells. [Geschichte](https://github.com/replikativ/geschichte) manages file history on [Datahike](https://github.com/replikativ/datahike), so programs can also query [records and relations](doc/memory-properties.md) at a fixed revision.
- **Agents and Runs** have different lifetimes. An agent can keep files and a REPL across requests. A Run is one bounded execution in a fork of that workspace. [Dvergr](https://github.com/replikativ/dvergr) manages execution, tools and funding. A successful Run advances the agent’s workspace. Publishing changes to shared Memory requires [review](doc/proposal-lifecycle.md).
- **Room programs** can wait for messages or scheduled work across many Runs. They use [Spindel](https://github.com/replikativ/spindel) tasks and ask the host to perform effects. The host supplies permissions, budgets and handlers. That separation lets a test substitute recorded or simulated results for live calls.
- **Timelines** let you inspect earlier messages, revisions and decisions. **Simulations** let you explore alternatives. [Foerster](https://github.com/replikativ/foerster) supports probabilistic experiments. Selecting a candidate in a simulation gives it no authority to change the live room.

## Program Simmis

The browser and the local Model Context Protocol (MCP) client use the same [server operations](runtime/resident/is/simm/desktop/operations.clj). You can work through either interface or run a room program independently.

**From an MCP client**, configure a stdio server with `python3` and the absolute path to [scripts/desktop-mcp.py](scripts/desktop-mcp.py). Use the running host’s state directory and port. The bridge signs in as the colleague by default. Start with `simmis_rooms`, then call `simmis_workspace` with `{"room":"team"}`. See the [MCP walkthrough](doc/desktop-port.md#local-mcp) for commands, permissions and retry behavior.

**From Clojure**, read the [team program](runtime/resident/is/simm/rooms/team.clj). Its loop waits for an assignment, exposes a checkpoint, requests an effect and commits the new state. The [REPL example](doc/desktop-port.md#run-a-room-program-at-the-repl) runs it with local handlers, without a browser or provider.

## Further reading

- [Desktop walkthrough](doc/desktop-port.md) and [agent workspaces](doc/agent-sandbox-map.md)
- [Wiki maintenance](doc/wiki-graph.md), [workflow evaluations](doc/workflow-evaluation.md) and [temporal navigation](doc/temporal-navigation.md)
- [System specification](doc/simmis-spec.md), [room programming](doc/room-programs.md) and [component map](doc/simmis-map.md)
- [Roadmap](doc/roadmap.md), [alpha comparison](doc/desktop-migration.md) and [contributing](CONTRIBUTING.md)

[MIT license](LICENSE.md)
