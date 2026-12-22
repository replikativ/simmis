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

That release caches index pages and passes binary reads through. The
remote probe below also caches whole materialized binary objects. A
streaming backend still retains control of the stream and its lifetime.

## Pulling a JVM snapshot over Kabel

Run `scripts/test-replica.sh remote` with the same Chromium and Playwright
dependencies. Set `SLOW_LINK=1` for a loopback TCP proxy that adds 20 ms
each way and limits each direction to 20 Mbps. Set `CONCURRENT=1` for a
second simultaneous 16 MiB object. The fixture uses published artifacts for
Konserve 0.9.426 and Konserve Sync 0.1.44. No sibling checkout is needed.
Both peers use the Kabel release pinned by Konserve Sync.

One JVM file store holds two versions of a synthetic note. The host pins
the room's default Memory to a Datahike commit. A short-lived JWT binds a
single reader to a Kabel connection. The same socket carries RPCs and
immutable object reads. The browser receives IDs and opens the commit
using the normal asynchronous APIs. It lists the worktree before fetching
file bytes and resolves history through a separate Geschichte commit.
The loopback HTTP page only loads the test bundle.

The listing took four inbound messages (15,372 bytes), with no file
payloads. Reading both versions took six more (9,965 bytes). Repeating
both with a fresh snapshot handle in the same page made zero remote reads.
With Konserve 0.9.425 the same warm content check failed with two remote
reads. Version 0.9.426 served both revisions from IndexedDB.
The bulk probe separately requests distinct objects directly from the
transport and checks every byte. It times RPC round trips during transfer,
including client processing. Transfer time includes verification.

| Link and workload | Transfer | Idle RPC median | Loaded median | Loaded p95 |
|---|---:|---:|---:|---:|
| Loopback, one object | 1.01 s | 3.5 ms | 8.1 ms | 10.4 ms |
| Paced, one object | 7.32 s | 46.1 ms | 74.1 ms | 82.6 ms |
| Paced, two objects | 15.11 s | 55.7 ms | 78.7 ms | 93.0 ms |

These are individual development runs. The proxy models delay and bandwidth
without packet loss. With independent three-frame windows the two-object
run took 13.97 s and loaded median RPC latency rose to 152.4 ms. Sharing
three 64 KiB credits across reads reduced queuing. A separate earlier
four-frame run exposed a 100 ms wait in the released browser sender even
on a tiny ACK. Allowing a bounded send buffer reduced that loopback transfer
from 32.93 s to 1.02 s.

Use a host projection for mixed visibility. For a wholly readable partition,
push an authorized head and fetch immutable objects on demand. The fixture
enumerates its isolated store once to simulate an allowlist. Never derive
permissions by listing a shared store. The host rechecks the retained basis
before serving data. The transport bounds individual objects at 32 MiB and
assembles one complete object before the browser's binary callback. Budget
for simultaneous assemblies and cache copies, and chunk larger files in
Geschichte. No arbitrary streaming cache, disk quota, production endpoint
or revocation of previously downloaded bytes is implied.

## Desktop adoption

The desktop defaults to server projections. Its deployed dependency set
differs from this probe. Retain server-side writes and scoped projections
for any partially authorized database. A lazy snapshot is suitable only
when the reader may access all reachable data, including history, indexes,
shared content and pack bytes. Before rollout test head movement during a
read, revocation during a fill, eviction, retained roots and simultaneous
panes. Compare a bounded server response, a complete small replica and
a lazy partition under delayed transport. Verify the server and desktop classpaths together before enabling this in Memory.

## Opt-in published directory reader

The live desktop can now serve a narrow replica for sidebar folder navigation.
Build the optional module from `desktop` with
`clojure -J-Xss4m -M:build -m shadow.cljs.devtools.cli release directory`.
Set `SIMMIS_DIRECTORY_REPLICAS=1` on the desktop server. Without that flag
the existing projection remains the default. The same fallback applies to
large trees, unavailable workers, failed storage or an invalidated root.

There are two different commits. The source Geschichte revision identifies
the published file tree. A separate immutable Datahike commit indexes only
its paths, parents and sizes. The server keeps up to eight such directories
in memory. It builds them on demand, with a maximum of 4,096 files and
4 MiB of encoded objects per directory. This first implementation rebuilds
the directory on head change under the host lock. Measure that cost before
enabling it broadly. It never serves arbitrary objects from a Memory or
room database. Those can include private stages, internal mail or receipts.

A dedicated worker opens the directory at the issued commit. Konserve Sync
pull reads missing EDN objects through the desktop's authenticated POST
transport. The worker uses a frontend-only IndexedDB tier. The JVM and
worker share the folder query and paging code. The server checks the exact
attachment, generation and current head for each object and again before
the UI accepts a warm result. A changed head invalidates the read. The client
uses disposable cache names per access route, clearing them on session and
policy changes. A crashed tab may leave downloaded names on disk. This mode
is intended for development on a trusted device. Full files, private room
data and Scriptum remain server-side. This is not a general-purpose
replication endpoint.

Run `node test/directory.cjs` in `desktop` with CHROME_BIN and
SIMMIS_DESKTOP_PORT pointing to a fictional reviewer auto-login demo.
