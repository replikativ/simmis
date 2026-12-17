# Browser read placement experiment

[Acceptance map](simmis-map.md) · [Desktop rehearsal](desktop-port.md)

## Decision

Keep the live desktop on server-authorized observations. Load a room when a
pane needs it and share its snapshot between copies. Keep authoritative writes
on the server. Evaluate lazy reads for a wholly authorized partition with
repeated queries. A compact projection is particularly attractive for an
initial chat window. An entire small, frequently used partition can also be
warmed after first paint if all reachable data is authorized.

## Cold index probe

Run `CHROME_BIN=/path/to/chrome ./scripts/test-replica.sh` with JDK 22,
Clojure CLI and the [desktop test dependencies](desktop-port.md#test).
The script expects a Datahike repository with commit
`2f105b2618f3961b541ca0dd9c47744722787d86` and installed npm dependencies
at `../datahike-async-reads` or `DATAHIKE_DIR`. It extracts that commit to
a temporary directory, compiles its Java interfaces and the CLJS probe,
and runs Chromium against a synthetic origin with no live backend. The
Konserve override is 0.9.419 for IndexedDB handle release.

[Fixture](../desktop/bench/replica.cljs) and [instrumentation](../desktop/bench/replica.cjs)
use a pinned in-memory basis and persisted PSS roots. The query selects the
latest 20 records by indexed position, with the high watermark known. A pull
reads a checklist. Both must equal the direct in-memory results. Each reader
gets a new snapshot and a one-node Datahike cache. The browser uses a
Konserve tiered store with frontend-first reads and frontend-only writes.
Two IndexedDB databases model cache and origin. The eager control copies
all origin blobs into the cache. The projected control encodes just the
result rows and document in JSON.

Two development builds in Chromium 158 produced the same counts.
Blob sizes may vary with the fixture and encoding.

| Messages | Projected JSON bytes | Cold origin gets | Cold origin bytes | Warm origin gets | All blobs | All bytes |
|---:|---:|---:|---:|---:|---:|---:|
| 100 | 876 | 5 | 4,844 | 0 | 17 | 19,577 |
| 10,000 | 956 | 9 | 16,188 | 0 | 1,611 | 2,062,487 |

The 10,000-message cold read touched under 1% of the stored bytes.
Reopening the same snapshot against the warm cache avoided all origin gets.
The returned JSON was smaller still. These measurements exclude acquiring
the basis, permissions and envelopes. The preload measures raw blob copying.
It does not exercise konserve-sync or the network. A get count measures
local storage requests, not sequential network round trips. The script also
prints single-run timings as diagnostics. No latency conclusion follows.

## Immutable Memory snapshots

Run `CHROME_BIN=/path/to/chrome ./scripts/test-replica.sh memory` with
JDK 22, Clojure CLI, npm and the [desktop test dependencies](desktop-port.md#test).
The [script](../scripts/test-replica.sh) builds a temporary CLJS project with
[Geschichte 0.1.49](https://github.com/replikativ/geschichte/pull/45).
Its published dependencies include [Datahike 0.8.2035](https://github.com/replikativ/datahike/pull/1291)
for asynchronous schema reads and [Konserve 0.9.424](https://github.com/replikativ/konserve/pull/222)
for IndexedDB payload offsets. This probe needs no sibling checkouts or source
overrides. The original index comparison above retains its historical pins.

The [Memory fixture](../desktop/bench/memory_replica.cljs) publishes two
synthetic immutable database records to an IndexedDB origin. The second
tier starts empty. Each pass evicts the schema cache and opens the same
commit ID with `d/commit-as-db`. Only fixture creation uses Datahike writer
internals. No writer connection, branch scan or initial population is needed
to read. In a live application the host must resolve the authorized commit.
A frontend-first cache can return stale values for mutable branch names.

One clean Chromium run recorded the following distinct payloads. Origin
bytes sum IndexedDB result blob sizes, including repeated gets and record
headers. These figures measure local storage activity, not network traffic.

| Operation in order | Payloads | First pass origin bytes | Repeat origin bytes |
| --- | --- | ---: | ---: |
| Open snapshot, list worktree and Git pack manifests | None | 11,476 | 0 |
| Two bytes within chunk 1 | 1 | 9,751 | 8,476 |
| Five bytes across a boundary | 0 and 1 | 16,952 | 16,952 |
| Read earlier revision by logical commit and path | Earlier text | 5,267 | 308 |
| Read and hash the complete 12 KiB file | 0, 1 and 2 | 25,428 | 25,428 |

The Git pack and index shard have synthetic store-refs. Listing them reads
neither payload. This does not test Git import or pack reconstruction.
Chunked range reads validate the manifest and selected chunks. Full or
delta representations may require reconstruction of the complete file.

Tiered Konserve caches index pages. Its frontend-first binary fallback
currently reads missing payloads from the origin again on every pass.
Before adding a cache for selected immutable blobs, measure a real transport
and define its capacity, retention, invalidation and grant isolation.
Complete Kabel replicas intentionally follow store-refs.

## Pulling a JVM snapshot over HTTP

Run `scripts/test-replica.sh remote` with Chrome and the same Playwright
dependencies as the Memory probe. Set `KONSERVE_SYNC_DIR` and `KONSERVE_DIR`
to checkouts with the on-demand read adapter and bounded binary cache
respectively. The defaults are sibling konserve-sync and konserve-binary.
The probe overlays only tiered.cljc on the released Konserve dependency.

One isolated JVM file store holds two versions of a synthetic note. The
host pins the room's default Memory to a Datahike commit, checks the
attachment and grant epoch, and exposes individual UUID objects on loopback.
The browser receives IDs, opens the commit through the normal async API
and lists the worktree before requesting file bytes. It resolves history
through a Geschichte commit, distinct from the current Datahike root.

A Chromium run fetched four objects (14,974 response body bytes) for the
listing and six more (9,372 bytes) to read both versions. Listing fetched
no file payloads. Repeating both operations in the same page with a fresh
snapshot handle made zero HTTP requests. With the binary cache disabled,
repeated content reads made two requests (20 bytes). This fixture uses
a 1 MiB per-object cache limit. It does not measure a total storage quota,
large repositories, page reload or network latency.

Use a host projection for a mixed-visibility room. For a wholly readable
partition, push a fresh authorized head and fetch immutable objects on
demand. The fixture enumerates an isolated store once to simulate its
object allowlist. Never derive permissions by listing a shared store.
Production needs a reader-specific cache namespace and a fresh host
admission before using it. A warm cache can serve bytes without contacting
the server. Retire its handles and fence outstanding reads on withdrawal.
This test has no production route, credentials or live client data.

## Desktop adoption

The desktop still uses server projections. Its deployed dependency set
differs from this probe. Retain server-side writes and scoped projections
for any partially authorized database. A lazy snapshot is suitable only
when the reader may access all reachable data, including history, indexes,
shared content and pack bytes. Before rollout test head movement during a
read, revocation during a fill, eviction, retained roots and simultaneous
panes. Compare a bounded server response, a complete small replica and
a lazy partition under delayed transport. Verify the server and desktop classpaths together before enabling this in Memory.
