# Building Simmis

Follow the [local setup](README.md#start-locally) first. For interactive changes use the [Clojure REPL and Shadow CLJS watcher](doc/desktop.md#develop-with-a-warm-repl-and-shadow).

| Directory | What lives here |
|---|---|
| [desktop](desktop/) | Browser client, JVM server and local development tools |
| [runtime](runtime/) | Room programs, host operations and domain examples |
| [starter](starter/) | Offline template for new room Memories |
| [formal](formal/README.md) | Standalone checks for access changes, observation and dispatch |

## Test a change

Run the following from the repository root. Set `CHROME_BIN` to a Chrome or Chromium executable if it is outside your path.

```sh
./scripts/room-contracts.sh resident       # Server and room behavior
./scripts/test-resident-desktop.sh         # Optimized desktop, browser and MCP
./scripts/room-contracts.sh                # Full local suite, including the two above
```

The browser suite creates a disposable profile on a free loopback port. It uses fictional accounts and scripted responses, then restarts the host to check recovery. Run `./scripts/test-resident-desktop.sh --built` to reuse a current browser build.

## Package a room template

The root Clojure project packages the starter. The desktop reads the bundled files offline. To reproduce the default bundle from a local checkout containing the pinned [dvergr-sandbox](https://github.com/replikativ/dvergr-sandbox) commit, run

```sh
clojure -M scripts/package_sandbox.clj /path/to/dvergr-sandbox
```

This replaces the packaged EDN in `starter/`. The [bundle reader](starter/is/simm/documents/starter_bundle.clj) checks the source commit, file manifest and digest. Keep the sandbox checkout off the host classpath because it contains a `user.clj` intended for room use.

## Update dependencies

The desktop host uses [runtime/deps.edn](runtime/deps.edn). Keep Dvergr and the optional [coding benchmark artifact](runtime/coding/deps.edn) on the same version. See [bundled material](LICENSES/README.md) for the upstream sources and licenses.
