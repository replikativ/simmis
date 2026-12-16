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

One development build in Chromium 158 produced the following counts.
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

## Remaining dependency

The standard Datahike CLJS tiered connection still requires initial
population at the tested revision. The benchmark uses Datahike's own
cold-index test helpers to bypass connection startup in a disposable fixture.
Do not ship those internals as a Simmis connection adapter. The next upstream
experiment should open a read-only snapshot asynchronously, including schema
and root metadata, without admitting a synchronous cold read or any writes.
Test mutation of the selected head during loading and revocation during a
fill. Compare actual delayed transport, heap, eviction, eager synchronization
and 1 versus 20 panes before enabling persistent browser replicas.
