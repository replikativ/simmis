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

Run `CHROME_BIN=/path/to/chrome ./scripts/test-replica.sh memory` with the
same npm dependencies. The [script](../scripts/test-replica.sh) extracts
the following commits from sibling checkouts. The environment variables
can point at any local checkout containing the respective commit.

| Source | Checkout | Purpose |
| --- | --- | --- |
| [Datahike #1291](https://github.com/replikativ/datahike/pull/1291) at 4ea9ce1a | `SNAPSHOT_DIR` or `../datahike-snapshot` | Await schema metadata on a cold commit or branch |
| [Geschichte #45](https://github.com/replikativ/geschichte/pull/45) at 27628b1 | `GESCHICHTE_DIR` or `../geschichte` | Optional CPS views, file manifests and selective historical reads |
| [Konserve #222](https://github.com/replikativ/konserve/pull/222) at fe572de | `KONSERVE_DIR` or `../konserve-binary` | Overlay the two changed reader files on 0.9.419 to skip the IndexedDB header |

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
| Open snapshot, list worktree and Git pack manifests | None | 11,479 | 0 |
| Two bytes within chunk 1 | 1 | 9,751 | 8,476 |
| Five bytes across a boundary | 0 and 1 | 16,952 | 16,952 |
| Read earlier revision by logical commit and path | Earlier text | 5,270 | 308 |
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

## Desktop adoption

The desktop still uses server projections. Its deployed dependency set
differs from this probe. Retain server-side writes and scoped projections
for any partially authorized database. A lazy snapshot is suitable only
when the reader may access all reachable data, including history, indexes,
shared content and pack bytes. Before rollout test head movement during a
read, revocation during a fill, eviction, retained roots and simultaneous
panes. Compare a bounded server response, a complete small replica and
a lazy partition under delayed transport. Recheck released dependency
pins together before wiring this into Memory.
