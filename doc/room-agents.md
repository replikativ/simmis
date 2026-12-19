# Room agents · II.A–D

In **My assistants**, post “Can you summarize this meeting?” Vár offers
a rehearsal. A casual “Thanks!” stays quiet. In **Research studio**, try
“Compare these two hypotheses” or address `@mira`. Select the agent name
in the header to see or change its policy in Room context. Choose a direct
reply model once for a contextual assistant. With that setting, type
`@var summarize this meeting` or `@mira compare A and B` at the start of a
new room message and press Enter. The browser starts a background Run.
**Post only** keeps the message in the room. Thread replies, group mentions
and ordinary posts never select a live route automatically. Unaddressed
questions can still offer an invitation. The default demo has only a
scripted local rehearsal.

Each direct conversation follows the last published answer for that actor,
room, assignment and model selection. Changing the model starts fresh.
**Suggest only** clears the selection and stops automatic dispatch.
An explicit one-off request can still include selected history or a file.
The browser asks for confirmation before an external one-off request.

In **Room context → Add an agent**, add Ada with handle `ada`, persona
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
Ordinary `post` never authorizes egress. Direct requests reject stale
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

## II.C–D · Governed Runs and contextual attention

In **Research studio**, open **Room context → One-off request**, choose
**@mira · Local rehearsal**, enter a question and
select **Run model**, then inspect **Room context → Model Runs**. To test
cancellation use **Stop Run** during a second rehearsal. Rehearsal is a
local model ([rehearsal](../runtime/resident/is/simm/desktop/rehearsal.clj))
answering fixed text inside the same agent Run as every other route. It
performs no inference and spends no provider money. A Run shows no preview
while it works: its answer appears when it completes.

The supervisor may supply a pure `:decide-attention` function of event and
assignment on the workspace host. The default uses explicit addressees,
direct replies, question shape and persona-specific English terms. Dvergr
`observe` leaves a message ambient. `enqueue` offers a human a choice of
speaker. The envelope stores the resolved audience. No model is listening
in the background. Private reviewer rooms with a host grant can approve
one invitation per post. The contributor and shared team have no model grant.
Local scripts use separate explicit policies.

Select **New conversation** or continue a completed, published Run with
the same assignment. Continuation follows its thread. The server records
the last eight complete question/answer pairs by Run ID, dropping older
pairs as a unit until at most 26,000 characters of history remain. Older omissions are visible in Run history. The formatted
message content is capped at 40,000 UTF-16 units. These disclosure bounds
also apply on large models. Dvergr estimates the selected model's token
capacity after reserving 2,048 output tokens and the enabled tool definition.
Simmis drops whole oldest exchanges until the request fits both limits.
The current request and quoted file must fit intact. The estimate is based
on message text before provider formatting, so provider usage can differ.
There is no automatic
summary dispatch. A model may return `[SKIP]` and settle without posting.

**Cite file** inserts a revision link. The default **Links only** sends
no contents. Choose **Read** to include a single native Memory file up to
12,000 UTF-16 units. The host validates the grant, generation and Geschichte
revision and records a content digest. It verifies the input again before
dispatch. A continuation revalidates earlier cited sources and sends the
prior text and answers, which may quote files. This includes checking sources
that influenced a retained answer through an earlier exchange, even when the
original exchange has aged out. Start a fresh conversation if a source is
revoked. The request omits prior raw attachments.
No ambient chat or implicit file access is included.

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
`room/perform`). A model reaches Memories as files instead (below). The
server binds both to its rooms with `operations/with-memory-tools`. Results
are EDN text.

Every model turn is a Dvergr `:llm` Run of the assignment in its default
workspace, a fork of the room's world that the assignment holds
([model turn](../runtime/resident/is/simm/desktop/model_turn.clj)). The
agent works with `read_file`, `write_file`, `edit_file`, `glob`, `grep`,
`shell` and `clojure_eval` over one filesystem. Its own files live at `/` and
stay in its workspace. Each attached Memory that both the assignment's owner
and the Run's initiator may read is mounted at `/memories/<id>`
([memory files](../runtime/resident/is/simm/desktop/memory_fs.clj)). A
Memory without the propose right is read-only. Every file operation is
checked again against the live Run, as the read tools are, so a revoked grant
or a paused assignment stops the next operation. A completed Run moves the
workspace forward, its REPL session and files included; a failed or stopped
Run changes nothing there. What an agent writes to a Memory stays in its
workspace. The Memory changes only through adoption, which stays closed for
workspaces until proposals are reviewed. Each Run's system prompt ends
with one line saying whether the REPL session is new or continues, and which
Memory paths the workspace changed that nobody adopted.

A workspace mounts the Memories registered in the room's world when it
opened. A Memory created later appears in workspaces opened after it.
Workspaces live in the server process: closing the room or restarting the
server ends them, and with them any edits that were never adopted.

The context digest covers the authority basis: the request, the history,
cited proofs and the catalog's rights, generations and grant revisions. An
edit to an attached Memory after a preview leaves the pin valid, while a
changed grant or assignment refuses it. A Run records `presented`, a content
id of exactly what the model was sent, for provenance. It is never checked
for staleness.

The optional external route is enabled at server launch with
`SIMMIS_STUDIO_LUNA=1 ./scripts/intake-desktop.sh --built`. Use an authorized
Dvergr native Codex subscription on the server and fictional data only.
Prefer signed-in sessions. Enabling development auto-login alongside Luna
lets any local client use the reviewer’s grant. Direct mentions use the saved selection.
Set `SIMMIS_MODELS` to a comma-separated allowlist of exact Dvergr model IDs
to offer additional routes. The host must have the providers configured.
Dvergr resolves providers from its model registry. Only a completed Run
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
the estimate in **Room context → Model Runs** or via `simmis_model-run`.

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

1. The supervisor gives Studio and the reviewer’s private assistants room
   a budget in microdollars, USD 10 by default, once per profile and room.
   It admits one model Run at a time. Room code and clients cannot mint
   credits or pass a payer. The synthetic intake ledger stays separate.
2. A durable intent pins the actor, assignment endpoint, persona, model,
   request, response and Run IDs. The worker publishes one request and
   hires the assignment into its workspace as a Dvergr `:llm` Run under the
   journaled Run ID, with at most USD 1 of the room budget split into the
   Run wallet. An empty room refuses the request with `:limit`.
3. Dvergr runs the model and tool loop, at most twelve model steps. Each
   step is charged to the Run wallet at its reported usage, and the Run's
   budget is its allocation. Calls are not counted. Local rehearsal charges
   nothing. The receipt reports what the Run was `:charged`, and the unused
   balance returns to the room when the wallet closes. A hired Run is not
   yet money-governed: Dvergr does not reserve a call's cost before egress,
   and a subscription call is not charged at its list price. A Run that
   runs out of budget is stopped rather than left waiting, because a waiting
   Run would hold the workspace.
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
   Historical interruptions retain unknown usage.

### Assignment state and review

A template supplies a role prompt. A supervisor can suggest models with
`SIMMIS_AGENT_MODELS='{"researcher" "luna" "secretary" "rehearsal"}'`.
The available preference appears first for one-off requests. A preference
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
**Model Runs**. Approving uses the exact code and assignment with a check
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

Use `:personal` for the reviewer's private room. Reopening with the same
grant IDs is idempotent. Use a new UUID for each subsequent top-up. A room
opened with configured grants never receives the USD 10 default, even when
later opened without them. Dvergr owns provider reservation and
settlement.

### Next boundary

Transfer authority into other rooms explicitly before enabling model
dispatch there. Multi-step tool execution needs separate admission,
approval, public activity filtering and recovery. Provider preferences,
additional native routes and delegated coding harnesses remain later work.
