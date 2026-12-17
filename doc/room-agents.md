# Room agents · II.A and II.B

Open **My assistants** and write “Prepare a follow-up about callback times.”
Vár drafts a checklist. In **Room context → Add an agent**, add Ada with
handle `ada`, persona Reviewer and policy When mentioned. Send “Please @ada
check this plan.” Both Vár and Ada reply in the same thread. Change Ada to
Only via /ask and repeat. This time only Vár answers. Use
`/ask @ada check the plan` to request both again.

These are deterministic SCI examples. They read one post, have no tools,
wallet, model, stored conversation context or document grants and cannot
schedule reminders. A label describes what the template does. It grants
no authority to approve, publish, transfer funds or act for a human.

## Contract

- The supervisor gives each fictional account a stable private room and
  separate native Memory. Only its owner sees that directory entry. The
  team administrator cannot enter a colleague's private room. The demo's
  workspace membership gate still controls sign-in. A contributor can manage
  agents in their personal room and retains the contributor restrictions on
  file writes and evaluation. Personal rooms cannot be shared or reparented.
- The host seeds Vár (`@var`, secretary, always) once during provisioning.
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
`mention`, `manual`, `always`, `pause` or `remove` as `policy`.
Setting a response policy resumes a paused agent.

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

## Next boundary

II.C needs a governed Dvergr Run for each selected paid speaker, a durable
trigger and terminal receipt, admission and settlement, cancellation and
a deliberate public-reply rule. Release the team lock before provider I/O.
Keep provider session handles out of agent identity and portable room state.
Richer activity views, streaming, account preferences, provider switching
and delegation to external coding harnesses remain subsequent work.
