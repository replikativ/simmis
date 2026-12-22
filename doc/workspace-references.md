# Workspace references and Timelines

[Execution lifetimes, recurring work and Run ownership](execution-lifetimes.md)

This is the navigation contract for [S1–S9](simmis-spec.md), especially
human inspection and application evidence. A reference identifies the state
a pane asks to read. The viewer's current authority determines the answer.

## History sources

Open **Timelines** and choose a room and Memory. Its route remains
`?workspace=history`. The room selector lists the current directory.

**Overview** shares the authorized, bounded file-history window with
**Revisions**. The slider steps through the page by recorded commit time
and breaks ties by ID. Positions count revisions, not elapsed seconds.
The selected point is a commit ID, so a refresh cannot silently reinterpret
an index. Reset returns to the main head if present or the last point on an
older page. The current head is identified by the server's latest ID,
independent of dates. Open the selected revision to browse its immutable tree.
Open live Memory follows the current attachment.

Raised marks identify bases of open proposals on this page. An alternative
opens its frozen review. Rejected proposals stay accessible without entering
the publication history. A review whose outcome equals the selected revision
can link back to it even when the review did not create that commit. Only a
publication receipt establishes authorship. Commit and proposal pages advance
independently. **Revisions** shows the actual DAG, including merges.

This overview covers one Memory. It does not rewind a room, simulate future
states or imply a coordinated cut across Memories.


The following sources preserve their own order. Grouping by local calendar day
is a display aid. Two records with adjacent timestamps need not be related.

| Source | Order and scope | Follow |
| --- | --- | --- |
| Messages | Public transcript in reverse append order, 30 at a time | Anchored message, admitted parent, related proposal |
| Runs | Model requests in reverse admission order, 30 at a time, room administrators | Request, published reply, submitted changes |
| Changes | Reviewable submissions, grouped by submission date, including recent outcomes | Frozen comparison and exact published revision if adopted |
| Revisions | Pages of up to 100 commits reachable from the selected Memory’s main | Read-only tree, parents and matching authorized adoptions |
| Simulations · Team room | Saved warehouse scenarios, newest 20 first | Parent journal position and current decision |
| Simulations · Research studio | Recent 20 comparisons or a specific scorecard, room administrators | Parent comparison, installed simulation, particle ancestry and nested Runs |
| Intake | Existing Team room enquiry journal | Enquiry and its recorded decisions |

Changes uses the Proposals index, including all pending reviews and at most
24 recent decisions across visible rooms. Older decisions can fall outside
that window. Messages, Runs and revisions resolve their own links independently.
For a room administrator with current review access, the rows and the
`:model-run` receipt include `:changes` when matching proposals are available.
Each summary has paths and identifiers. Open `:workspace-review` for the diff,
the originating Run and its request and published reply when available.

A commit-creating adoption records its reverse link in the same transaction
as publication. On the trusted Memory database, with UUID input, the lookup is

~~~clojure
[:find ?review . :in $ ?commit
 :where [?save :file-save/published ?commit]
        [?save :file-save/id ?review]]
~~~

The room operation checks current review access before returning that link.
Rejection creates no commit. An approval that leaves main unchanged retains
its forward reference without taking credit for the existing commit. Older
commits have no backfill, so a missing link cannot rule out prior work.
A submission date is not the date of a decision. Runs describe the current
recorded outcome of a request, not its status at an arbitrary earlier instant.

Use Shift-click on a destination to open it alongside Timelines. A revision
tree has its own address, for example `memory.studio!revision:<uuid>`.
Following a file inside the tree carries the revision. Return to latest
opens the live destination. Context and room operations remain live.
The files are pinned, not the surrounding organization.

The browser observes one selected history source while Timelines is visible.
Clojure and MCP use the same operations. In Clojure, call
`ops/invoke!` with the authenticated host and actor followed by the operation
and arguments. For MCP use the corresponding `simmis_` name.

~~~clojure
(let [read! (partial ops/invoke! host actor)
      page (read! :message-history {:room "studio"})]
  (when-let [cursor (:older page)]
    (read! :message-history {:room "studio" :before cursor})))

;; A room admin may follow a Run to its detailed accounting receipt.
(let [read! (partial ops/invoke! host actor)
      row (first (:rows (read! :run-history {:room "studio"})))]
  (when row (read! :model-run {:room "studio" :run (:run row)})))

;; Obtain the Memory id and current generation from :rooms.
(ops/invoke! host actor :file-history
             {:room room-id :memory memory-id :generation generation})
~~~

A member only sees the public message projection. Run listings omit prompts,
tool inputs and private interpreter state. Resolve each review through the
same checks as Proposals. Recheck a Memory's current path and generation
before listing history or opening any revision. Changing or withdrawing the
attachment invalidates the old reference. Opening any source must be passive.

## C5 · Memory ancestry

The [graph layout](../desktop/src/is/simm/desktop/ancestry.cljc) uses the
parents on the selected Geschichte commits. Within a page, children precede their parents
even when timestamps tie or the log reaches a common base by a shorter
path. The graph keeps the log order among eligible rows. Each lane tracks
a specific pending parent. An earlier parent outside the 100-commit page
remains a link to its exact tree. Only a commit with no parents is a root.
Dates are labels on the graph. Grouping by calendar day could split an edge.

The same `simmis_file-history` request with room, Memory and attachment
generation can also return `:forks`. The room journal rebuilds an index
of human and agent submissions by Memory. Each read checks current review
access and returns up to 100 visible comparisons in reverse submission
order, independently of the recent decisions in Changes. A reader without
review access still sees authorized main history.

The desktop, MCP and Clojure share the same traversal. Pass either
`:older-commits` or `:older-proposals` back as `:page` with the same
room, Memory and generation. The other window stays in place. Use the
current result's `:page` to return to its position. Omit it for latest.

~~~clojure
(let [read-page #(ops/invoke! host actor :file-history %)
      page (read-page mount)]
  (when-let [older (:older-commits page)]
    (read-page (assoc mount :page older))))
~~~

The host fixes the starting commit and proposal list. It walks Geschichte
breadth first, carrying unconsumed parents and visited IDs across pages.
Dates never determine the order. Commit `:revision` identifies the pinned
head and `:latest` the current one. Review permissions, decisions and
staleness are evaluated again on each request. A cursor is neither a
durable citation nor an access grant. It is scoped to the actor and
attachment. The host keeps the 64 most recently used positions in memory.
A restart or eviction can return `:stale`. Restart navigation from latest.

A dashed row connects a frozen submission to its exact basis. Open the
comparison for the diff and originating request when present. The submitted
revision identifies private evidence. Only the base and published target
open public trees. A rejection never adds a parent or a commit. If the base
was empty or outside the page, the comparison appears separately. A rebase
retains the original basis and links to the actual published target.

This graph covers one attached Memory. It does not claim a simultaneous
cut across the room interpreter, other Memories, business state or clocks.

## Review navigation

Proposals owns both the queue and the comparison. A room, Run, Memory,
message or ancestry row links to the same room-scoped review ID. The room
in the address supplies the authorization scope. The desktop highlights
Proposals and omits the conversation, composer and context dock in that
pane. Other panes keep their selection, draft and dock settings.

The arrow returns to the queue. The room name opens the live conversation.
Source and revisions exposes request, reply and exact IDs when available.
View ancestry opens the attached Memory's graph. Discuss file starts a
draft in the live room with a reference to that file in the frozen review.
Only a separate send publishes a message. On an adopted file, open the
published revision even if main has advanced. See [review and publication
semantics](room-agents.md#cross-memory-provenance).

## Pane reference contract for Timelines

The alpha's [timeline](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/src/is/simm/uis/web/desktop/views/timelines.cljc)
shared one selection across the desktop. Give each pane its own reference.
The following describes the next resolution interface. Today only specific
destinations such as a revision and a submission have pinned reads.

### Resolve a selection

1. A pane supplies a scope and selector. Examples below use symbolic IDs.
   A time is an input to resolution. After resolution keep the exact IDs.
2. The server authenticates the viewer and resolves accessible components
   through the same operation for Clojure, MCP and desktop. The viewer
   declares the components the view needs. An unauthorized component must
   not reveal a sibling, a label, a count or an existence check.
3. Return a read-only basis for pinned reads. Record how it was obtained.
   A coordinated cut requires evidence that every requested component
   belonged to it. Independent observations form a reconstruction, even
   if their wall timestamps agree. Mark a missing required component
   unavailable and suppress any aggregate that depends on it.
4. The projection reads only those versions. Resolve live separately for
   an explicit comparison. A live update may change the comparison or
   staleness indicator without moving the pinned side. To synchronize
   panes, copy one resolved basis into each and reauthorize every read.
   A late response for an earlier selection cannot replace the current one.

~~~clojure
;; Selectors within an authenticated organization and room
{:kind :live}
{:kind :historical :as-of instant}
{:kind :historical :memory memory :generation generation :revision commit}
{:kind :proposed :review review}
{:kind :simulation :experiment study :trajectory sample :tick tick}

;; Example resolved historical read across independent sources
{:scope {:organization org :room room}
 :view {:kind :historical :as-of instant}
 :coverage :reconstruction
 :basis {:memories {memory {:generation generation :revision commit}}
         :application {:db-commit database :tx tx :program version}}}
~~~

A durable link names the resolved cut or its immutable components. A
relative request such as latest or a date lookup must be labeled as such.
Keep the Datahike database identity and commit with any transaction cutoff.
A transaction number alone has no meaning across databases. A Geschichte
revision pins a file tree. Resolving an earlier room also needs the recorded
attachment set and generations at that time. If only today's mounts are
known, offer file history and leave the historical room unavailable.

### Datahike and Dvergr boundaries

Use the existing review, commit, journal and experiment identities. Keep
the reference as a value over these sources. New timeline indexes must
be rebuildable from the source records. The existing reverse lookup above
answers which review published a commit. To find sibling submissions use
the authorized Run's `:changes` and resolve each review independently.
Do not infer siblings by joining timestamps or using a shared commit ID.

For example, a Run submits edits to Memories A and B. A is adopted, B
is rejected, then A advances. The Run still links to both authorized
comparisons. Only A has a publication edge. Selecting that adoption opens
A at its published commit. Selecting the Run cannot supply a simultaneous
room snapshot. Its [execution checkpoint](room-agents.md) can have expired
and its private physical bases cannot stand in for published revisions.
A retained diff still supports a comparison after fork cleanup. Only offer
a full branch preview if its complete referenced state is available.

Keep immutable evidence caches scoped to the authenticated viewer, authority
generation, component identity, attachment generation and resolved basis.
On revocation invalidate the affected projections and cancel subscriptions.
A restored tab, deep link or pinned comparison always rechecks access.
Reading a reference never restores an interpreter or executes source.
Adopting from review is a separate live command with fresh authorization,
the frozen review ID and publication preconditions.

### What each view means

| Kind | Meaning | Boundary |
| --- | --- | --- |
| Live | Latest admitted state | The normal command path validates its basis at execution |
| Historical | Recorded state at an exact cut or labeled reconstruction | Missing components remain unavailable |
| Proposed | A frozen change compared with its declared base | Adoption rechecks the live target and reviewer authority |
| Simulated | A model's outcome given named inputs and a simulated clock | Effects use isolated handlers and a separate resource grant |

Record three times independently when available. Transaction time says
when we learned something. Business validity says when it applied. Simulation
time says when a scenario predicts it. An as-of request must record the
resolved basis for each source. Without a coordinated checkpoint, describe
a collection of reads as a reconstruction. Never silently substitute live data.
A pinned database alone does not capture interpreter state. See the
[savepoint contract](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/savepoint-contract.md) and [archive limits](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/room-history.md).

The temporal rail orders actual events by recorded time within a source.
Render eligible proposals alongside the present and mark blocked or stale
ones explicitly. Keep rejected alternatives reachable from their bases.
A schedule names an intended firing time. Its actual invocation gets a
separate Run only when triggered. A schedule and a rejection are event
records, not additional workspace selectors.

A historical timeline can have a time selector. Alternative futures are
discrete branches with independent clocks. Show the common base and the
assumptions that differ. Compare a proposal to its base, and separately
show how main has changed. Display aggregate distributions first for a large
experiment. Inspect individual trajectories on demand. Preserve distinct
edges for replies, Run containment, file ancestry, proposal adoption,
simulation derivation and resampling. A decision records what was chosen.
Only confirmed external receipts establish what happened outside Simmis.

## Reading the two simulation examples

**Team room** records a hypothetical weekly budget and demand scenario.
The zero line represents each plan’s own reference budget. Every interval
on a page uses the same euro scale. The median and the 5th and 95th
percentiles come from the stored differences over synthetic demand draws.
A parent identifies a prior choice, which can have a different baseline.
A review has its own journal position. It neither spends the budget nor
turns a forecast into an observation. Earlier pages use a count of preceding
submissions, so later submissions and decisions cannot shift their boundary.

**Research studio** records the date of a comparison. The horizontal axis
inside it advances by grading case. Select a final particle to trace its
parents back to the original sample. The UI numbers particles from one.
Foerster stores zero-based child-to-parent indices, with identity on steps
without resampling. The distinct origins count measures how many initial
lineages survive. The archive stores final policy counts and does not identify
the policy of an individual slot. Missing ancestry leaves the actual case
results available. Expand the results to inspect the parent and child Run IDs
and their settlement. An installed worker is still confined to the simulation.

~~~clojure
(let [read! (partial ops/invoke! host actor)
      page (read! :experiment-history {})]
  (when-let [before (:older page)]
    (read! :experiment-history {:before before})))

(let [read! (partial ops/invoke! host actor)
      card (read! :scorecard {:room "studio"})]
  (when-let [parent (get-in card [:report :policy :parent])]
    (read! :scorecard {:room "studio" :id parent})))
~~~

These are passive reads of retained evidence. Neither example records
external outcomes, a future calendar or restorable interpreter snapshots.
No navigation starts a Run or replays a Dvergr checkpoint. A future
observed-outcome comparison needs an explicit recorded link to an observation
with the same metric, units, population and measurement window.

## Applications and the next verification

The shell owns destinations, subscriptions, authority, resource grants,
reviews and visible indicators of non-live state. Applications supply schemas,
room programs, evidence projections and views. An agent can propose a view
in a fork. Installing it requires separate approval. A pane cannot grant
access, dispatch external work, join a call or start screen capture by opening.
Expose the same domain operations to Clojure and MCP without requiring a UI.

Intake and Campaigns remain bundled examples. Extract each only after a
second installation can register a perspective and render at an explicit
basis without changing the shell. Start with intake under two staffing
assumptions. Compare simulated waiting time, escalation and cost against
a pinned baseline. Inspect a trajectory, adopt the reviewed workflow only,
then compare the forecasts with independently observed results. Preserve a
rejected alternative through live fork cleanup. Repeat after withdrawing
access to an input. No historical or simulated action may send mail or
consume live dispatch authority.
