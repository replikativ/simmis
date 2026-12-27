# Specification

What Simmis promises, as short rules that code, tests and reviews can refer to by number.
The [guides](README.md) explain how to use it.

* A rule without a mark holds today. It names a test, or the code where there is none.
* **Planned** is agreed and not on `main`. A guide must not describe it as if it were.
* What is not decided is under [Open](#open).

A change that breaks a rule changes this page in the same pull request. How rooms, Runs and
budgets work inside is specified by [Dvergr](https://github.com/replikativ/dvergr/blob/main/doc/spec-v2.md).

## Words

| Word | Meaning |
|---|---|
| Instance | One running Simmis with its people, rooms and admins. The guides call these people its organization. |
| Room | People, agents and a conversation, with one owner |
| Memory | Versioned files, with one owner. Rooms can attach it. |
| Proposal | A branch of a Memory that waits for a decision |
| Run | A limited piece of work of an agent, done in a copy |
| Model, simulation | The rules, and one running history of them |
| Credit, book | What pays for agents, and the business accounts of a Memory |

## Rights

* **R1** One function, `organization/can?`, says who may do what. It denies what it does not know.
  `organization_test/every-principal-action-and-resource`
* **R2** Admins manage people. This gives them no way into a room or Memory.
  `organization_test/admins-cannot-reach-private-content`
* **R3** One reaches a Memory by owning it, or in a room that has it attached to read, to
  propose or to write. If there are several ways, all of them count.
  `organization_test/sharing-a-memory-through-a-room`
* **R4** When access ends, it ends at once, also for work that has begun.
  `organization_test/admitted-work-stops-when-access-changes`
* **R5** An agent that works for somebody reads no Memory that this person may not read.
  `organization_test/agent-authority-follows-both-people`

## Decisions

* **D1** An agent does not change a Memory itself. It proposes, and a person decides.
  `git_server_test/an-agents-branch`
* **D2** Whoever may change a Memory decides about its proposals: its owner, the owner of the
  room that it came with, and everybody in a room that has it attached to write. They may
  also accept what they proposed themselves. `organization/memory-rights`
* **D3** A decision holds for the version that was shown, and only once. If there is a newer
  version, one has to look at that first. `git_server_test/two-people-with-git-alone`
* **D4 Planned** One function answers "Is this decided, and if not, what is missing?".
  Proposals and actions both ask it. At first it knows only D2.
* **D5 Planned** A room can write down how it decides: who has to agree to which kind of change,
  up to which amount, and who may object until when. Without this, D2 holds.
* **D6 Planned** Agents may explain these rules and say what is missing. Only the server counts
  and applies them. No agent agrees or objects in the name of a person.
* **D7 Planned** The rules name what it takes to change them. They cannot be changed like
  another page.
* **D8 Planned** Three questions stay apart: how people and rooms are related (R1), whether
  something is decided (D4), and whether there is money for it (M1). A library for relationships
  such as [EACL](https://github.com/theronic/eacl) can take over the first behind `can?`, once
  rules need more than members and owners.

## Rooms in rooms

* **N1** Placing a room under another one only groups them. It gives no access in either
  direction. Whoever cannot read the outer room does not see that there is one.
  `organization_test/names-grouping-and-defaults`
* **N2 Planned** An organization, a department or a working group is a room, with other rooms in
  it. The outer room can set limits for the inner ones. An inner room can be stricter, never looser.
* **N3 Planned** The outer room cannot read the inner ones. An inner room can allow that, and
  everybody in it sees that it did.
* **N4 Planned** Both owners have to agree before a room belongs to another one in this sense.
  Rooms that are only grouped today do not become part of anything by themselves.
* **N5** Dvergr has rooms in rooms too, such as the copies in which agents work, and there an agent
  may act on the rooms below its own. Simmis never passes on the grouping of N1 as that.

## Types and actions

* **C1** `Schema/managed.edn` is the only place that defines types. A page can have several.
  `crm_test/one-logical-definition`, `crm_test/two-roles-one-person`
* **C2 Planned** An action states in one sentence what it does and computes the changes. The
  server checks them against the types and makes all of them or none.
* **C3 Planned** An agent asks before each action, unless the owner of the room allowed that
  action there. This ends when the action or the owner changes, and never allows more than D2 or
  D5 do.
* **C4 Planned** What costs money or leaves Simmis always asks, unless a person allowed it with a
  limit, which the server counts.
* **C5 Planned** A yes holds for what was shown. If the same action would now do something else, it
  shows that and asks again. This includes the actions of a plan that is accepted later.
* **C6 Planned** A draft is a proposal before it is proposed, the same for people and agents. In a
  draft that a person began, only a person proposes.

## Money

* **M1** Credit is moved and held, never copied, and cannot go below zero. A crash loses none.
  `credit_test/every-coin-is-somewhere`, `credit_test/a-crash-loses-no-money`
* **M2** The owner of a room pays for its agents, and can set a limit for each month.
  `allowance/funds`
* **M3** Admins see how much of an allowance was used, and not in which rooms.
  `credit_test/an-allowance-pays-before-own-credit`
* **M4** An entry in a book never changes. It can be reversed by a second one. Agents read a
  book and cannot post. `books_test/a-memory-keeps-its-book`,
  `memory_tools_test/an-agent-reads-the-book-of-a-memory-and-cannot-post`
* **M5** Credit and books are separate.
* **M6 Planned** An agent can ask to post an entry, as an action under C4.

## Simulations

* **S1** What somebody does is on disk before anybody sees what comes of it.
  `worlds_test/a-killed-server-loses-nothing-that-was-confirmed`
* **S2** A copy shares the past with its original and nothing after. It goes on exactly as the
  original would. `store_test/a-copy-shares-the-past-and-nothing-after`,
  `worlds_test/a-copy-goes-on-exactly-like-the-one-that-was-tried`
* **S3** Other rules, another room or another Memory make another simulation. `worlds/join!`
* **S4 Planned** Copies are never merged. The decisions made in one can be taken out as a proposal.

## Open

* Who may say that somebody is affected and can object (D5), and how a refusal is shown.
* What people in an inner room see of limits (N2) if they cannot read the outer room (N1).
* How a room leaves another one (N4), and what happens to the limits then.
* Whether people can vote, and pass on their vote. If so, that would never change rights by itself.
* The word *organization*: today it means the whole instance, in N2 a room.
* Who counts as one person, when rooms of several instances decide together.

## Proofs

[Model checks](../formal/README.md) cover when a client may show data, when work is admitted, and
adopting a note that was drafted beside a Memory. They do not cover accepting a proposal (D3),
credit (M1) or simulations. Those are tested.
