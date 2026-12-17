# CRM schema and Datahike comparison

This is an isolated experiment for the [desktop agenda](desktop-agenda.md#next-cross-cutting-exercises).
It changes no store format. The running [Memory writer](memory-properties.md)
still uses versioned Markdown and the typed fact index.

## Logical decision

Start with the [CRM example](../runtime/examples/is/simm/schema/crm.clj).
Use katzen's schema map for objects, scalar attributes and relationships.
Add a Simmis requirement graph to the same declaration. Treat assignment
as an assertion. Compute the transitive closure for reads, validation and
reference targets. In storage, preserve both the assertions and the schema
revision needed to derive the effective types. Materialize membership for
selection when useful. The experiment keeps assertions in its input and
measures only the effective membership index.

In the fixture Alice is explicitly Customer and Partner. Both require Person,
which requires Party. She appears once in People and once in each role list.
The Person email editor writes one field. The Customer and Partner status
columns have distinct IDs despite identical labels. Removing Customer while
its status still has a value fails. Removing its value in the same change
leaves Person through Partner. Reject cycles, undeclared fields, unsupported
scalars and dangling or mistyped references. Validate inbound references too
when membership changes. This probe validates the whole candidate graph.
A resident implementation needs a bounded dependency check.

A company also qualifies as a Party. Agreements are entities with their own
year and references to a client Party and a supplier Company. One party can
hold agreements with several suppliers. This handles organization-specific
terms without adding a global role per contract. These business types never
grant access.

The current fixture uses immutable keys and deterministic attribute IDs.
Production authoring still needs persistent allocation of type, property,
entity and block IDs independent of alias, source path and display label.
The probe uses a fixed vocabulary and trusted input. It is not a parser for
agent-supplied schema definitions.

## What katzen supplies

* `katzen.acset/rename-schema` binds the logical arrows to stable native
  idents. Keep one editable declaration. Generate the queryable catalog,
  mapping and UI descriptors from it.
* `katzen.acset.datahike/datahike-acset` installs indexed attributes and
  native refs. Its object marker has cardinality one. The experiment uses
  a separate many-valued membership attribute in both layouts and does
  not rely on IACSet enumeration for roles.
* In 0.1.11 an unknown scalar may default to string and the installer skips
  existing idents. Validate supported types and compare installed storage
  contracts before accepting an installation. Treat a changed codomain,
  cardinality, validator or target as a migration decision.
* The probe installs the definition and physical attributes in separate
  transactions. Before production, obtain a pure schema transaction plan
  from katzen or an appropriate adapter. Publish the checked definition,
  bindings, source revision and receipt together through the host writer.

## Reproduce

From `runtime` with the [desktop prerequisites](desktop-port.md#test) run

```sh
clojure -M:test -m is.simm.schema.crm-test
JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=3 -Xmx2500m -XX:+UseSerialGC" \
  clojure -M:test -m is.simm.schema.storage 1000
```

The [storage harness](../runtime/examples/is/simm/schema/storage.clj) creates
temporary file stores with history, installs the schema, seeds stable row IDs
for lookup refs and times encoding plus a single data transaction. The fixed
layout calls the resident property fact encoder with row IDs in the path slot
and synthetic content versions. The indexed variant additionally indexes
path, content and text. The native variant uses typed attributes and local
refs. All three include the same row ID, path, current version and memberships.
The comparison excludes schema installation, row seeding, authorization,
Geschichte, browser replication and concurrent writes.

After the reads, fork a real Datahike branch. Change the email and path on
the trial branch. Declare the same new rating ID as an integer on main and
a string on trial. Verify the pre-fork definition, both current definitions,
the native storage types, and the retained branch value. The compatibility
check reports the shared field conflict. No merge runs. This check covers
overlapping field contracts only. Type hierarchy changes, deletions,
migration plans and full three-way reconciliation remain open.

## Measurements and decision

JDK 22, katzen 0.1.11, Datahike 0.8.1910. Two stores per layout in one JVM
after tiny warmups, ordered native, fixed, indexed, indexed, fixed, native.
2,005 business rows, including 1,000 generated customers and agreements.
The warm columns show the range of the two medians of 11 calls each after
four warmups with the Datahike query result cache disabled. Bytes are
summed file lengths in decimal MB before the fork. Datoms include schema.

| Layout | Datoms | MB | Encode + write (ms) | Email (ms) | Targeted reverse (ms) | Active customer join (ms) |
|---|---:|---:|---:|---:|---:|---:|
| Fixed | 66,222 | 8.43 | 2,451–3,141 | 1.70–2.44 | 0.32–0.44 | 7.31–8.58 |
| Fixed with extra indexes | 66,225 | 9.35 | 2,355–2,415 | 0.31–0.32 | 0.37–0.38 | 5.31–5.88 |
| Native | 16,100 | 1.96 | 412–690 | 0.15–0.20 | 0.17–0.22 | 0.55–1.10 |

Query shape matters. Looking up the target and joining on a parameterized
native reference in one query took 1.00–2.30 ms warm. Resolving the target
ID within the same immutable DB and using the concrete attribute produced
the targeted times above, including lookup. Fixed queries use the target
string directly in both cases. First joins on reopened connections ranged
from 136–160 ms fixed, 133–134 ms indexed and 15–51 ms native. Connection
setup is excluded. JVM and OS caches can remain warm. These are exploratory
local measurements and give no browser cold-start or production latency bound.

**Continue with native attributes as the candidate for a managed projection.**
Keep authoritative Markdown and versioned definitions in Geschichte. Use a
single host operation for document edits and projection updates. The current
fixed index stays in place while the prototype is isolated. Do not ship two
writers. Exercise fresh Memories on disposable forks. No legacy conversion is needed.

Before switching, test the following conditions.

1. Rebuild from a pinned Geschichte tree, including after losing the derived
   index. Verify stable identities across path and label changes. Reading a
   past tree must never accidentally read today's projected fields.
2. Exercise field removal, retraction of many values and role changes. Native
   many attributes are sets. Preserve ordered arrays in source and provide
   explicit positions where order affects queries. The benchmark covers sets.
3. Preflight existing attributes, divergent branch definitions, local vs
   cross-store references and historical schema digests. Reject conflicting
   plans before mutation. Repeat after interrupting publication.
4. Compare identical typed projections in Clojure, MCP, a generated form and
   a custom pane, including revoked access and rejected stale writes. Include
   an immutable Scorecard as the second source. Continue the workflow and
   evaluation exercises in the original agenda.

## Managed installation checkpoint

The [managed adapter](../runtime/schema-probe/is/simm/schema/managed.clj)
uses the pure `katzen.acset.datahike/schema-tx` planner from katzen commit
`db593cc`. The earlier measurement harness deliberately retains the original
0.1.11 constructor. To exercise installation with the sibling katzen checkout,
run from `runtime`

```sh
clojure -M:test:local-katzen -m is.simm.schema.managed-test
```

The [exercise](../runtime/schema-probe/is/simm/schema/managed_test.clj)
creates a file-backed Memory with an existing Markdown document and forks its
Datahike store. A Dvergr resident runs SCI code to read the current head and
request one specific reviewed plan. Its host retains the plan, command ID,
policy check and connection. A different installation needs another grant.
The host provides three operations inside the Memory's access fence.

* `(discover revision)` reads the declaration, stable type and field UUIDs
  and effective memberships. Pass nil for the latest committed version.
* `(preview schema renames)` returns a candidate definition, current basis and
  missing column names. Renames map new aliases to prior aliases. Preview
  allocates candidate UUIDs without storing them. Retain the exact plan for
  approval and retry.
* `(install! command plan)` checks current installation authority, rejects
  stale or conflicting writes and retries a matching receipt. The shared
  source writer publishes the Geschichte ref, receipt and physical schema
  together. A second physical check runs inside the transaction. Private
  staging may survive interruption and is reset on the next write.

A field alias change keeps the native attribute and its existing values.
Labels and new optional fields can change. Removal, changed effective
membership, incompatible field contracts and required additions to existing
types need explicit migration. A matching unowned attribute still fails.
The test deliberately interrupts publication, so expect an injected Datahike
transaction error before the successful retry.

The probe is opt-in. It covers a single trusted EDN vocabulary with String,
Long and reference fields. It has no general data conversion engine. The
test supplies a local authorization fence. Production still needs binding to
actual membership, Memory generation and branch, a released katzen dependency,
and bounded reads for large projects.
Ordinary Markdown writes retain their current property index. No desktop
or MCP operation exposes the experimental installer.

## Fresh Memory reconstruction

The same test command also creates a fresh set of managed records under
`Records/<uuid>.md` with a typed EDN header and a Markdown body. A record
asserts roles and stores fields by stable UUID. References carry target UUIDs.
Many values are distinct ordered vectors in the document and sets in the
search index. Read the source for display order. This is an isolated format
experiment. Do not mix it with the desktop's current records in a store.

The host validates the proposed graph including references into an edited
entity, then publishes the source and receipt with the exact native additions
and retractions. A record edit and schema installation require separate
permissions. The reference reader resolves the selected tree and schema,
creates an empty Datahike value, seeds identities, then resolves references.
It never uses current projected values to interpret an older record.

Compare live and reconstructed facts by domain UUID. Exercise two simultaneous
roles, a company, their agreement, removal of one role and its fields,
independent edits on a fork, ordered lists, exact Markdown, alias changes,
and release/reopen of the store. Reject stale writes, duplicate list values
and role changes that invalidate an incoming relationship.

This checks semantic recovery. The reader still scans the entire selected
record set and the writer validates a complete graph. Before using it for
large Memories, compare incremental reads and updates against this reference.
The exercise excludes deletions, concurrent branch merges and production
authorization. Preserve ordinary wiki links and document editing when the
desktop adopts the new source model.
