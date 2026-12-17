# Linking a Memory, a conversation and the evidence

Discussion draft for [navigation](navigation.md). The first two sections
describe the current implementation. The proposed contract needs agreement
before changing the file format. No automatic vault conversion is enabled.

## Two examples you can run

From `runtime`, run `clojure -M:examples -m is.simm.desktop.navigation-probe`
for the proposed directory relations, or
`clojure -M:examples -m is.simm.desktop.link-probe` for real file publication
and Datahike queries. Both create disposable fixtures. The second uses the
production writer, parser, index, move command and historical reads.

The first example projects the existing authorized Clojure catalog. In
one viewer's database, a room, a Memory and a mount are separate entities.
A direct owner route uses `:owned/memory` and `:owned/generation` without
a synthetic room. The same Memory may have both kinds of route. A parent
edge orders navigation and grants no rights. The real catalog is currently
journaled, not stored as these individual relations.

In the second example, Review.md cites the same group twice. Only the
first occurrence carries a path. Both have display labels. The group is
moved from Research/Method.md to Research/Results.md. Review.md is untouched.

```clojure
;; In a trusted host with an admitted Memory connection.
(require '[datahike.api :as d]
         '[is.simm.desktop.knowledge :as kg]
         '[is.simm.desktop.link-probe :as probe])

;; Ordered children of a group. :kg/parent contains a UUID, not a db eid.
(sort-by first (d/q probe/children @conn probe/target))

;; Find occurrences of explicit links and join to their destination.
(d/q '[:find ?file ?offset ?label ?current
       :in $ ?id
       :where [?link :kg/destination ?id]
              [?link :kg/file ?file] [?link :kg/from ?offset] [?link :kg/label ?label]
              [?target :kg/id ?id] [?target :kg/explicit true]
              [?target :kg/file ?current]]
     @conn probe/target)

;; Same join at the commit from before the move. Never substitute HEAD.
(d/q probe/incoming (kg/at @conn prior) probe/target)
```

The two occurrences were at UTF-16 offsets 118 and 185 in Review.md.
The historical join returned Research/Method.md for both. The current join
returned Research/Results.md for both. The fixture includes one explicit
source group, so `probe/incoming` can require `:kg/group`. Omit that clause
for ordinary paragraphs. A join requiring the target drops missing targets.
To diagnose dangling references, query occurrences first, then resolve the
distinct destinations at the same cut. Do not remove an unresolved edge.

```clojure
;; Candidate path backlinks, including headings and unresolved fragments.
(d/q '[:find ?file ?from ?kind
       :in $ ?spelling
       :where [?e :kg/target ?spelling] [?e :kg/file ?file]
              [?e :kg/from ?from] [?e :kg/kind ?kind]]
     @conn "Research/Method")

;; Find explicit groups declaring a given type and property.
(d/q '[:find ?id ?path
       :in $ ?type ?field
       :where [?g :kg/kind :group] [?g :kg/id ?id] [?g :kg/file ?path]
              [?g :kg/types ?type] [?g :kg/properties ?field]]
     @conn type-uuid property-uuid)
```

These are different questions. The first query uses spelling, so a stale
path hint may still match. For resolved file backlinks use `files/backlinks`.
The last query checks declarations only. Their values are currently serialized
in `:kg/declarations`. Trusted managed rows have indexed schema bindings.
A future block-value index should emit typed, validated facts in a separate
annotation relation and preserve the declaring field UUID, scope and cut.

## What an Obsidian user can expect today

| Input | Simmis behavior |
|---|---|
| `[[Research/Method\|procedure]]` | Root-relative page path, optional .md, display text preserved |
| `[[Method]]` when only Research/Method.md exists | Unresolved, no shortest-name search |
| `aliases: [Counting]` | YAML preserved. No alias suggestions or matching by that name |
| `[[Research/Method#Measure]]` | Page resolves. Heading fragment is recorded without validating or focusing the heading |
| `[[Research/Method#^sample]]` | Page resolves. An Obsidian caret anchor is not a Simmis group |
| `[[#^UUID]]` | Simmis resolves a canonical explicit UUID Memory-wide. Obsidian's pathless notation is local to the note |
| `![[Research/Method]]` | Embed occurrence indexed. No transclusion |
| `[regular](Research/Method.md)` | Parsed as Markdown but absent from the wiki occurrence index |
| Inline code containing a wiki example | No link occurrence |
| Nested `simmis.blocks` YAML | Preserved in source. No native nested property form in Obsidian |

See Obsidian's [internal links](https://obsidian.md/help/links),
[aliases](https://obsidian.md/help/aliases) and
[properties](https://obsidian.md/help/properties). These checks exercised
Simmis only. A round trip through the Obsidian application, sync and Git
remains a separate release test.

## Proposed rules for shared vaults

1. **Keep three things distinct.** Preserve the source occurrence and exact
   spelling. Resolve to a scoped resource ID and optional anchor. Select a
   current or immutable revision separately. Neither a label nor a filename
   proves identity. Local entity IDs never cross databases.
2. **Use one portable anchor for a simple block.** Prefer a caret plus a
   canonical UUID on a paragraph or list item. Put it on a separate line
   for a supported structured block. Write a path-qualified link such as
   `[[Research/Method#^32611f82-a953-48b3-9e13-c5f8e487f32e|counting method]]`.
   Never assign IDs just by reading. Reserve paired markers for multi-node
   and nested groups that have no exact portable equivalent. Never claim two
   independent IDs for the same thing. Only enable the new syntax once both
   parser and writer handle it.
3. **Respect local scope.** A short external anchor such as `^sample` is
   keyed by page and anchor. The same spelling on another page is legal.
   A pathless Obsidian link starts on the current page. A previously bound
   Simmis UUID can follow a move within its Memory. On first import do not
   bind an unrelated UUID solely because its string looks like one. Preserve
   ambiguous, missing and unsupported occurrences for explicit repair.
4. **Handle moves as edits to the graph and files.** Use the reverse index
   to find affected source spans. For a managed move update the source,
   destination, portable inbound links, metadata and derived facts in one
   expected-head publication. Preserve labels, literal examples and unrelated
   bytes. If any source cannot be changed, refuse a promised portable move
   or offer a reviewed repair. No whole-vault rewrite on open. A Git change
   outside Simmis is an import requiring reconciliation. Refuse duplicate
   identity claims. Copies require new IDs and remapped internal references.
5. **Separate business facts from imported text.** Keep ordinary page
   properties flat for interchange. Resolve typed annotations through a
   versioned vocabulary. A person mentioned in a note is not automatically
   a customer. An agent copying a customer link gains no authority.
6. **Make cross-store references explicit.** A room message, thread,
   execution receipt or workflow Run has a scoped destination outside a
   vault. Use a regular Markdown link to an admitted application route with a
   readable label. Include stable organization, room and target IDs. A Memory
   citation additionally identifies the branch and optional commit or block.
   Keep grant generations on the route used to access the target and recheck
   them. Never include tokens. A personal pane number belongs in workspace
   state only. Resolve the target in its owning store, then fetch a bounded
   window. Do not expose a private execution to another reader.
7. **Citations and provenance have different writers.** A pasted link is an
   assertion by its author. A host receipt can establish that a particular
   Run read a given revision or published a change. Index these separately.
   For a reverse lookup reauthorize both endpoints and use each owner's
   cursor. A new message can change backlinks without a new Memory commit.

Before implementation, test two identical basenames, two pages with the same
short anchor, an ambiguous alias, a stale path now occupied by a different
file, a copied UUID, a Git rename, nested groups, a read-only inbound link,
a message outside the current window and withdrawal during a pending jump.
