# Proposal review in a room

This is about proposals that agents make in a room. Branches that people push
are reviewed in the same place. See [Git](git.md).

A proposal is a review conversation about a change to one attached Memory.
The first submission identifies the proposal. Each subsequent submission
has its own cut, Run and decision identity. A Run may finish without
submitting anything. Discussion alone never advances the branch.

* A new top-level agent request with a single submission uses the
  request's existing Dvergr thread. The original answer carries the
  current proposal card. Dvergr preserves the request as the root when
  replying, so this also keeps the original question in context.
  Submissions made in an existing thread, multi-Memory submissions,
  background maintenance and imported recordings get separate review
  threads on first discussion. A generic root avoids disclosing file
  contents or private evaluation results. Following a link to a cut
  still requires current review rights. Feedback is visible to the room.
* A proposal changes up to 40 files with 256 Ki characters of text, before
  and after together. Above that nothing is submitted. The files stay in
  the agent's workspace until Simmis restarts, and the chat says so under
  the answer.
* A request for changes explicitly targets one immutable submission and
  assignment. It uses the normal model admission, command identity, ledger
  and Run. A fresh workspace starts with the submitted files. The selected
  agent can read them even if the original interpreter has been retired.
  Only the selected Memory contributes to the resulting review. Failure
  or no edits leaves the submitted version open. An accepted request is
  not an approval. A replacement supersedes its predecessor for decisions.
* A stacked change is a separate proposal and thread. Its diff starts at
  the named parent submission and contains only further edits. Adoption
  waits for that exact parent to be adopted. A rejected or superseded
  parent requires explicit reconsideration. Rebase onto the reviewed
  Memory head still checks every affected path and graph constraint.
* Evaluation dependencies alone never create ancestry. Scores remain
  attached to the exact tasks and runs evaluated. Editing a task does
  not transfer a passing result or activate a new automation.

The graph records logical ancestry of immutable cuts. Temporary Geschichte
overlays can be discarded. Resuming applies retained bytes only after
checking the destination, without restoring a previous process or wallet.

## Using the thread

Select a reply count or the message's thread icon to read and respond
beside the room. The thread is an ordinary pinnable tab with its own
message window, scroll position and draft. Opening another thread reuses
the side stack. Narrow windows open a tab in the current stack. The
desktop folds replies only while the root is visible in the loaded page.
Following a message link shows the full window so the target remains
reachable. Search, history and the room database retain the full transcript.
A reply count above 50 is displayed as 50+.

For a review you can access, **Comment** posts feedback without hiring an
agent, even if you mention one. **Request changes** sends the feedback to
the selected assignment and spends the room owner’s credit. A model marked
“once” applies only to that Run. In the open thread an initial address
such as `@mira cite the original invoice` has the same revision semantics
when the composer says **Request changes**. Ordinary replies are discussion.
The review shows recent replies and links to the full thread. The agent
receives the request, target paths and thread ID. A focused request
quotes the public root and up to five recent replies, with up to 480
characters per excerpt, subject to the model input budget. These posts
can include earlier post-only messages. Pinned message IDs and the
content digest are rechecked before dispatch. Other room messages remain
queryable under existing access. No thread owns a wallet or interpreter.

For an ordinary conversation, send an explicitly addressed request to
a configured agent. MCP clients supply `thread` instead of `review` to
`simmis_ask-model` for this operation. This starts a focused Run without
resuming a proposal. Passing `review` explicitly instead identifies the
exact revision to seed into a fresh fork.

Choose **Build on this** when both changes should be independently
reviewable. The request and answer stay in the parent conversation.
Discussion of the resulting child opens its own thread. If A is revised
to A2, a child of A cannot silently move to A2. Reject the blocked child
and build again on A2. The implementation supports one target Memory
per request and up to 15 open ancestors. It does not perform automatic
restacking or preserve a live REPL across revision requests.
