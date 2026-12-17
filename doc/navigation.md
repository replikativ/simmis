# Navigation and provenance

[Linking and Obsidian compatibility](linking.md) · Design for milestone I of the [desktop agenda](desktop-agenda.md). See
[S1–S4](simmis-spec.md) and [Memory identity](memory-identity.md).

## What the user navigates

* **Perspectives** answer questions across the organization. Inbox, Intake,
  History, Campaigns and Research are current examples. A perspective can
  filter by room or matter. A business object can occur in several views
  without copying its state.
* **Rooms** lead to conversations and work. Use this name for what the
  desktop currently labels Teams. A team is a set of people and agents
  and can use several rooms. Keep the room tree even when team management
  is absent. A grouping parent grants neither access, execution nor funds.
  Show active work, participants, programs, attached Memories and controls
  in room context. Open a thread, message or Run as a specific destination.
* **Memories** lead to durable knowledge. Each new room gets its own native
  Memory. Also permit independently owned Memories. Each Memory appears once
  with its authorized access paths, lazy folders, files and saved views.
  Grouping under another Memory is independent of folders within its Git tree.
  A mount connects a room to a Memory branch. It has a ceiling and a generation.
  A room can use many mounts and a Memory can have many rooms. The default
  mount can differ from the native one and may be unset. Opening an explicit
  path must never follow a later default.
* **Context** explains the focused item. Navigate from a paragraph to the
  message citing it, the execution that produced it, and the revision read by
  that execution. Show evidence only where the viewer can inspect it. A
  manually pasted link is a citation, never proof of authorship. Keep the
  personal REPL here. Preserve the choice of bottom or side docking.
* **Tabs and columns** are personal presentation state. Separate a stable
  resource address, its authorized access path, an optional historical cut
  and focus anchor, and the pane instance holding scroll and draft state.
  Two panes may share a destination and have independent drafts. Back should
  restore the originating pane. A link carries no token, grant or database handle.

## Milestone I checkpoint

The desktop routes a block by UUID and a hint path in the selected Memory.
An optional Geschichte revision pins both source and graph. The two read
operations also accept a Datahike commit or as-of time, resolved to that
revision. See [the selectors and Datalog examples](linking.md#reopen-the-evidence-at-a-publication).

Messages open around an admitted public cursor, threads open by root, and
private evaluations open by command ID for the current actor. A saved
evaluation records the source Memory, grant generation, path, revision and
unit it actually ran. Reopening this source requires a matching route.
The desktop does not infer authorship from links, maintain a reverse index
of room activity across stores, or reconstruct historical permissions.

Keep follow-up work separate. Check a real shared vault with an Obsidian
client, add reviewed Git import and external renames, and measure cold
directory and history access. The synthetic [index check](linking.md#index-size-check)
covers lookup only. Carry these cases into the model-backed room and
workflow exercises before changing the default branch.

## Where the data lives today

| Question | Current authority and lookup |
|---|---|
| What can I open? | Host admission, membership and directory. The studio host reconstructs its catalog by folding Datahike journal rows (`:desk/workflow`, `:desk/slot`, EDN `:desk/event`). `directory/describe` projects visible rooms and owned resources. `memory/paths` intersects grants and mount ceilings. |
| Where is the conversation? | Room-local Dvergr Datahike database. Resolve `:room/slug`, then `:message/chat`, `:message/id`, `:message/to` and `:message/thread-root-id`. Fetch bounded public windows around an admitted UUID. |
| What did that file mean at the time? | Separate Geschichte/Datahike store per Memory. The Git commit selects the tree and `:kg/cut` selects the matching index. `:kg/id`, `:kg/parent`, `:kg/file`, `:kg/destination` and `:kg/source` are UUID or string values, not native entity refs. Managed business rows have their own trusted schema. |
| What ran? | Private notebook receipts are scoped by actor and room. Workflow Runs, funding and review evidence have their own owners. A shared activity summary does not authorize a private receipt. |
| Where did I leave off? | Actor-scoped desktop layout and live pane state. Pins and URLs are preferences that must be revalidated. |

The old alpha created a project for both Add Team and Add Memory. The new
host separates these commands. Preserve the old convenience of a preselected
parent and opening a new resource in the active column.

## What Datahike could project

Run the [executable probe](../runtime/examples/is/simm/desktop/navigation_probe.clj)
from `runtime` with `clojure -M:examples -m is.simm.desktop.navigation-probe`.
It uses real directory changes, admission and a disposable schema. Each
immutable input database represents **one organization, viewer and policy
snapshot**. Production does not yet persist these attributes. Keep the journal
as the sole writer. If needed, materialize a rebuildable index at a recorded
journal position. Do not store all viewers' effective rights on a shared mount.
A native Datahike ref belongs to one db. Use scoped public IDs between stores.

```clojure
;; All paths to a Memory, one row for each allowed operation.
(d/q '[:find ?room ?generation ?right
       :in $ ?memory
       :where [?m :memory/id ?memory]
              [?a :mount/memory ?m] [?a :mount/room ?r]
              [?r :room/id ?room] [?a :mount/generation ?generation]
              [?a :mount/right ?right]]
     admitted-directory "team")

;; Actual Memory index. Source UUID and offsets locate each matching occurrence.
(d/q '[:find ?path ?source ?from
       :in $ ?block
       :where [?e :kg/destination ?block] [?e :kg/file ?path]
              [?e :kg/source ?source] [?e :kg/from ?from]]
     memory-at-cut block-uuid)
```

The fixture makes Intake a child of Team. Its own Memory survives choosing
Team's Memory as the default. Team retains read, propose and decide through
generation 1. Intake has only read through generation 4. A colleague with
Team access sees neither the Intake child nor its route. Detaching and
reattaching yields generation 5, clears default status and refuses a
generation 4 command. The projected rights refer to Memory operations,
not blanket permission for every command.

## Integration rules

Use small authorized projections for the rail. Open a file or a bounded
message window on demand. Resolve anchors first at the selected cut. If the
target no longer exists or access was withdrawn, show an unavailable state.
Do not retry through another grant. Reverse indexes may contain candidate
IDs only. Resolve both endpoints before exposing labels, counts or snippets.
Recheck current permissions even for a historical read. Preserve separate
basis values per store. There is no global transaction timestamp.

Before landing, exercise I (navigation and provenance), II (model-backed room
work, intervention and accounting) and III (inspect, install, fund, run,
recover and review a workflow) on the same fictional case through UI and MCP.
Preserve the then-current main tip on an archive branch. Check for changes
since the reviewed base. The observed main tree at 522c1faf equals the
collaborative checkpoint at 1431c5a8, although their histories differ.
Replay the later changes onto that verified base for a normal reviewed PR.
Archiving a branch alone does not remove the old application files from main.
Inventory entrypoints and dependencies before retiring them.
