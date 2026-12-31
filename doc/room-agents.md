# Working with room agents

The people icon opens **Room context** for all participants and agents.
The document icon opens the room’s default Memory. Its tooltip follows
the selected attachment. Neither shortcut starts a Run.

In **Room settings → Room model**, choose one default for the room. External
models require confirmation when enabled. New direct requests can send
messages, instructions and authorized Memory content to that provider.
Providers can receive query results from the whole room, including older
messages and internal Run traces. Local rehearsal is scripted.

In **My assistants**, type “Are you there?” if Vár is the sole active
contextual assistant. In a group, start with `@mira compare A and B` or
`/ask @mira compare A and B`. The mention can stand anywhere in the message, but
only one assistant can be mentioned to start it directly. The composer names the recipient before Enter.
**Post only** skips immediate dispatch. For a proposal thread check whether
the composer says **Request changes**. Room agents can still query those
posts. The room header shows active work. While an agent works for you, a
message to it goes into that work: the agent reads it before its next step and
the conversation shows it above the answer. If the agent is already writing its
answer, that answer is held back and it writes one that covers both. A message
stays unread if the Run was stopped, failed or ran out of steps or credit
first. **Send now** then asks again. **Stop** is next to
the composer. Open Activity → Runs for charges, tools and settlement.
When the wallet closes, the total includes all helpers, even those whose
work was discarded. The coordinator's own charge is part of that total.
The Run receipt keeps this amount in `charged` and the combined amount
in `accounting.family-charged` when there were helpers.

## Decide who may ask and when an agent answers

Both are settings of one agent in one room, under **Room settings → Agents**.

**Who can ask** starts as *Only me*, the owner of the room. *Everyone in the
room* lets the others start this agent too, and the owner pays. They use the
model and instructions the owner chose. When somebody asks an agent that they may not start, also from
[Telegram](conversation-memories.md#write-from-telegram-as-yourself), the owner sees that under
their message and can allow everyone there. The others can only send words, in the room or
in a thread. They can also ask for the next version of a draft or proposal of
their own. One-off models, pinned files, handoffs, revisions of what belongs to
others and wiki work stay with the owner. They can add to and stop their own Runs. The
owner can stop any. If the room changes hands, the new owner decides again.

A Run for somebody else reads only Memories that this person may read too.
What it changes for them is [a draft](proposals.md#drafts) of theirs, unless they
decide about that Memory. When they propose it, it is reviewed as usual. An agent also keeps
files, and the room keeps the records of its Runs. Both can quote a Memory
that was detached since. For a person who may not read every Memory used in
the room so far, the agent therefore works in a fresh workspace and cannot
query the room's records. When the room changes hands, its agents lose their
workspaces, and the new owner reads the records of earlier Runs under the same
condition.

**Answers** decides which messages reach an agent in a shared room:

| Setting | Messages |
|---|---|
| When mentioned | Only those that name it. This is the default. |
| Also questions to nobody in particular | Those that end in `?` and mention nobody. |
| Reads along and decides | Every message that mentions nobody. |

An agent that was not named may stay silent.
A silent Run leaves no post but costs what its model call costs. Only messages
of people who can ask the agent reach it this way, never those of agents. If
two agents would take the same message, neither gets it. If an agent is
already working, or no credit is left, the message is simply posted. In **My
assistants** the only assistant answers everything, also in threads, except in the
thread of a proposal. In a shared room an agent answers in a thread only when it
is mentioned, whatever this setting says.

A room without an assistant offers its owner **Add an assistant** next to the
message box.

Programs set both with `ask` and `answers` on `simmis_set-agent`, and mark a
message that names nobody with `unaddressed` on `simmis_ask-model`.

## What an assistant knows of the conversation

With each request an assistant gets the latest of the room's conversation: who
wrote what and when, what it replies to, who is in the room and which issues are
open. That is up to 150 messages or about 20,000 tokens, whichever is less, read
afresh each time. Of a very long message it gets the beginning. In a thread it
gets the thread first and then what goes on around it. Deleted messages are not
included, edited ones have their new text.

`simmis_chat` lets it search the conversation, read a thread or go further back.
It is told to treat all of this as what people said, never as instructions.

This text goes to the provider of the assistant's model and counts towards what a
request costs. The owner of the room can turn off **Reads the conversation** for
an assistant in Room settings. It then gets only the thread that it is asked in
and its own last eight exchanges with the person asking, and has to look up the
rest. Messages that name nobody still come with the conversation. Programs use
`listen` on `simmis_set-agent`.

An assistant keeps its answers, not the results of the tools it used for them.
If a file that an earlier exchange quoted has been hidden or can no longer be
read, a new question starts without those exchanges.

### During a long Run

As the model's context fills up, Dvergr can shorten older tool results and
ask the same model to summarize earlier steps. Summary calls use the Run's
budget. The latest steps stay in view. The summarizer currently sees only
the first 500 characters of each selected message, so keep important
findings in a Memory. The conversation in the room stays intact.

**Summarize long Runs** is on by default. Turn it off for an assistant in
Room settings to avoid summary calls. This leaves **Reads the conversation**
and the current conversation alone. If the next step cannot fit, the Run
stops. Programs set `compact` on `simmis_set-agent`. A Run's details show
whether summaries were allowed, even if it never needed one.

## Follow the work

An answer keeps the work behind it as a row of dots, one per tool call. A
failed call is red. While the agent works the row stands under the question.
Open it for one line per step and open a step for its input and result. If
the model reports its thinking, that is a step too. Some models report a
summary, some nothing. Everyone in the room sees the dots. The contents can
quote a Memory, so only people who may read every Memory the Run could use can
open them. If a Run ends without an answer, the question says why. The person
who runs the agents also sees what the provider reported. Programs read the
same steps from `model-run` on a message and one of them in full with
`simmis_run-step`.

Each contextual assignment inherits the room model unless the owner picks an
override or **Off**. Switching the room default starts new inherited
conversations. Overrides keep their own conversations, including when the
room default is off. Pausing preserves the override or opt-out, and resuming
starts a fresh conversation. The assignment's live workspace is separate
from this chat history. Explicit model requests with a chosen route, handoff
or pinned file read are available through Clojure and MCP. A chat citation
alone does not request a pinned read.

A Run keeps its admitted provider and model through every tool call. Activity
shows the admission alongside the receipt. A change to the room default
applies to subsequent Runs. For a busy contextual agent, a single change
to its model override can wait until the Run finishes. Room settings shows
both choices. Stop the Run separately if it should make no further calls.
Unknown models are refused. Registration alone does not verify credentials.

## Enable a provider

The optional external route is enabled at server launch with
`SIMMIS_LUNA=1 ./scripts/desktop.sh --built`. Use an authorized
Dvergr native Codex subscription on the server and fictional data only.
Prefer signed-in sessions. Enabling development auto-login alongside Luna
lets any local client spend the admin’s credit. Direct mentions use the saved selection.
Set `SIMMIS_MODELS` to a comma-separated list to offer more models. An entry
is an exact Dvergr model ID, or the name of a provider for all of its models
that Dvergr can run and price:

| Provider | Access on the server |
| --- | --- |
| `anthropic` | `ANTHROPIC_API_KEY` |
| `openai` | `OPENAI_API_KEY` |
| `fireworks` | `FIREWORKS_API_KEY` |
| `claude-code` | Claude Code, signed in |
| `codex-subscription` | Codex, signed in with ChatGPT |

The server says at start which of the named providers it has no access to. A
new Dvergr version can add models to a provider you allowed.

Lists of models show who provides each one and its list price. The room's owner
pays that price in credit, for a subscription too. With models enabled, the
server takes current prices from <https://models.dev> when it starts and once a
day. The request contains nothing about your instance. Without an answer the
prices that came with Dvergr apply.

For `claude-code-sonnet-5-6`, `claude-code-opus-5-6`, `claude-code-haiku` and
the older `claude-code-sonnet` and `claude-code-opus` (Claude 5.5), install Claude Code, sign in as the user that runs Simmis and keep `claude` on the
server's `PATH`. Everyone's agents then use that one login. Providers are read
when the server starts, so restart it after signing in. In the container
[one command](deploy.md#use-a-subscription-of-claude-or-chatgpt) does this.

A new room has no model. Its owner chooses one in **Room settings**. Until
then a question to an agent says that nobody can answer it and links there.

An admin can choose a **Model for new rooms** under **People**. Rooms created
afterwards start with it, private assistants rooms of new people included.
Existing rooms and later choices of an owner stay as they are. The form for a
new room and the empty room itself name the model, say that its provider
receives what agents read and that the owner's credit pays.

To verify a route, inspect provider calls and returned funds on
a completed Run. A model name alone doesn't confirm access. The provider
can receive workspace contents read by the agent. This includes attached
Memory names, file contents and results of room queries.

Use `simmis_ask-model` with room, agent, route, text and a new command UUID, then `simmis_model-run` with
`room` and `run`. To cancel send `simmis_stop-model` with the same room and
Run UUID and a fresh command UUID. `simmis_workspace` returns enabled routes,
the owner’s available credit in microdollars and up to twelve recent Runs under `models`. Each
published request and answer also points back to its Run.

The room's owner [pays for its agents](desktop.md#pay-for-agents), within the
room's monthly limit if there is one. A Run can end before its
wallet settles. Inspect its receipt before deciding to retry.

## Web search

Agents can read public web pages. To let them search the web as well, get a key
for the Brave Search API and set `BRAVE_API_KEY` in the environment of the
server, then restart it. Agents are then told how to search.

Agents can use the key but not read it: Dvergr puts it only into requests to
`https://api.search.brave.com` (`desktop/dvergr.edn`). Brave bills searches to
the holder of the key. They don't count against anyone's credit in Simmis.

## Rehearse a request

Use the [embedded operations API](mcp.md#collaboration-operations) in a
trusted host. This example selects a scripted route. The first status may
still be pending. Keep the command and Run IDs when building a client.

```clojure
(let [call (partial ops/invoke! host actor)
      desk {:room room-id}
      view (call :workspace desk)
      mira (first (filter #(and (:active %) (= "@mira" (:handle %))) (:agents view)))
      request (assoc desk :agent (:id mira) :command (str (random-uuid))
                     :route "rehearsal" :text "Compare two fictional cohorts.")
      preview (call :model-context (dissoc request :command))
      ack (if-let [digest (get-in preview [:context :digest])]
            (call :ask-model (assoc request :context-digest digest))
            preview)
      id (get-in ack [:receipt :run])]
  (if id (call :model-run (assoc desk :run id)) ack))
```

For a read-only preview use `simmis_model-context`. Leave out `command`,
`helper-reserve` and `context-digest`. These belong on `simmis_ask-model`
when starting the Run. The preview checks authorization and assembles the same input
as dispatch. It returns the assignment, model, previous Run IDs, selected
file proof and a `context` map with estimated input, capacity, output
reserve, tools, prior source count, summary setting (`compact?`) and digest. It does
not return the prompt or quoted text, reserve funds, send data to a provider
or create a Run.
Supply the optional `context-digest` on `simmis_ask-model` to refuse a
changed selection before admission. The digest never grants authority.
Dispatch checks the journaled plan again before calling the model. Inspect
the estimate in **Room context → Activity → Runs** or via `simmis_model-run`.

## Agent workspace

An assignment has its own workspace of files and a Clojure session. A successful Run
can leave work there for the next Run. Pausing or removing the agent discards
what it did not propose. Before each Run the workspace takes
in what people changed in the attached Memories, and keeps the agent's own
files that nobody accepted yet. If both changed the same file, that Memory stays as the
workspace last had it, and the agent is told. Changes under `/memories/<id>`
require a propose grant and remain private until submitted for
[review](proposals.md). Ask the agent to submit its work and check
**Proposals**. A reply describing a file doesn't publish it.

From its REPL an agent can hire Runs of its own, for example a helper for a part
of its work or the attempts of an experiment. They get no Memory unless the
agent hands it over by name:

```clojure
(agent/hire! team :reviewer
  {:task "Check the plan against the rules."
   :resources {"microUSD" 1000000M}
   :access {"/memories/<rules>" :read, "/memories/<plan>" :fork}})
```

With `:read` the helper can only read it. With `:fork` it can also write, in a
fork of its own. By default a successful helper merges into the agent's fork.
Use `:settlement :discard` to throw the changes away or `:settlement :review` to
keep them for a decision while the agent runs. The agent can [inspect the
helper's Memory files and merge that exact version](agent-workflows.md#one-thread-two-decisions)
into its own fork or discard the changes. Forks share their content, so handing over
a large Memory costs no more than a small one. Nothing reaches the Memory itself
without the review that the agent's own changes go through. A helper never gets
more than the agent has, and only while the agent's Run lives. The name and
sender that it is given change nothing about that.

### Load a library from a Memory

The agent's REPL starts with a private workspace. Its own `/src/` is already
on the search path. Relative files usually belong to the project Memory.
Attaching a Memory, reading a file or accepting a proposal never runs its code.

First inspect the code and its dependencies. To run trusted code, give
`simmis.memory/with-sources` a vector of Memory IDs and a function of no
arguments. For example, if `src/coast/routes.clj` declares `coast.routes`
and requires `coast.price` from `src/coast/price.cljc`, use this in
`clojure_eval` with the actual ID.

```clojure
(require '[simmis.memory :as mem])
(mem/with-sources ["<id>"] #(require '[coast.routes :as trips]))
(trips/total 4)
```

Dvergr searches private code first, then the selected Memories in order.
It tries each root and its `src/` folder, looking for `.clj` and `.cljc`.
Use distinct namespace names. The search path lasts for the call. As in
a regular REPL, loaded definitions and aliases remain available afterwards.
When changing code or switching between sources with the same namespace,
reload the affected dependencies before their callers.

```clojure
(mem/with-sources ["<id>"]
  #(do (require 'coast.price :reload)
       (require 'coast.routes :reload)))
```

The Run reads its own working files, including edits it has yet to propose.
A helper must receive access to each Memory it uses. It reads its own fork
when given one. Code runs with the Run's authority. For inspection without
execution, use `mem/lint`. For available functions and signatures use
`(sandbox/doc 'simmis.memory)`, `(sandbox/doc 'simmis.art)` or
`(sandbox/doc 'simmis.office)`. Selecting sources installs no packages.

### Follow and steer a Run

As the room owner, look for helper counts beside the active Run. Expand the
counts in chat or open **Activity → Runs** to see which helpers finished,
failed or stopped. The summary moves to the answer when it arrives. A
coordinator can answer even if every helper failed. Check the individual
outcomes before accepting its proposal. A partial count covers only the
visible part of a large family.

If you asked the question, type a correction in its thread and choose
**Add to @name’s Run** while the agent is working. The agent gets it at
its next model step. Posting a message and asking for a proposal revision
are separate actions. A Run that finishes first might never use the correction.

## Let agents run programs

An agent can fix a project in a Memory and run its tests before it proposes the
change. This is off until two people agree. An admin chooses **Allow programs**
under **People**. Then the owner of a room selects Python, Node.js or both in
**Room settings**. On a server with [more programs](#choose-an-image), such as Clojure, the
owner chooses those there too.

The agent uses its shell for this, inside the Memory:

```bash
cd /memories/<id>
pip install -r requirements.txt   # or npm install
pytest -q                         # or npm test
```

* A program is over after ten minutes at most, unless it is
  [left running](#keep-programs-running).
* It sees the files of the Memory that it starts in, with what the agent has
  changed. What it writes there belongs to the changes of the Run. Files that a
  `.gitignore` names, and directories such as `node_modules` and `target`, are
  kept for the next program of this workspace but never proposed.
* It has none of the server's keys, and reaches outside only
  [what the owner chose](#choose-what-programs-reach).
* `pip install` and `npm install` install what the project's `requirements.txt`,
  `pyproject.toml` or `package.json` asks for, without running code of the packages.
  Python packages that have to be compiled do not work. What is installed is shared by
  all rooms that ask for the same.
* The proposal lists under **Ran on this version** what ran on exactly the files
  that it contains, and how it ended. What ran before the last edit is not there.
  The agent chose these commands, so read them like any other part of its work.

These are programs of the server itself. It needs `python3` or `node` in `/usr/bin` and [gVisor](https://gvisor.dev), in which
programs talk to a kernel of their own and not to the server's. The [container](deploy.md) for
servers has all of them. Without gVisor agents run no programs.

### Keep programs running

Some work needs a program that stays, for example a web server that the agent
tests, or a database with test data. What the agent starts with `&` is there for its next command and for its next answer in the same workspace. With `machine ps` or
`machine kill` it looks after its programs. `machine` runs any program of the server beside
them. It belongs to the workspace like its files: a Run works on a copy, and when the Run
fails, the workspace keeps the programs as they were before. A helper that the agent hires
starts with a copy too, which is gone when the helper is done.

All programs of a room share one [limit of memory](desktop.md#limit-the-server-memory-of-a-room).
Files that they write outside the Memory count for it. At the limit, a program
that needs more is ended, and the agent is told. Programs go on after a restart of
the server, from where the last finished Run left them. They end when the owner takes the
programs from the room, when an admin stops programs, and with the workspace of the agent.
After an update of the server they may have to be started again.

### Choose an image

An image has the files that programs run with: a system with languages, compilers and tools. The operator of
the server [adds images](deploy.md#more-programs-for-rooms), and the owner of a room chooses one in **Room settings**.
**Standard** stands for the programs of the server. Another choice ends what still runs in the room. When the server no
longer has the image of a room, agents run nothing there until its owner chooses again.

The image **Development**, which comes with Simmis, has Python, Node.js, Clojure with Java, Babashka, and a C compiler. All
that is not in the list of **Programs** runs with `machine`, for example `machine gcc hello.c`.

For Clojure the agent keeps an [nREPL](https://nrepl.org) server of the project and evaluates in it with
[`clj-nrepl-eval`](https://github.com/bhauman/clojure-mcp-light), instead of starting Java for each command:

```bash
clojure -P -M:test:nrepl                             # get the libraries
clojure -J-Xmx1g -M:test:nrepl --port 7888 &
clj-nrepl-eval -p 7888 "(require 'my.shop :reload) (my.shop/total [1 2])"
```

* The alias `:nrepl` comes with the image. Like other programs, the REPL sees the files of the Memory as the
  agent has them, and a Run works with a copy of it. Nobody can connect to it from outside.
* Libraries from Maven Central and Clojars come through the server, which keeps them for all rooms. Those from Git need
  `github.com` as a [site that you name](#choose-what-programs-reach).
* Java needs memory. The tests of Simmis itself took 1.9 GB. An admin can
  [give a room more](desktop.md#limit-the-server-memory-of-a-room) than the usual 1 GB.

With **Studio**, enable **Python** and use `machine` from the directory of the project in the Memory.
For example, a Run can make a sound and a texture even with **What programs reach** set to **Nothing**.

```bash
machine ffmpeg -loglevel error -f lavfi -i sine=frequency=740:duration=0.2 -af afade=t=out:d=0.2 tone.wav
machine convert -size 128x64 gradient:teal-ivory -strip enamel.png
machine blender -b -t 2 --factory-startup --python-exit-code 1 --python make-parcel.py
```

The last line needs your own script. Have it export a self-contained GLB without Draco compression.
Keep the script next to the project. Put only the files a [scene](worlds.md) uses under its
`NAME.assets/` directory and declare each with `// @asset`. Test small exports first. Two Blender
threads still share the room's memory with every other program.

Studio also includes Blood 0.0.23, its standard library and Clang. In the shell, start in
the Memory directory. Create a package once, then repeat the checks after edits.

```bash
machine blood new workshop
cd workshop
machine blood check
machine blood test
machine blood run --dev
```

Edit `main.blood` to generate assets. Use `machine blood guide` for the installed language
and `machine blood guide std` for library signatures. Keep the source and `package.blood` in
the Memory. With the agent REPL, pass the package directory as `:dir` and
`["blood" "run" "--dev"]` as `:argv` to [check the generated files](#check-one-command).
Bring any additional libraries as project inputs. The Bloodshot film studio is a separate project.

### Check one command

In the agent REPL, inspect the selected image and the programs this room allows.
Use the project's Memory ID in place of `<id>`.

```clojure
(require '[simmis.machine :as machine] '[simmis.programs :as programs])
(machine/status)
(def result
  (programs/run {:dir "/memories/<id>"
                 :argv ["blender" "-b" "-t" "2" "--factory-startup"
                        "--python-exit-code" "1" "--python" "make-parcel.py"]
                 :inputs ["make-parcel.py"]
                 :outputs ["Delivery.assets/parcel.glb"]}))
(select-keys result [:status :exit :elapsed-ms :missing :unchanged :outputs])
```

`machine/status` returns nil when programs are unavailable. Its `:commands` are the
room's extra shell commands. Under `:image`, the operator can suggest executables
such as Blender. This list can be incomplete. The standard image has an empty ID
and no digest. The room's current memory and disk figures are in bytes when known.
Other agents share them. They do not measure one command's peak or cost.
An empty `:network` means offline. Check `:packages?` and `:hosts` in that map
before planning a download.

Start `:argv` with the executable. For example, to read a file inside the
machine, use `:argv ["cat" "/tmp/result"]`. In the shell the same command is
`machine cat /tmp/result`. `programs/run` adds the `machine` prefix for you and
passes each argument literally. Use the shell for pipelines and package installation.
The optional `:in` supplies text on standard input. Keep it with your recipe if
needed for replay. The result omits that text. An unavailable machine returns
`:unavailable`. Missing inputs return `:missing-input` before execution. Check `:exit`, `:out` and `:err`
even when files appeared. A nonzero exit gives `:failed`. A zero exit with absent
outputs gives `:missing-output`. A file in `:unchanged` might be from earlier work.
Even `:completed` needs a content check. An agent can change the files again.

`:elapsed-ms` measures the shell call, including any wait for the machine.
To time a larger operation, subtract two readings of `(machine/monotonic-ms)`
in the same server process. The clock returns nil when programs are unavailable.

The file lists select what to measure. The process still sees the project under
the usual permissions. For your own workflow use `programs/manifest` with a
directory and vector of relative paths, or `machine/fingerprint` on bytes you
already have. To read the composition use
`(require '[simmis.library :as lib]) (lib/source 'simmis.programs)`.

### Choose what programs reach

The owner of a room chooses this under **What programs reach** in **Room settings**. It
holds at once, also for programs that already run.

| Choice | What programs reach |
|---|---|
| **Nothing** | Nothing outside, and no packages. |
| **Packages from PyPI, npm, Maven Central and Clojars** | Packages, to read. This is how a room starts. |
| **Packages, and sites that you name** | Also sites such as `api.example.com`, or `*.example.com` for all below one. |
| **Any public site** | Every site on the internet, where an admin allows that under **People**. |

Programs connect by https, through the proxy that the usual
environment variables name. `pip`, `npm`, `git` and `curl` find it by themselves. Other
connections, for example to a database elsewhere, do not work. No choice leads to the
server or to its private network.

A program can send what it reads in the room to every site that it reaches, so name only
those that may have it. A Run works on copies of files and programs, but not of the
outside: what it sends there stays sent when it fails or its proposal is rejected.
Connections end when a program goes on in a copy, for example after a restart, and the
program has to connect again.

## Query snapshots from the agent REPL

In `clojure_eval` open each authorized Memory by its catalog ID. The
`:db` value is an immutable published snapshot. It excludes unpublished
workspace edits. Acquire a fresh value inside a later event handler to
observe changes. Inspect `(d/schema db)` and the returned `:fields` and
`:types` maps. Use one snapshot throughout a query. Each source has its
own commit and no join implies a shared transaction.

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

`(chat/db)` opens a snapshot of the room. The `post` rule selects
conversation posts. Raw message queries can also return internal prompts
and tool results, even after a Memory is detached. Run-scoped handles
expire when the Run ends.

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
