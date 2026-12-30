# Building Simmis

The [specification](doc/spec.md) says what must hold and which mechanism does what. A change to either changes that page in the same pull request.

Follow the [local setup](README.md#start-locally) first. For interactive changes start [the container with a REPL](doc/deploy.md#develop-with-a-repl), or without Docker the [Clojure REPL and Shadow CLJS watcher](doc/desktop.md#develop-with-a-warm-repl-and-shadow).

| Directory | What lives here |
|---|---|
| [desktop](desktop/) | Browser client, JVM server and local development tools |
| [runtime](runtime/) | Room programs and host operations |
| [examples](examples/) | Optional scenarios, evaluation bundles and their integration tests |
| [starter](starter/) | Offline template for new room Memories |
| [formal](formal/README.md) | Model checks for access, observation, dispatch and publication |

## Test a change

Which kinds of tests there are, and what belongs in which, is in the [specification](doc/spec.md#how-it-is-tested).

Run the following from the repository root. Set `CHROME_BIN` to a Chrome or Chromium executable if it is outside your path.

```sh
./scripts/room-contracts.sh formal resident  # Proofs, and every test in runtime/test
./scripts/test-desktop.sh                    # Optimized desktop, browser and MCP
./scripts/room-contracts.sh evaluations      # Studies and example companies in examples/
./scripts/room-contracts.sh                  # Local baseline, including the above
```

The separate Google browser pass needs `uv` and Chrome. After a release
build run `./scripts/test-desktop.sh --built --google`. Setup downloads
a pinned [gmail-mock](https://github.com/girish-m-s/gmail-mock) and its locked
dependencies to run a temporary loopback mailbox. The browser and server use
synthetic mail and a scripted reviewer. The test JVM substitutes identity
and token issuance. No Google account or mail configuration is needed.

This pass also installs the [Calendar emulator](https://emulates.dev/services/google-calendar)
under `desktop/test/workspace` using Node 22.18 or newer. It reads a dedicated
test calendar through the room and exercises the day and month views. The test
advances the provider and refreshes explicitly instead of waiting five minutes.
Drive uses a small loopback HTTP fixture for nested folders, version changes,
permissions and file content. The general Google emulator omits metadata the
importer needs. Neither fixture tests real Google credentials or policy.

Name files to run only those: `./scripts/room-contracts.sh resident test/is/simm/desktop/wiki_test.clj`. A test that needs a room or a company gets a copy of a prepared one from [company.clj](runtime/test/is/simm/desktop/company.clj), and an agent that answers by script from [scripted.clj](runtime/test/is/simm/desktop/scripted.clj).

A pull request runs everything but the examples, which run after the merge. The evaluations share a JVM. To reproduce one group in isolation, replace `evaluations` with `simulation` or `experiments`. The `programs` and `coding` groups each start a separate JVM.

A start spends more than a minute compiling libraries. CI compiles them once for each set of versions, and you can too. Run it again after a change of `deps.edn`:

```sh
./scripts/compile-libraries.sh ~/.cache/simmis-libraries runtime
CLJ_CONFIG=~/.cache/simmis-libraries ./scripts/room-contracts.sh resident test/is/simm/desktop/wiki_test.clj
```

The browser suite creates a disposable profile on a free loopback port. It uses fictional accounts and scripted responses, then restarts the host to check recovery. Run `./scripts/test-desktop.sh --built` to reuse a current browser build. With that build, `./scripts/test-desktop.sh --built --composer` exercises chat, room listening and wiki automation controls on a fresh profile without repeating the desktop unit tests, and `--git` clones, pushes and reviews with stock Git.

## Package a room template

The root Clojure project packages the starter. The desktop reads the bundled files offline. To reproduce the default bundle from a local checkout containing the pinned [dvergr-sandbox](https://github.com/replikativ/dvergr-sandbox) commit, run

```sh
clojure -M starter/package_sandbox.clj /path/to/dvergr-sandbox
```

This replaces the packaged EDN in `starter/`. The [bundle reader](starter/is/simm/documents/starter_bundle.clj) checks the source commit, file manifest and digest. Keep the sandbox checkout off the host classpath because it contains a `user.clj` intended for room use.

## Update dependencies

The desktop host uses [runtime/deps.edn](runtime/deps.edn). Keep Dvergr and the optional [coding benchmark artifact](runtime/coding/deps.edn) on the same version. See [bundled material](LICENSES/README.md) for the upstream sources and licenses.

## Where to make a change

The browser starts in [client.cljs](desktop/src/is/simm/desktop/client.cljs).
Follow a tab from [panes](desktop/src/is/simm/desktop/workspace/panes.cljs)
to its feature under `desktop/src/is/simm/desktop/`. The `workspace` namespace
group owns navigation and layout. The `sync` group coordinates requests and
session state. Shared controls live in `ui`. Keep feature-specific controls
with their views.

For a new command, add its input schema and required action to the
[operation contract](runtime/resident/is/simm/desktop/contract.clj).
Implement its handler in the runtime and exercise authorization, stale
requests and retries through [the host](runtime/resident/is/simm/desktop/operations.clj).
The browser and MCP share dispatch and validation.

The [examples project](examples/) depends on the runtime. Its `:test` alias
adds the integration suites and shared runtime test helpers. Neither the
production runtime nor its `:test` alias loads the examples.

## Licensing

Unless you explicitly state otherwise, contributions you intentionally submit
for inclusion in Simmis are licensed under the [Apache License, Version 2.0](LICENSE),
as described in section 5. Submit only material you have the right to contribute.
For third-party material, preserve its notices and document the source, changes
and license in [Licensing and attribution](LICENSES/README.md).

### Try clj-kondo on proposal files

The runtime pins the
[Replikativ fork](https://github.com/replikativ/clj-kondo/tree/feat/in-memory-lint)
for named in-memory sources and `:config-dir false`.

```sh
cd runtime
clojure -M:test -e "(require 'is.simm.desktop.kondo-test) (let [r (clojure.test/run-tests 'is.simm.desktop.kondo-test)] (System/exit (if (clojure.test/successful? r) 0 1)))"
```

The adapter compares two virtual trees. It supplies declarations generated from
the same Office functions as the agent sandbox. It counts repeated errors and
ignores changes to line numbers. It reads no project hooks or host configuration.
Keep these findings advisory by default. A Memory can require zero new errors.
The linter honors inline ignores and has no hard
execution deadline in this process.
