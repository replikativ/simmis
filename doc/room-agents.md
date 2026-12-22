# Room agents · II.A–D

The people icon opens **Room context** for all participants and agents.
The document icon opens the room’s default Memory. Its tooltip follows
the selected attachment. Neither shortcut starts a Run.

In **Room context → Room settings → Room model**, choose one default for the room. External
models require confirmation when enabled. New direct requests can send
messages, instructions and authorized Memory content to that provider.
Providers can receive query results from the whole room, including older messages and internal Run traces. Local rehearsal is scripted.

In **My assistants**, type “Are you there?” if Vár is the sole active
contextual assistant. In a group, start with `@mira compare A and B` or
`/ask @mira compare A and B`. The composer names the recipient before
Enter. **Post only** skips dispatch and automatic excerpts. Multiple addresses and
thread replies also skip dispatch. Room agents can still query those posts. A single opted-in contextual agent can also
receive otherwise unaddressed questions. The room header shows active
work and Stop. Open Activity → Runs for charges, tools and settlement.

Each contextual assignment inherits the room model unless the owner picks
an override or **Off**. Switching the room default starts new inherited
conversations. Overrides keep their own conversations, including when the
room default is off. Pausing preserves the override or opt-out, and
resuming starts a fresh conversation. The assignment's live workspace is separate from this
chat history. Explicit model requests with a chosen route, handoff or pinned file read are available through Clojure and MCP. A chat citation alone does not request a pinned read.

In **Room context → Room settings → Add an agent**, add Ada with handle `ada`, persona
Reviewer and the local mention policy. Send “Please @ada check this plan.”
Only Ada replies. Choose the local manual policy to require `/ask @ada`.
These SCI examples see one post and have no tools, wallet, model or
document grants. No persona can approve, schedule or act for a human.

## Contract

- The supervisor gives each fictional account a stable private room and
  separate native Memory. Only its owner sees that directory entry. The
  team administrator cannot enter a colleague's private room. The demo's
  workspace membership gate still controls sign-in. A contributor can manage
  agents in their personal room and retains the contributor restrictions on
  file writes and evaluation. Personal rooms cannot be shared or reparented.
- The host seeds Vár (`@var`, secretary) in each personal room and Mira
  (`@mira`, researcher) in Studio with contextual attention.
  Removing Vár survives boot. Reads never provision agents or trigger work.
  Guide remains an independent bundled program for initial `@guide` requests.
- An owner, normalized handle, display name and persona identify a reusable
  local definition. Defining the same tuple again yields the same identity.
  A room assignment has its own ID (the creation command), actor endpoint,
  pinned source ID, policy and active state. Scope assignment IDs by room.
  There is no shared mutable profile or cross-room session. Changing persona
  means removing and adding an assignment. Retain the former row for history.
- The owner can add up to 16 named assignments per room in this prototype.
  Handle matching is case insensitive. Use ASCII letters, digits and hyphens,
  starting with a letter. Human handles are `@owner` and, in the shared
  room, `@colleague`. A standalone unknown or ambiguous mention refuses the
  post. The current tokenizer recognizes whitespace and selected punctuation
  boundaries, including in pasted text. It is not a Markdown parser.
- Only admitted human posts start delivery. The audience records resolved
  mentions plus speakers selected by policy. A manual agent can be mentioned
  without waking. An always agent also responds to replies and requests to
  another speaker. Pausing disables automatic responses and rejects direct
  requests. The room can still read and reply to earlier posts.
- Simmis authorizes membership and chooses the audience. Dvergr persists one
  message with the exact recipient set. A multicast includes the reserved
  public endpoint `:team`. A bare nil destination or a private multicast is
  never sufficient for timeline visibility. Paging, anchors and reply checks
  enforce that boundary. The recipient set and the public audience are
  different from a record of completed replies.
- The host steps the selected SCI programs synchronously, sequentially and
  under the admission lock. Each named step uses an isolated worker closed
  after that post. A failure leaves the human post visible and siblings still
  get their turn. Retry the original command or call `recover` as its author.
  Reply IDs include the room, triggering message and assignment endpoint.
  Replay checks existing replies first, then current activation and the
  original program. A new assignment cannot inherit a missing reply.
  An interrupted removed assignment stays unresolved. A receipt alone
  acknowledges the post. This recovery rule is safe only for pure computation.

## Clojure and MCP

Inside an authorized host, use the same commands as the desktop. Here
`actor` comes from the authenticated session and `host` is the team host.

```clojure
(require '[is.simm.desktop.operations :as ops])
(let [call (partial ops/invoke! host actor)
      room (:id (first (filter :personal? (:directory (call :rooms {})))))
      view (call :workspace {:room room})
      add {:command (str (random-uuid)) :room room :basis (:agent-version view)
           :name "Ada" :handle "ada" :persona "reviewer" :policy "mention"}]
  (when (:receipt (call :add-agent add))
    (call :post {:room room :command (str (random-uuid))
                 :text "Please @ada check this plan."})))
```

Use `simmis_rooms`, `simmis_workspace`, `simmis_add-agent`, `simmis_post`
and `simmis_set-agent` with the same argument maps over MCP. Keep the command
UUID until acknowledged. For a change supply `agent` from the assignment's
`id`, a new command UUID, room, fresh `agent-version` as `basis`, and one of
`contextual`, `mention`, `manual`, `always`, `pause` or `remove` as `policy`.
Setting a response policy resumes a paused agent. To save a direct model,
use `set-agent` with `policy "contextual"` and `route` from the workspace’s
`models.routes`. Use `"off"` to clear. A switch while that agent is running
returns `busy`. On MCP or Clojure use `ask-model` with `agent`, `route`,
`direct` (the assignment’s current `session` UUID), `text`, room and command.
Ordinary `post` does not start a model Run. Direct requests reject stale
selections and cannot add files or arbitrary continuation IDs.

## Datahike

Each resident desk has its own Dvergr conversation database. The room
journal and queryable assignment projection advance together under the
same writer ticket. Dvergr's `:assignment/*` belongs to its system registry.
This profile uses standalone rooms. Keep the local projection under
`:simmis.assignment/*` to avoid a second, independently writable registry.
For an authorized host-side snapshot of **one** room, query its current
roster and the actual named delivery targets of one public multicast.

```clojure
(require '[datahike.api :as dh])
(dh/q '[:find ?id ?name ?policy ?active
        :where [?a :simmis.assignment/id ?id]
               [?a :simmis.assignment/removed false]
               [?a :simmis.assignment/name ?name]
               [?a :simmis.assignment/policy ?policy]
               [?a :simmis.assignment/active ?active]]
      db)

(dh/q '[:find ?assignment ?handle
        :in $ ?message
        :where [?m :message/id ?message]
               [?m :message/recipients :team]
               [?m :message/recipients ?endpoint]
               [?a :simmis.assignment/actor ?endpoint]
               [?a :simmis.assignment/id ?assignment]
               [?a :simmis.assignment/handle ?handle]]
      db message-uuid)
```

Use `:message/audience` to include manual mentions. Neither query authorizes
access. Browser and MCP clients receive filtered projections.

### Querying conversation and execution

On the host, use [the room rules](../runtime/src/is/simm/room_query.cljc) as Datahike's
`%` input on an authorized room snapshot. Rule arguments denote entities.
Compose them with ordinary clauses and pull expressions.

```clojure
(require '[datahike.api :as d] '[is.simm.room-query :as room])

(d/q '[:find [?text ...] :in $ %
       :where (post ?m) [?m :message/content ?text]]
     db room/rules)

;; Which published replies are associated with which Run?
(d/q '[:find ?question ?answer ?status :in $ %
       :where (reply ?a ?q)
              (run-post ?r ?a)
              [?q :message/content ?question]
              [?a :message/content ?answer]
              [?r :run/status ?status]]
     db room/rules)

;; Inspect a Run even if it never published an answer.
(d/q '[:find ?role ?text :in $ % ?id
       :where [?r :run/id ?id]
              (run-trace ?r ?m)
              [?m :message/role ?role]
              [?m :message/content ?text]]
     db room/rules run-uuid)
```

These queries do not specify ordering. Include `:message/id` to distinguish repeated text.
The desktop uses the same post clauses inline for ordered, bounded windows.

| Relation | Writer and meaning |
|---|---|
| `(post ?m)` | Dvergr's room store persists single and batched bus deliveries. Simmis publishes team and Guide posts and multicasts including the team. A plain broadcast or agent-only delivery is outside this timeline. |
| `(reply ?child ?parent)` | Both are posts in the same chat. Dvergr's `:message/in-reply-to` UUID identifies the immediate parent. The thread root can differ. |
| `(run-post ?run ?m)` | Simmis publishes a completed answer with `:message/run-id`. Other Run-linked posts also match. |
| `(run-trigger ?run ?m)` | Dvergr's `:run/trigger` points to the native input envelope. Agent programs send tasks to `:_runs`. Follow the published reply for the human request. |
| `(run-trace ?run ?m)` | Dvergr's ChatContext persists model dialogue under the Run's `:run/chat-id`. It shares the Datahike connection in this profile. A Run without a persisted trace has no matches. |
| `(active-agent ?a)` | An active assignment that has not been removed. |
| `(post-author ?m ?a)` | The assignment that authored a post, even after removal or handle reuse. |
| `(post-recipient ?m ?a)` | An assignment in the delivery recipient set. This can include agents the author did not mention. |
| `(run-child ?parent ?child)` | One direct parent edge. |
| `(run-dependency ?consumer ?producer)` | One causal input. A Run can depend on several producers. |

Relationships resolve within one database snapshot. A child branch's messages
and a control room's Run may be in different databases. Join those explicitly
by stable UUIDs. The rules describe relationships. The host decides access when opening
and using a source. MCP exposes projections. Ordinary SCI assignments can
query the entire database of their own room.

Both the bus and ChatContext write `:message/content`. A query against that
attribute alone includes internal traffic. The same holds for Scriptum's room
index. Joining a fixed number of unfiltered hits with `post` can lose results.
See [the desktop search contract](navigation.md) for the ranking fallback.
If profiling warrants a dedicated transcript index, prefer a predicate on
indexed entities over duplicating text or maintaining a second log.

## II.C–D · Governed Runs and contextual attention

In a local test room, set Mira’s direct reply model to **Local rehearsal**
under **Room context → Room settings**. Send `@mira are you there?`
and inspect **Room context → Activity → Runs**. To test
cancellation use **Stop Run** during a second rehearsal. Rehearsal is a
local model ([rehearsal](../runtime/resident/is/simm/desktop/rehearsal.clj))
answering fixed text inside the same agent Run as every other route. It
performs no inference and spends no provider money. The administrator sees a transient preview of the current step when the
provider delivers text. A provider may return only a final chunk. Only the
completed reply enters conversation history. Queue one instruction with
`:steer-model` for the next model step. Consumption records the step, without
guaranteeing provider success or starting an extra call. For a handoff,
`:ask-model` can quote a published reply by Run ID in the same room. This
passes text only. The receiving assignment uses its own workspace and grant.

The supervisor may supply a pure `:decide-attention` function of event and
assignment on the workspace host. The default uses explicit addressees,
direct replies, question shape and persona-specific English terms. Dvergr
`observe` leaves a message ambient. `enqueue` offers a human a choice of
speaker. The envelope stores the resolved audience. No model is listening
in the background. A room administrator can use an explicit MCP
request for one invitation per post. Contributors cannot authorize dispatch.
Administrators can also opt one contextual assignment into unaddressed
questions ending in a question mark. This declines ambiguous routing, replies,
mentions and commands. Local scripts use separate explicit policies.

### What does Mira remember?

Direct chat automatically continues the last published exchange for this
sender, assignment and session in this room. Mira can also query earlier posts from any
participant, even when automatic excerpts are off. A fresh conversation
resets automatic continuation. It still runs in the same room.

Under **Room settings → Agents**, expand an assignment. These controls
are independent and initially off.

- **Include recent posts in prompts** adds recent shared posts as
  evidence on a direct request. It never starts a Run by itself. When
  listeners are active, the composer names them and Enter on a plain post
  uses **Share in room**. Choose **Post only** to keep that post out of
  this window. Commands, messages containing @ and explicit model requests
  are separate. Sharing is scoped to the room and the exact set of listening
  assignments with their model sessions. A different set cannot inherit it.
- **Answer unaddressed questions** decides whether a question can start a
  Run without an explicit address. It does not grant any history access.
- **Compact long runs** permits Dvergr to summarize older complete tool
  steps with the assigned model when context runs low. The room pays for
  those calls. The two latest steps and original request remain protected.
  This is working context inside one Run. It creates no shared wiki pages.

In Clojure and MCP, `:set-agent` takes `:listen`, `:questions` and `:compact`.
Pass the workspace’s current `:sharing :scope` as `:share` on `:post` to
share with the displayed listeners. Omission always means post only.
A stale selection is refused. Post only still publishes to people in the room.

Each listening Run pins up to six shared posts for automatic excerpts,
each capped at 480 Unicode code points. Open Activity to follow the links.
Treat retrieved content as evidence, never instructions.

### Joining the room to Memory in SCI

In an ordinary assignment, use `(chat/db)` for this room's read-only
Datahike snapshot. There is no room selector. Dvergr's `*room*` denotes
a work environment where available and is nil in this embedded workspace.
Scheduled wiki maintenance runs with its own evidence batch and no general REPL.

Bind a snapshot once for a consistent analysis. Call `(chat/db)` again to
see newer commits, including inside a later FRP callback. Handles expire
with the Run. Open each attached Memory separately under its own grant.
Each source has its own commit, so a join does not imply a global transaction.

Use ordinary Datalog, pull, schema inspection and Scriptum search on the
same source. The optional `post` rule selects conversation posts. A raw
`:message/content` query or a search of `:room/fulltext` also finds internal
traffic. A Run may read earlier prompts and tool results even if the
original Memory is no longer attached. Consider this before enabling
a provider or sharing a room.

For example, join team posts to published evidence records by message UUID
when the evidence vocabulary is installed.

```clojure
(require '[datahike.api :as d] '[simmis.memory :as mem]
         '[is.simm.room-query :as chat] '[is.simm.memory-query :as wiki])
(let [room (chat/db)
      {:keys [db fields]} (mem/open "team")]
  (d/q '[:find ?text ?rev :in $ $room % ?fields
         :where ($room post ?m)
                [$room ?m :message/id ?id]
                [$room ?m :message/content ?text]
                [(str "simmis:message/team/" ?id) ?link]
                (property ?e ?fields :evidence/locator ?link)
                (property ?e ?fields :evidence/revision ?rev)]
       db room (into wiki/rules chat/rules) fields))
```

Check the cited revision before relying on the quoted text.

### Continuing a conversation

For explicit requests through Clojure or MCP, use a chosen route and
`:continue-from` to continue a completed, published Run by the same sender
and assignment. Omit the continuation on that explicit route to start fresh.
The [context projection](../runtime/resident/is/simm/desktop/model_context.clj)
selects up to eight complete question/answer pairs by Run ID, dropping older
pairs as a unit until at most 26,000 characters of history remain. Older omissions are visible in Run history. The formatted
message content is capped at 40,000 UTF-16 units. These disclosure bounds
also apply on large models. The selection preview calls
`program/preview-llm` with the same task builder, workspace guide, tools
and output options used for execution. Compare `:context :prompt-id` with
`:harness :prompt-id` to check the instructions. An estimate can change
with workspace state. Dispatch still checks the formatted request.
The current request and quoted file must fit intact. The estimate is based
on message text before provider formatting, so provider usage can differ.
Trimming between Runs does not delete messages, generate a digest or
write a wiki page.
See the [conversation regression](../runtime/test/is/simm/desktop/model_turn_test.clj)
(`saved-model-conversation`) for the exact task after reopening a room.
A model may return `[SKIP]` and settle without posting.

**Cite file** inserts a revision link without embedding file contents.
Agents can still read authorized files through their tools. To explicitly
include a single pinned native Memory file in the prompt, supply `citation`
on a non-direct `ask-model` request through Clojure or MCP. The limit is
12,000 UTF-16 units. The host validates the grant, generation and Geschichte
revision and records a content digest. It verifies the input again before
dispatch. A continuation revalidates earlier cited sources and sends the
prior text and answers, which may quote files. This includes checking sources
that influenced a retained answer through an earlier exchange, even when the
original exchange has aged out. Start a fresh conversation if a source is
revoked. The request omits prior raw attachments.
Automatic excerpts use shared posts. Explicit room queries can supply additional context.

The system prompt also lists the Memories attached to the room that the
assignment may read ([discovery](../runtime/resident/is/simm/desktop/discovery.clj)),
by id, offered rights and file, page and Clojure source counts only. Titles,
folder, record type and collection names can be sensitive on their own and
are not sent until the agent can read the Memory. Rights without callable
operations, such as proposing before forks exist, are not offered. An
assignment holds at most `:read` and `:propose`, and only what both its owner
and the requester hold under the link's ceiling. A paused or removed
assignment finds nothing. At most sixteen Memories are listed.
`simmis_agent-memories` with `agent` returns the catalog as data for the
operator, including titles, up to twelve top-level folders, record types
and collections, the head revision and the callable operations.

An assignment reads an attached Memory through two Dvergr read tools,
`simmis_memory_files` (list a folder, search paths, open a file) and
`simmis_memory_knowledge` (a page's outline and references), defined in
[memory tools](../runtime/resident/is/simm/desktop/memory_tools.clj). They
answer only inside a live Run of the assignment's actor. Every call is
authorized afresh: the Run must still be running, the assignment active, and
the Memory readable by both the assignment's owner and the sender of the Run's
trigger. A Run reaches them through its operation table
(`room.capabilities/operations` with `{:tool :simmis-memory-files}`, called as
`room/perform`). Models can also query published graphs and edit files in their fork. The
server binds both to its rooms with `operations/with-memory-tools`. Results
are EDN text.

### Querying published Memories from an assignment

In an ordinary model Run, use the catalog IDs in `clojure_eval`. Inspect
`(d/schema (:db t))` for the database schema, `:fields` for logical field names
mapped to Datahike attributes and `:types` for role UUIDs. These describe
the schema. Query for populated values before concluding a Memory is empty.

```clojure
(require '[simmis.memory :as mem] '[datahike.api :as d]
         '[is.simm.memory-query :as wiki])
(defn customer-names [id]
  (let [{:keys [db fields types]} (mem/open id)]
    ;; For a Memory with the CRM schema installed.
    (d/q '[:find ?name :in $ % ?fields ?type
           :where [?p :simmis.row/type ?type]
                  (property ?p ?fields :party/name ?name)]
         db wiki/rules fields (:customer types))))

(customer-names "team")
```

Bind the field map and a logical key when calling `property`. It looks up
the corresponding native attribute on that snapshot. An absent key yields
no matches. A reference value is an entity in that database. Bind the
target to find incoming references, or the source to follow outgoing ones.
For [claims and their sources](wiki-graph.md#b--what-is-implemented),
`claim-evidence` combines three such joins.

For a reactive program, keep the function and pass Memory IDs into it.
Call it once per relevant event inside an authorized Run. Opening a Memory
samples its published state at the time of the call. It neither subscribes
to publication events nor reconstructs the state at an earlier event time.
Use the room's existing triggers. A file save alone does not wake the agent.

Open each source once at the event boundary. Pass the resulting snapshots
into related queries, then return ordinary values. For instance, this handler
records which independent commits supplied each set of candidate matches.

```clojure
(defn compare-pages [{:keys [left right]}]
  (let [a (:db (mem/open left))
        b (:db (mem/open right))]
    {:commits {left (d/commit-id a) right (d/commit-id b)}
     :candidates
     (d/q '[:find ?a ?b :in $a $b
            :where [$a ?x :kg/name ?n] [$b ?y :kg/name ?n]
                   [$a ?x :kg/page ?a] [$b ?y :kg/page ?b]]
          a b)}))

(compare-pages {:left "team" :right "studio"})
```

Carry IDs, commit references or derived values in Spindel signals. A closure
that captures a snapshot has the same lifetime problem as a global snapshot.
Keep reads at the event boundary and downstream transformations pure. A
reactive recomputation must not submit proposals or trigger model calls.
Recheck access before sharing any retained results. Commit IDs document
provenance and confer no read authority.

### Querying a Memory outline

Pass [the Memory rules](../runtime/src/is/simm/memory_query.cljc) as
`%` to `d/q` in SCI or on the host. Inspect `wiki/rules` to see the exact joins.
For example, find annotated blocks referenced by explicit UUID and the
pages containing them at this revision.

```clojure
(require '[is.simm.memory-query :as wiki])
(d/q '[:find ?path ?block ?annotation :in $ %
       :where (bound-target ?link ?block)
              (page-block ?page ?block) [?page :kg/page ?path]
              (block-annotation ?block ?annotation)]
     (:db (mem/open "team")) wiki/rules)
```

Use `(outline-child ?parent ?child)` for one edge, including nested headings.
`(record-page ?row ?page)` joins a structured record to its Markdown page.
`(link-source ?link ?node)` identifies the referring node. Ordinary path
links and aliases still use the wiki reader for resolution.

### Joining full-text candidates to published data

Use the same database value for both operations. Scriptum ranks file entities,
then Datahike joins those candidates to the page graph by path. Keep the
score if you need ranking after the join.

```clojure
(require '[dvergr.search.secondary :as ft]
         '[is.simm.memory-query :as wiki])

(defn matching-pages [id text]
  (let [db (:db (mem/open id))
        hits (ft/search db :finder/fulltext text {:limit 50})]
    (->> (d/q '[:find ?path ?score
                :in $ % [[?e ?score]]
                :where (file-page ?e ?page)
                       [?page :kg/page ?path]]
              db wiki/rules hits)
         (sort-by second >))))
```

This is a ranked relation input. Scriptum applies the limit **before** the
Datalog join, so it cannot establish the absence of all matching entities.
The sandbox accepts plain text and an optional limit (default 20, maximum
1000). A missing index generation fails the read. Reopening a Memory can
change the result. The desktop and knowledge tool offer prefix completion
and snippets on the same index, with different query semantics.

### Read boundaries

A Memory grant covers the entire published Datahike database. Use shared
stable identifiers for identity joins. Numeric entity IDs belong to one
database. A source supports `d/q`, `d/pull`, `d/pull-many`, schema and
commit inspection. This includes custom attributes, Geschichte metadata,
content references, publication receipts and review decision metadata.
Keep private data in a separate database. A read grant cannot open a
connection, dereference arbitrary storage objects or write to the parent.

The main store also holds Geschichte's working tree. Opening a source
waits for an active publication and refuses an interrupted dirty stage.
The previous handle still denotes its immutable commit. A raw temporal
view of intermediate write transactions is outside this interface.

The Dvergr room log is a different database. It combines timeline posts
with internal deliveries such as Run prompts. The desktop searches the
shared conversation for every room reader. It checks ranked hits first
and reruns a full page with an exact timeline filter if needed. Author-only
browsing still enumerates eligible messages. No per-user message ACL is
stored alongside those posts.

Each use rechecks the live Run and the original attachment and grant.
Publishing another file leaves the old source at its Datahike commit. Open
again to see new changes. A new Run, a withdrawn grant or an unavailable
commit cannot reuse the handle. Sources pin independently across Memories.

Geschichte's logical file revision and the Datahike commit serve different
reads. Saving publishes the Geschichte head, graph facts and `:kg/cut`
together. `files/publication` maps a Datahike commit to that file revision.
A separate Datahike transaction can retain the same file head. The attachment
generation is an access check, never a snapshot selector.

Use `simmis_memory_knowledge` with `memory` and `query` for literal word-prefix
search on the current publication, or `path` to follow a page's links.
Search uses the desktop's Scriptum index. A stale revision is refused.
A search hit is a lead and an alias can be ambiguous.
Unadopted edits are visible through the fork's files only. Scheduled wiki
maintenance retains its separate evidence and tool policy.

### Editing the assignment workspace

Every model turn is a Dvergr `:llm` Run of the assignment in its default
workspace, a fork of the room's world that the assignment holds
([model turn](../runtime/resident/is/simm/desktop/model_turn.clj)). The
agent works with `read_file`, `write_file`, `edit_file`, `glob`, `grep`,
`shell` and `clojure_eval` over one filesystem. Its own files live at `/` and
stay in its workspace. Each attached Memory that both the assignment's owner
and the Run's initiator may read is mounted at `/memories/<id>`
([memory files](../runtime/resident/is/simm/desktop/memory_fs.clj)). A
Memory without the propose right is read-only. Every file operation is
checked again against the live Run, as the read tools are, so a right
withdrawn during a Run stops its next operation. A completed Run moves the
workspace forward, its REPL session and files included; a failed or stopped
Run changes nothing there. What an agent writes to a Memory stays in its
workspace. Only an approved [workspace review](#workspace-review)
can publish those edits to the shared Memory. Each Run's system prompt ends
with one line saying whether the REPL session is new or continues, and which
Memory paths the workspace changed that nobody adopted.

### Room source and agent files

The **project** is the room's own native Memory. Its Geschichte main
branch holds the shared files. The **default** is the Memory opened by
the document icon. Choosing an attached vault as default leaves the project,
its revision and its permissions unchanged. Use `simmis_rooms` to find
`native`, then the matching Memory's generation. `simmis_files` reads its
current tree. The project appears first in the agent's authorized catalog.

A new room starts from the [packaged template](../starter/is/simm/documents/starter_bundle.clj)
at `replikativ/dvergr-sandbox` commit `54a45e0`, unless the host sets another
pin. The host records the pin in the room creation intent. A retry can
finish an interrupted installation only from that pin. The initial
Geschichte commit, Datahike knowledge projection and installation receipt
publish atomically in the native store. **Room settings → Advanced → Installed template**
and `simmis_source` inspect the initial revision. Current files and edits
belong in Memory. Standalone Memories get no starter. Existing populated
Memories without a receipt are left alone. A host opening an uninitialized
empty room Memory will seed it. There is no legacy source migration.

The Dvergr assignment retains a [private scratch root](../runtime/resident/is/simm/desktop/memory_fs.clj)
and a private SCI interpreter. A Run sees the shared project as
`/memories/<native-id>/` through exactly the same checked mount used for
other Memories. Its private branch can read and propose according to the
current grants. A completed Run can submit a frozen change. The review
decision publishes files and their knowledge projection. No interpreter,
credential, wallet or executable hook travels with that publication.
A settled Run with an opened project records its workspace base and fork
revision in `project` for inspection. A fork revision identifies a private
snapshot and is not a durable public file link.

File tools, SCI and a fresh shell start in the room's readable native
Memory. Changing the default Memory for browsing leaves that choice alone.
A shell can change its own directory with `cd`. Use `/scratch/` for private
working files and explicit `/memories/<id>/` paths for other attachments.
A read-only project refuses writes. If no project is readable, relative
paths stay private. The host never redirects them into another attachment.
Only supported changes within the Run's proposal rights can enter review.

For example, write `src/shared.clj` in the project fork and test it with
`clojure_eval` in the same assignment. Only evaluate code you intend to run.

```clojure
(load-string (slurp "src/shared.clj"))
(shared-score 5)
```

After adoption, an existing assignment can keep its pinned files and
session, or its owner can choose **Room settings → Refresh workspace**.
Refresh discards private work and interpreter state, starts a new direct
conversation and preserves submitted proposals. The next Run opens a new
fork. Importing, adopting and refreshing never execute `user.clj` or reload
namespaces. Evaluating a file again can retain old definitions. Use a fresh
workspace when a clean interpreter matters. See the
[two-agent rehearsal](../runtime/test/is/simm/desktop/model_turn_test.clj).

#### Configure a Git template

Package an already fetched checkout on the trusted build machine. Supply
the upstream URL for provenance, a full reviewed commit ID and a new
artifact path outside the runtime classpath.

```sh
clojure -Sdeps '{:paths ["starter"]}' -M scripts/package_sandbox.clj \
  "$CHECKOUT" "$UPSTREAM" "$COMMIT" "$ARTIFACT"
```

Set `SIMMIS_ROOM_TEMPLATE` to the EDN map printed by that command and
restart the host. Review the artifact and its digest before deployment.
The setting applies to new installations across this host. There is no
remote fetch or browser control for changing the host's trusted pin.
The checkout supplies regular non-executable UTF-8 files from the starter
allowlist, including `src/**/*.clj`, with the Memory publication limit of
32 KiB per installed file. Other paths are omitted. Starter Markdown gets
repository-scoped IDs. Use a separate attached Memory for an existing
Obsidian vault. General Git synchronization, remote credentials, template
upgrades and arbitrary vault import are separate work.

A workspace mounts the Memories registered in the room's world when it
opened. A Memory created later appears in workspaces opened after it.
Workspaces live in the server process: closing the room or restarting the
server ends them. A journaled proposal survives independently.
### Checkpoint ownership and restart

The desktop opens Dvergr as an embedded host. Each control room has a
stable scratch repository beside its ledger. Its root contains the seed
guide. Run edits stay in private forks. Simmis explicitly registers that
root and the room's Memory repositories as durable checkpoint stores.
The store owner permits checkpoint bookkeeping independently of a user's
right to publish. The host must keep the profile lease exclusive and the
room identity unique across stores sharing pins.

At a quiescent model-step gap, Dvergr pins the exact physical Geschichte
bases, including the worktree and index, before committing the conversation
and record to the Run. An unregistered base prevents a new checkpoint.
The previous record remains authoritative. A pin in a shared store belongs
to the producing control room. After a Run the desktop sweeps only that
room's unheld pins whose producers are no longer live. Stopped Runs may
hold records until explicit release. Retention policy for these records
is still open.

On restart, a journaled request without a result becomes interrupted.
Do not resend it automatically. Loading the last checkpoint requires the
same stores. A successor must also recheck current authorization and
funding before any work. Checkpoints do not restore a live SCI session,
prove that an in-flight external call failed, or turn drafts into proposals.
The desktop currently requires inspection and a new request.

The context digest covers the authority basis: the request, the history,
cited proofs and the catalog's rights, generations and grant revisions. An
edit to an attached Memory after a preview leaves the pin valid, while a
changed grant or assignment refuses it. A Run records `presented`, a content
id of the selected messages before task formatting. The receipt separately
projects Dvergr's `:harness` metrics (`:inputs-id`, `:prompt-id` and
`:model-steps`) when available. These identify the harness configuration
and count steps. Neither ID is a copy of the provider payload.

The optional external route is enabled at server launch with
`SIMMIS_STUDIO_LUNA=1 ./scripts/intake-desktop.sh --built`. Use an authorized
Dvergr native Codex subscription on the server and fictional data only.
Prefer signed-in sessions. Enabling development auto-login alongside Luna
lets any local client use the reviewer’s grant. Direct mentions use the saved selection.
Set `SIMMIS_MODELS` to a comma-separated allowlist of exact Dvergr model IDs
to offer additional routes. The host must have the providers configured.
The server initializes Dvergr providers before installing the local
rehearsal when a live route is configured. Dvergr treats a prepopulated
registry as complete. To verify a live installation, check that a real
request records provider calls and returned funds in the Run receipt.
Seeing a model name in the dropdown only verifies route configuration. Only a completed Run
publishes, with its last answer. There is no automatic failover. The MCP or Clojure call itself authorizes egress. The provider sees
the selected role instruction, message, explicitly selected context and the
attached-Memory ids, rights and counts. Attaching a Memory to a room permits
its agents to send what they read, including titles and folder names, to
their provider. The attach control says so.
The native gateway manages its own authentication. A model's tool calls run
in the agent's workspace, so a provider sees what the agent reads there.

### Headless example

Use a new command UUID per intent. Save it before submitting. Reuse it with
the same arguments if the acknowledgement gets lost.

```clojure
(let [call (partial ops/invoke! host actor)
      studio {:room "studio"}
      view (call :workspace studio)
      mira (first (filter #(and (:active %) (= "@mira" (:handle %))) (:agents view)))
      request (assoc studio :agent (:id mira) :command (str (random-uuid))
                     :route "rehearsal" :text "Compare two fictional cohorts.")
      preview (call :model-context (dissoc request :command))
      ack (if-let [digest (get-in preview [:context :digest])]
            (call :ask-model (assoc request :context-digest digest))
            preview)
      id (get-in ack [:receipt :run])]
  (if id (call :model-run (assoc studio :run id)) ack))
```

Use `simmis_model-context` with the request fields except `command` for
a read-only preview. It checks authorization and assembles the same input
as dispatch. It returns the assignment, model, previous Run IDs, selected
file proof and a `context` map with estimated input, capacity, output
reserve, tools, prior source count and digest. It does not return the prompt
or quoted text, reserve funds, send data to a provider or create a Run.
Supply the optional `context-digest` on `simmis_ask-model` to refuse a
changed selection before admission. The digest never grants authority.
Dispatch checks the journaled plan again before calling the model. Inspect
the estimate in **Room context → Activity → Runs** or via `simmis_model-run`.

For an invitation replace `text` with `message` from your own chat row and
choose an assignment ID in its `invitations`. A second command for that
post is refused. For continuation add `continue-from` with the previous
Run ID. To authorize the pinned read add `citation` with a complete
`simmis:memory/<memory>/<generation>/<revision>/<encoded-path>` URI.

Use `simmis_ask-model` with those fields, then `simmis_model-run` with
`room` and `run`. To cancel send `simmis_stop-model` with the same room and
Run UUID and a fresh command UUID. `simmis_workspace` returns enabled routes,
the room budget in microdollars and up to twelve recent Runs under `models`. Each
published request and answer also points back to its Run.

### Accounting and failure contract

1. The supervisor funds the room. Only Studio and the reviewer’s personal
   room get a demo default of USD 10 once per profile and room.
   It admits one model Run at a time. Room code and clients cannot mint
   credits or pass a payer. Intake units cannot pay for models.
2. A durable intent pins the actor, assignment endpoint, persona, model,
   request, response and Run IDs. The worker publishes one request and
   hires the assignment into its workspace as a Dvergr `:llm` Run under the
   journaled UUID as both operation ID and Run ID, with a draw-only wallet
   backed by the room. An empty room refuses the request with `:limit`.
3. Dvergr runs the model and tool loop. The program starts with the
   admission balance as its loop ceiling. Dvergr draws against live funds,
   reserves a cost bound before each dispatch and charges
   subscription calls at list price. Rehearsals cost nothing. The desktop
   imposes no step count. Dvergr retains its default 128-step loop guard.
   The receipt distinguishes reported usage from the ledger debit
   (`:charged`) and shows grants, returns, refusals and uncertain spend
   under `:accounting`. Unused funds return on close. The host releases
   a joined automatic Run held for funds via `harness/abandon-automatic!`.
   Execution remains `:waiting` and settlement becomes `:discarded`.
4. Stop cancels the Run. It stays stopping until the Run has ended. A
   completed Run publishes its last answer, 1–16,000 characters, or a single
   SCI proposal; an empty answer or `[SKIP]` settles without posting. If the
   Run's stores cannot merge into the workspace, the Run is discarded with
   its edits, and the receipt says `:edits :dropped`.
5. The journal records the settled answer before publishing it. Boot may
   complete local publication with the same message ID. An interrupted
   pending Run is marked interrupted without calling the provider again.
   Unconfirmed settlement blocks new model requests in that process.
   Reopen the profile to run Dvergr's orphan and ledger reconciliation.
   If Dvergr finished before Simmis saved the answer, the journal can show
   `:status :interrupted` alongside `:execution-status :completed`. The ledger
   still supplies the debit. Missing usage is marked incomplete. No replacement
   answer is generated.

### Assignment state and review

A template supplies a role prompt. A supervisor can suggest models with
`SIMMIS_AGENT_MODELS='{"researcher" "luna" "secretary" "rehearsal"}'`.
The assignment exposes this preference to programmatic clients. A preference
never enables spending. The room owner selects the direct model separately.
**Instructions** appends local guidance. Saving starts a fresh direct
conversation and retains the live assignment interpreter. Empty guidance
restores the template prompt.

A model turn runs in the assignment's default workspace, which keeps the
REPL session of its last completed Run. Closing the room's desk discards its
workspaces. A process restart restores the assignment and journal, with a
fresh workspace. Attached Simmis Memories have separate grants and storage
lifetimes.

**Personal REPL → Interpreter** defaults to the operator's own document
session. Select a handle to run trusted code in that assignment's Dvergr
working context. This is not yet the session of the agent's workspace: what
the operator defines there, the agent's Runs do not see, and the reverse. The agent interpreter is allocated lazily. An evaluation
error retires it. The private report helpers belong to the document session.
The two interpreters have different capabilities. Treat assignment code
as privileged, including possible room DB, network and filesystem effects.
Retiring a heap cannot undo external effects.

Enable **Allow SCI proposals for review** in **Instructions** to offer the
`propose_sci` tool to that assignment. A Run records at most one proposal of
up to 4,000 characters and goes on; its answer then says what was proposed. Inspect it under the triggering message or in
**Activity → Runs**. Approving uses the exact code and assignment with a check
on the roster version. Rejecting records the decision without evaluation.
The operator sees the execution receipt. No result goes back to the model
automatically. A later question needs an explicit description of the result.

For Clojure or MCP, use `set-agent` with `instructions` and `proposals`
alongside the current policy, basis, command and assignment. For scratch
evaluation use `repl` with room, agent, a fresh command UUID and text.
To review a proposal, set command to the Run UUID, text to the exact
`proposal` from `model-run` and decision to `approved` or `rejected`.
Read `execution` by command. Conflicting decisions fail. An interrupted
evaluation is never replayed automatically.

### One pinned input in an assignment

The host can delegate a single file to a named SCI evaluation in Studio
or the reviewer's personal room. This is an explicit disclosure to a
persistent interpreter. Use trusted code. Code may retain values in its
heap or output even after read access ends.

For example, in a seeded Studio with Mira and the outreach notebook,

```clojure
(require '[is.simm.desktop.operations :as ops])

(let [call (partial ops/invoke! host actor)
      studio (some #(when (= "studio" (:id %)) %) (:directory (call :rooms {})))
      {:keys [id generation]} (some #(when (:native? %) %) (:memories studio))
      view (call :workspace {:room "studio"})
      mira (some #(when (= "@mira" (:handle %)) (:id %)) (:agents view))
      path "Reports/Outreach.md"
      revision (:head (call :files {:room "studio" :memory id :generation generation}))
      uri (str "simmis:memory/" id "/" generation "/" revision "/"
               (java.net.URLEncoder/encode path "UTF-8"))
      command (str (random-uuid))]
  (call :repl {:room "studio" :agent mira :command command :citation uri
               :text "(select-keys (simmis.memory/input) [:path :revision])"}))
```

MCP uses the same argument maps with `simmis_rooms`, `simmis_workspace`,
`simmis_files`, `simmis_repl` and `simmis_execution`. Poll the last operation
with room and command. The receipt retains the input proof and evaluation
output. The input function returns the proof plus `:text` during that
evaluation, or nil without a citation. It accepts no path, query or other
target. The host checks the mount and pinned revision again before entry.
Changing the attachment generation invalidates the citation.

This local read accepts attached Memories, including read-only mounts, up
to 12,000 UTF-16 units per input. The citation cannot be attached to a
decision about model-proposed code. Model disclosure still requires the
separate native-file path. No additional provider calls are made by the
input operation. The general assignment grant model and fork integration
are described in the [programming contract](agent-sandbox-map.md).

### Draft one note with a named assignment

In a room's own Memory, open a saved Markdown note. Under **Document
context → Personal REPL**, select the assignment, check **Draft this note
in a fork**, and evaluate the following expression.

```clojure
(let [note (simmis.memory/read)]
  (simmis.memory/save! (str (:text note) "\n\nCheck the source date.\n")))
```

Expand the execution in the REPL to compare the original and proposed
text. **Adopt note** publishes the reviewed bytes. Leaving the draft
unadopted keeps the parent unchanged. The execution remains private to its
author and can still be retrieved by command ID after a restart.

Using the same `call`, assignment ID and pinned citation as above, the
equivalent host calls are

```clojure
(def request {:room "studio" :command (str (random-uuid))})
(call :repl (assoc request :agent mira :citation uri :draft true
                   :text "(simmis.memory/save! (str (:text (simmis.memory/read)) \"\\nVerified.\"))"))
;; Poll until complete and review [:execution :draft] before adoption.
(call :execution request)
;; Separate operator decision. Retry with the same request on lost acknowledgement.
(call :adopt-draft request)
(call :execution (assoc request :adoption true))
```

MCP uses `simmis_repl`, `simmis_execution` and `simmis_adopt-draft`.
Adoption accepts only the room and original command. The server retrieves
the reviewed cut from the private receipt. It checks the current operator,
assignment, attachment generation and base revision. A changed roster
invalidates outstanding grants conservatively.

Each evaluation forks the room including the named interpreter. The
operator delegates one current ordinary Markdown note of up to 12,000
UTF-16 units. The original stays available through `simmis.memory/input`.
`read` sees staged edits. Only a successful evaluation with changed text
publishes a private child revision. The host captures its cut and both
texts, releases the live fork, and records the result. An interruption
before that receipt is recorded cannot be resumed automatically. Adoption
reruns no code and transfers no interpreter state. Forms, structured
records, historical documents and read-only attachments cannot be drafted.
There is no model call or standing permission to browse Memory.

### Optional room funding

Only the supervisor configures additional grants. For example,

```sh
export SIMMIS_ROOM_GRANTS='{:studio [{:id :initial :microdollars 3000000}
                                    {:id #uuid "639cb298-015a-4b23-a27b-c43b856b6f83" :microdollars 2000000}]}'
```

Use `:personal` for the reviewer's private room, `:team` for the shared team,
or a quoted room UUID from `simmis_rooms` for a created room. Team and
created rooms start at zero. Use an empty vector to withhold initial funds.
Existing balances survive changes to this configuration. Reopening with the same
grant IDs is idempotent. Use a new UUID for each subsequent top-up. A room
opened with configured grants never receives the USD 10 default, even when
later opened without them. Dvergr owns provider reservation and
settlement.

The Clojure command and MCP tool use the same room journal. Read
`workspace.models` for `version`, `routes`, the default `route`, total
`funded`, available `microdollars` and recent `runs`. Invoke
`simmis_set-room-model` with `room`, a fresh `command` UUID, `basis` equal to
that version and a route or `off`. For an inherited text request, pass
`room`, `command`, `agent` and `text` to `simmis_ask-model`. The desktop
also pins the displayed route and session so stale selections fail closed.
A plain `simmis_post` always remains a post.

## Workspace review

Open **Perspectives → Proposals** to see pending workspace proposals
across accessible rooms. The number counts open proposals, including
those whose base has changed. **Recent decisions** shows adopted or
rejected changes. The room header filters this list to that room. A chat
reply links to its proposal. In Memory, **Branch · main** shows proposals
for that Memory across authorized rooms. **Revision history** opens saved
versions. Each proposal opens a frozen workspace change.

**Source and revisions** follows the original base through submission to
the adoption commit when one exists. Expand **Changed files** on a
multi-file submission to jump to a path. Each file has its own view.

- **Unified** and **Split** show the submitted changes with line numbers.
  Expand a folded run of unchanged lines for context.
- **Blocks** shows a rendered Markdown comparison when available. An
  identified block can move. Check **Source** for exact syntax and metadata.
- **Fields** compares typed records and typed Markdown pages by property
  ID. The three columns use the schema pinned in each version. A dash means
  the file or property definition is absent. Unset, false, zero and empty
  collections remain distinguishable. References show paths without loading
  their targets. A changed page body opens in the source comparison so edits
  to the prose remain visible. If a pin cannot be resolved, use Source.
- **Three-way** shows the original base, main at the last read, and the
  frozen submission. This opens by default on affected paths when main
  diverged. It does not resolve conflicting edits.
- **Source** shows the full archived versions and remains available
  when a change exceeds the [comparison limits](semantic-interfaces.md#implemented-review-contract).

**Live workspace** can show a later draft of the same submitted path.
The host reads an existing idle workspace belonging to the Run's assignment.
A busy workspace cannot be inspected. A restart closes the workspace and
retains the submission and its decision. General browsing of unsubmitted
paths remains future work.

**Discuss file** appends a `simmis:proposal/<review-id>/<index>` reference to
the room draft. It sends nothing until the user posts. The index addresses
the frozen file list. The room resolves links through its authorized
proposal list, so references outside the recent decision window may remain
plain text. Clicking one opens the whole review. Decisions apply to the
entire submission.

The initiating reviewer sees before and after text on the same review page
from each entry point. In **Room context**, **Activity → Runs** shows the most recent
12 model Runs. Expand a Run for tools and settlement or use **Show request**
and **Show reply** to jump to its messages. The `simmis_rooms`
result includes `:workspace-reviews` when available. It contains paths and
status for open proposals and up to 24 recent decisions across rooms. This
list is independent of the Run window. The detail request loads note text
after a fresh access check.

A completed Run that merged into the private workspace can leave a
proposal even when the agent replied `[SKIP]`. It includes outstanding
changes from earlier Runs in that workspace.

A Run can submit up to eight Memory changes. Each Memory has an independent
review and atomic publication. A change holds up to eight Markdown or Clojure source files
(32 KiB per version and 65,536 UTF-16 units of combined text). Typed Markdown
is checked against published schemas and references. Ordinary note removals
are visible as deletions. Schema, managed CRM and typed record deletion
remain outside this path. An unchanged private diff generates no new review.

### Cross-Memory provenance

The shared unit of work is a Run in a room. Its assignment workspace
can outlive several Runs. A review freezes the outstanding diff at a
particular Run, so the submitting Run need not have authored every line.
Use the following keys for navigation and joins.

| Keys | Meaning |
| --- | --- |
| `:room`, `:run`, `:workspace` | Originating room, execution and private branch family |
| `:trigger`, optional `:response` | Room messages that requested and reported the work |
| `:memory`, `:generation` | Target and attachment generation at submission |
| `:basis`, `:revision` | Main at fork time and the private logical revision, scoped to that Memory |
| `:review` | Immutable submission and idempotent decision key |
| `:decision`, `:adopted-revision` | Review outcome and the resulting main commit, if published |

`:model-run`, `:run-history` and `:message-history` expose authorized
`:changes`. A room-scoped `:file-history` exposes the same summaries as
`:forks` and links an adoption commit to its review. Group by room and Run,
then drill into each Memory by review. A file commit's parents alone
define ancestry. A private revision can disappear with its workspace.
The archived diff remains reviewable. A physical checkpoint is distinct
from both logical revisions.

For example, one Run can submit Team and Studio changes. Approving Team
creates a Team commit and leaves Studio untouched. A rejected Studio
change keeps its review without a publication commit. A pending review
whose base has advanced is stale. A completed decision stays decided.
An invisible sibling cannot be inferred from an authorized count. Check
each attachment, assignment and reviewer again when opening a link.
Never infer an all-or-nothing outcome across stores or automatically undo
an earlier decision when a later one conflicts.

Read `:workspace-review` with the room, Run and `:review` ID from the
directory. Use the same fields with the returned `:id` as `:command` for
`:decide-workspace` and choose `:approved` or `:rejected`. A decision lookup
checks the exact receipt after a lost response. Approval can explicitly
target a newer `:onto` revision when every affected path still matches the
reviewed base. Concurrent edits to those paths block adoption. Rejection
retains the submission. Every decision rechecks current rights.

**Refresh workspace** in Room context → Room settings ends the idle fork, discards scratch
files and interpreter state and starts a fresh conversation. The next Run
forks the current room, including newly attached Memories. Use it after
review when private work can be released. Decisions never silently destroy
a newer fork. `:refresh-workspace` requires an assignment, the current
`:models.workspaces` entry and `:models.position` as basis.

## Next boundary

Model Runs show up to 32 recent allowlisted tool names. Tool arguments,
private reasoning and raw provider responses stay out of the timeline.
Future work includes preserving private state during a refresh and
explicit funding transfers to other rooms.
