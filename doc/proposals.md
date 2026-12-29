# Proposals

A proposal is a branch of a Memory that waits for somebody to accept it. People
push branches with [Git](git.md) or propose a [draft](#drafts). When an
agent has changed files in a Memory, its Run ends with a commit on a branch,
such as `mira/opening-hours`. All of them look the same in **Proposals**.
If you can't decide about that Memory yourself, what an agent changed for you is
a draft first.

## Drafts

In a Memory, open **Branch · main** and choose **Start a draft**. You see the
same pages, tables and files as before, with a band at the top. What you save
there goes into the draft, and the Memory stays as it is. That holds for
everything: text, forms, workbooks, uploads, and new, moved or deleted files.
Actions, saved tables and running cells are not part of a draft yet.

You can also edit a page or another text file first and then choose **Save in a
draft**. If you have drafts in this Memory already, choose one to add the text to
it, or **New draft**. The page then goes on in the draft. Whoever may only propose
changes to a Memory begins a draft with the first thing that they save.

A draft shows the Memory as it is now, with your changes in it. If the Memory
changes the same lines meanwhile, the band names those files. You see what the
draft says, and can open what the Memory says beside it. Change the text if both
should count, and then choose **Keep what the draft says**. Until then nobody can
accept it. Types and properties that both added are combined.

A draft is read by the same people as the proposal that it can become: you and
those who can change the Memory. The room hears nothing until somebody writes
in the draft's thread. There you can ask an agent to continue it. It
makes the next version, and the draft stays a draft. You can go on editing while
the agent works. If you both changed the same lines, its version becomes a
second draft, so that nothing is lost.

An agent keeps what different people asked for apart: your next request goes on
with your draft, and not with somebody else's proposal. If its change contains
something that it made for somebody else, the draft says that it builds on that.

**Compare or propose** in the band opens the page of the draft with everything
that it changes. You also find it in **Proposals** under **Drafts**.

* **Propose** asks for a decision, under the title that you give it. Checks
  that the Memory requires run now.
* **Discard** closes the draft. It can still be read.

## Open the files of a proposal

A proposal has pages like a draft. Choose it under **Branch · main**, or **Open its
files** on its own page, and you see the whole Memory as it would be with it. The
address of such a page keeps the proposal and the path, and always shows the last
version. To see an older one, choose its button on the page of the proposal and
compare. A scene runs as it was saved last, with a history of its own.

What its author, or somebody who can decide, saves there becomes the next version.
What others save becomes a draft of their own that builds on it. It has its own
thread and needs the original accepted first. If somebody saved in the
proposal while you typed, the page says so and your text stays. None of this
writes `main`. A shared Git branch is visible to everyone who reads the Memory.

MCP clients do the same: `simmis_files`, `simmis_save-file` and the other commands
for files take the `id` of a proposal as `proposal`, or `new` to begin a draft.

## Review

The page of a proposal shows who made it, its commits and versions, the files
that it changes, and whether it can be merged with the Memory as it is now.
Under **changed files**, select a filename to open it or **Compare** to jump
to its changes. **Open proposed file** also appears beside each surviving file
of the last version.

* **Accept** merges the branch and keeps its commits. The merge names the
  proposal.
* **Reject** closes it. The branch and all versions stay readable.
* **Withdraw** is for whoever made it, or asked an agent to.

For a changed model or scene, choose a version and **Playtest** to run it
together in a room before deciding. [Playtests](worlds.md#copies-and-proposals)
have separate histories for each version. Only the files go into the Memory
when you accept.

For each file the page names what changed in it: functions, sections of a
document, cells, properties. **Used elsewhere** lists what the rest of the Memory
has that uses these, and first what still uses something that the proposal
removes. See [what uses this?](code.md) for how that is found.

**Checks** lists what was [found in the Clojure code](code.md#what-checks-find) of the
proposal and is not in `main`. By default these findings are advice. A Memory can
[require tests or static checks](code.md#combining-checks-and-requesting-repairs).
The page shows the latest version against the current Memory and a history for the
selected version. The server checks the merge again when you accept from any client.

[Machine checks](code.md#python-and-nodejs-checks) run in disposable machines.
Opening the review never runs them. A pending check will run when you accept.

If the agent [ran programs](room-agents.md#let-agents-run-python-or-nodejs) on
exactly these files, for example the tests, the page lists them with their
result.

A decision applies to the version you see. If there is a new one meanwhile,
Simmis asks you to look at that first. If the Memory changed in other places,
nothing has to be done. If both changed the same lines, the page says where.
Then open its files and settle that [as in a draft](#drafts), ask the agent for a
new version, or merge `main` into the branch yourself.

Whoever may change the Memory may decide. Proposals of agents and those that
began as drafts can only be read by them and by the person who made or asked for it.
Branches that people pushed can be read by everyone who can read the Memory.

## Discuss and ask for changes

Each proposal has a thread in a room: the room where it was made, or the one
that the Memory came with. A top-level request that creates one new proposal
starts its thread. Otherwise the first comment can start the thread.

An agent can continue an open proposal in the same Memory across Runs.
For example, you ask for a map, then ask the same agent in a new conversation
to add a source note. The note can become part of the map proposal. Its thread
stays with the map. Check all the changed files before accepting. Use **Build
on this** when you want a separate decision on work that depends on the map.

* **Comment** posts to the thread. It never starts an agent, even if you
  mention one.
* **Request changes** gives your feedback to an agent, which starts from the
  files of the last version. What it changes is the next version. If somebody
  pushed or decided meanwhile, it becomes a proposal of its own, so that nothing
  is lost. If the agent changes nothing, the proposal stays as it is.
* **Build on this** asks for a separate proposal on top of this one. It shows
  only what it adds, and has to wait until the first one is accepted.

The last two are for the owner of the room, whose credit they use. They are
offered for proposals made in Simmis, not for branches that people pushed. A
model marked “once” is used for this request only. In the thread, a message that
begins with the name of an agent, such as `@mira cite the original invoice`,
also asks for the next version if the composer says **Request changes**.

When you choose **Request changes**, the agent also gets the latest available failure
report for that version and Memory. Test output is untrusted. A failure by itself never
starts a paid Run.

The agent gets your request, the paths, the thread and the
[latest of the room's conversation](room-agents.md#what-an-assistant-knows-of-the-conversation).
These can include messages that were only posted to the room.

## Threads

Select a reply count or the thread icon of a message to read and respond beside
the room. A thread is an ordinary tab with its own scroll position and draft.
Opening another one reuses the column. Narrow windows open it in the current
column. Search, history and the room database have all messages. More than 50
replies are shown as 50+.

What you say in the room begins a thread of its own, and an answer stands below
its question. The reply count appears when there is more in the thread than that.

For a question that is not about a proposal, mention an agent in a thread. In
**My assistants** you need no mention. In the thread of a proposal you always do,
because a request there asks for a new version. MCP
clients pass `thread` to `simmis_ask-model` for this, and `review` with the id of
a proposal for a new version of it.
