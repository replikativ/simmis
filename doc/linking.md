# Querying links and revisions

From `examples/` run `clojure -M -m is.simm.desktop.link-probe`.
The [example](../examples/src/is/simm/desktop/link_probe.clj) uses
a disposable Memory. The Clojure excerpts below assume its connection
and identifiers. For the host operations see [MCP and Clojure](mcp.md).

## Share a link

Use **Attach file** in chat to pin a Memory revision. A message’s copy
action produces Markdown such as
`[Message](simmis:message/team/00000000-0000-0000-0000-000000000001)`.
Use the actual message ID from the room. Copying a link grants no access.
For a live page reference use `[[Research/Method|method]]` in a note.

The same works in chat, for any file. `[[Documents/Refusal letter.pdf|letter]]`
is a file of the room's own Memory and `[[/memories/<id>/Team/Rates]]` one of
another attached Memory, the paths agents use. Link a note without its `.md`.
In an agent's answer, a file it has just proposed opens the proposal until
that is decided. Afterwards the link opens the file.
See [editing](memory.md) to mark a group before moving it.

## Find backlinks

In the example, Review.md cites the same group twice. Both occurrences carry
paths and display labels. The group is moved from Research/Method.md to
Research/Results.md. Both paths in Review.md change in the same publication.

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
returned Research/Results.md for both, at offsets 118 and 189. The fixture includes one explicit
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

## Reopen the evidence at a publication

A Memory has a single published Geschichte branch. Each publication writes the
new Git tree reference and a unique `:kg/cut` with the Markdown index in one
Datahike transaction. The datom's transaction ID selects a complete
`d/as-of` database. A Datahike commit UUID names a database snapshot, which
can also contain private staging work. It is distinct from the Geschichte
revision UUID and from a numeric Datahike transaction ID.

`simmis_knowledge` and `simmis_files` accept at most one temporal selector.
Omit all three for live navigation. Pass the current Memory ID, generation
and authorized room as usual. These examples use the Clojure request maps
for the same operations exposed over MCP.

```clojure
;; route comes from the viewer's admitted directory.
(ops/invoke! host actor :knowledge
             (assoc route :identity (str block) :as-of 1797508800000))

;; A trusted host may record (d/commit-id @conn) with a receipt.
(def evidence (ops/invoke! host actor :knowledge
                           (assoc route :identity (str block) :db-commit (str commit-id))))
(ops/invoke! host actor :files
             (assoc route :locate (str block) :revision (:revision evidence)))
```

* `:revision` pins a Geschichte publication. Use the returned revision for
  repeat reads, citations and comparisons. A browser block citation includes
  this revision, the block UUID and a human-readable path hint.
* `:db-commit` follows the published branch head in that retained Datahike
  snapshot, then resolves the corresponding cut in this Memory. A missing
  snapshot or unpublished head fails closed.
* `:as-of` is an inclusive Unix timestamp in **milliseconds**. Choose the
  greatest publication transaction ID whose Datahike transaction instant is
  at or before that time. This currently examines publication metadata.
  It does not parse page bodies. Resolve once and pin the result.
* `:knowledge` returns `:published-at` and `:publication-tx` for diagnostics.
  These values have meaning in this store only. Use separate pins for other
  Memories, the conversation and the workflow ledger. Authorization is
  always evaluated now. A citation cannot restore a revoked grant.

## Typed block facts

The property command validates the roles, values and references against
the installed vocabulary. Each validated value gets a separate fact.
A move retains these facts by block UUID. A raw edit to the declarations
invalidates them. Raw YAML imports do not assert trusted CRM data.

```clojure
(def values
  '[:find ?block ?path ?value
    :in $ ?field
    :where [?a :annotation/field ?field]
           [?a :annotation/text ?value]
           [?a :annotation/block ?block]
           [?b :kg/id ?block] [?b :kg/file ?path]])
(d/q values (kg/at @conn prior) field-uuid)
```

Use `:annotation/integer` for whole numbers and `:annotation/ref` for a referenced
entity UUID. Decimals, dates and yes/no are found as text, for example `12.50`,
`2027-01-31` and `true`. Join the latter to `:simmis.row/id` in the same cut.

## Trace a published page to its review

In a room agent's REPL, use the Memory snapshot to join a changed page
to the receipt of the accepted proposal by Datahike transaction. `?review` is
the id of the proposal and `?commit` the merge that accepted it.
For example, pass the path of an adopted Markdown page in the team Memory.

```clojure
(require '[simmis.memory :as mem] '[datahike.api :as d])
(defn page-publication [memory path]
  (let [db (:db (mem/open memory))]
    (d/q '[:find ?commit ?review ?actor
           :in $ ?path
           :where [?r :file-save/published ?commit ?tx]
                  [?r :file-save/id ?review]
                  [?r :file-save/actor ?actor]
                  [?page :kg/content _ ?tx]
                  [?page :kg/page ?path]]
         db path)))
```

This finds the adoption that established the current content fact. A
direct edit has no adoption receipt. An approval that leaves the bytes
unchanged does not establish a new content fact. For an earlier version,
run the join on the corresponding historical snapshot in the host.
