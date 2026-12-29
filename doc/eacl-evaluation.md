# Evaluating EACL for room and Memory access

**Recommendation.** Continue with Simmis's current relationship checks. Keep EACL as a
candidate for [D8](spec.md#decisions) when teams and indirect membership justify it. A
trial can compare answers without ever granting access. No production dependency yet.

The [previous Simmis predicate](https://github.com/replikativ/simmis/blob/522c1faf/src/is/simm/model/access.clj#L1-L17)
used application Datalog with an explicit seam for EACL. Christian Weilbach contributed
[Datahike support](https://github.com/theronic/eacl/commit/133563a4cddf27bb7c0e54f539714a71c222db42)
upstream. That integration deserves another look, particularly for evaluating permissions
and producing directory listings at the same database revision.

## Proposed upstream fix

[EACL PR 238](https://github.com/theronic/eacl/pull/238) binds writer capability to the
source connection when selecting an exact commit. Only a direct source adds the local
marker to the in-memory value. A remote or unknown source drops any historical marker.
No stored commit changes and no writer credentials are copied. Both adapter and schema
checks still apply. The patch also makes two fixtures independent of the shared-writer
garbage collection grace period and the wrapping of transaction exceptions.

At `f4784c6e`, all 16 Datahike namespaces passed on **each** of 0.8.1759 and 0.8.2078
with 102 tests and 39,452 assertions per version. The source closure check passed.
Runs used Clojure 1.12.4 and JDK 27 with the released generated Java classes.
This addresses the snapshot failure below.

### Follow-up with the current Simmis dependencies

At the same EACL revision, all 16 Datahike test namespaces also passed with
[Datahike 0.8.2080](../runtime/deps.edn), Clojure 1.12.5 and JDK 27
(102 tests, 39,452 assertions). This was an isolated adapter run using the
generated Java classes. These include class file version 69 (Java 25),
which still exceeds the Java 22 CI target. EACL remains outside the Simmis
runtime.

The first relationship probe failed again with reason `:application-datoms`.
The proposed application data wrote the protected `:eacl/id` attribute.
A second probe used an inert endpoint reservation and a single publication.

1. Reserve an opaque `:eacl/id` for the future room. A lookup by `:room/id`
   found nothing. The prospective member had no read access.
2. On a fresh snapshot, call `e/tx-relationships` with the membership update
   and application datoms for `:room/id`, `:room/owner` and `:room/parties`
   using the reserved lookup reference. Submit the resulting transaction to
   Datahike. Forcing a failing compare-and-set left the room and read right absent.
3. Submitting the original plan published both. A retained earlier snapshot
   still denied access. Removing membership in a separate two-path probe
   revoked only the affected live path.

This is a candidate protocol with a small schema. Before adopting it, verify
the complete Simmis room creation transaction, recovery and cleanup of unused
reservations, supported JVMs and parity with `organization/can?`. Even in
that trial Simmis must independently check fixed versus standing audiences,
source validity and each reader's original path.

## Compatibility before the fix

On 2026-12-28 we ran EACL's Datahike contract, backend and consistency suites outside Simmis
with Clojure 1.12.4 on JDK 27. Simmis at `23251d4f` [pins Datahike 0.8.2078](../runtime/deps.edn).
Errors stop some tests early, so the number of assertions varies.

| EACL | Datahike | Tests | Assertions | Failures | Errors |
|---|---|---:|---:|---:|---:|
| [8.0.0-RC-2026-10-02](https://github.com/theronic/eacl/tree/eeb1f844e42efd5a04e05372bdac3cf4774808b1) | 0.8.1759 | 39 | 987 | 0 | 0 |
| Same release candidate | 0.8.2078 | 39 | 561 | 22 | 9 |
| [Main at 9712a25e](https://github.com/theronic/eacl/tree/9712a25e980689643766ba44cd5dc07fb9f52e8e) | 0.8.2078 | 38 | 558 | 22 | 9 |

The last run used the newer Clojure sources and tests with the released generated Java
classes. A full build of main remains unverified. The Datahike adapter and qualification
check were unchanged. The published core also contains Java 25 bytecode. Simmis currently
uses [Java 22 in CI](../.circleci/config.yml) and [25 in Docker](../deploy/Dockerfile).
A compatible artifact or an explicit runtime decision is needed.

**What worked.** A focused test gave one person read through room A and write through B
on separate attachments of the same Memory. Removing B membership immediately narrowed
live access. A retained snapshot kept the old answer. With existing endpoints, an application
edit and a relationship change committed together. Creating a room and its first relationship
in that same transaction returned `:eacl.qualifier/staged-write` in our probe. Establish
the supported creation protocol before relying on it.

**What failed.** Reopening an immutable commit and continuing lookups produced refusals,
including `:eacl/unsupported-capability` for `:qualified-relationship-publication`.
We reproduced a difference at the *same commit*. The live database reports a local writer.
Its reloaded snapshot lacks a writer. [Datahike deliberately omits process settings](https://github.com/replikativ/datahike/commit/1485ef4e8991618815c4855406cc5e9489d76c99)
from stored commits. EACL [detects a direct writer](https://github.com/theronic/eacl/blob/9712a25e/modules/eacl-datahike/src/eacl/datahike/db.clj#L21-L27)
from that setting. This changes [adapter capabilities](https://github.com/theronic/eacl/blob/9712a25e/modules/eacl-datahike/src/eacl/datahike/backend.clj#L255-L256)
checked by [authorization](https://github.com/theronic/eacl/blob/9712a25e/modules/eacl/src/eacl/authorization/qualification.cljc#L44-L58).
The failures observed here do not establish an incorrect grant.

## Reproduce the release comparison

From an empty scratch directory with Git, JDK 27 and Clojure CLI, use matching upstream tests
and the published modules. Run once for each version. Expect a nonzero exit on 0.8.2078.

```bash
git clone https://github.com/theronic/eacl.git eacl
git -C eacl checkout --detach eeb1f844e42efd5a04e05372bdac3cf4774808b1
cat > deps.edn <<'DEPS'
{:paths ["eacl/modules/eacl-datahike/test" "eacl/modules/eacl/test"]
 :deps {org.clojure/clojure {:mvn/version "1.12.4"}
        dev.eacl/eacl-datahike {:mvn/version "8.0.0-RC-2026-10-02"}
        org.replikativ/datahike {:mvn/version "0.8.2078"}}}
DEPS
cat > check.clj <<'CLJ'
(require '[clojure.test :as t])
(let [suites '[eacl.datahike.contract-test eacl.datahike.backend-test
               eacl.datahike.consistency-v3-test]]
  (apply require suites)
  (System/exit (if (t/successful? (apply t/run-tests suites)) 0 1)))
CLJ
clojure -Sdeps '{:deps {org.replikativ/datahike {:mvn/version "0.8.1759"}}}' -M check.clj
clojure -M check.clj
```

To isolate the writer observation, run this in the same directory with `clojure -M basis.clj`.

```clojure
(require '[datahike.api :as d] '[eacl.datahike.core :as ed] '[eacl.datahike.db :as db])
(let [conn (ed/create-conn)]
  (try
    (d/transact conn [{:eacl/id "first"}])
    (let [live (d/db conn)
          commit #(get-in % [:meta :datahike/commit-id])
          id (commit live)]
      (d/transact conn [{:eacl/id "second"}])
      (let [saved (d/commit-as-db conn id)]
        (assert (= id (commit saved)))
        (println (mapv db/direct-writer? [live saved]))))
    (finally (d/release conn))))
(shutdown-agents)
```

## Adoption criteria

1. Pass the upstream suites on the supported JVM and Datahike versions, including retained
   commits, pagination, restart, reconnection, direct and remote writer boundaries.
2. Compare the same revision across [relationship checks and directory construction](../runtime/resident/is/simm/desktop/organization.clj),
   exact attachment paths, [agent discovery](../runtime/resident/is/simm/desktop/discovery.clj)
   and rechecks. Include alternate paths, large rosters, regrant, replica lag and cold caches.
   Measure latency and memory against the current evaluator before enabling it.
3. Prove atomic creation and revocation, or keep staged changes invisible until complete.
   A past snapshot explains past decisions. Each new operation needs current authority.
4. Keep one source of truth. In a trial only Simmis decides. Any future switch replaces
   the relationship evaluator as a whole, with no permissive fallback on outage. Keep
   decisions, funding, credentials and execution separate as in the [draft](connector-authority.md).
