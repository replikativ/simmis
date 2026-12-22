# Working on Simmis

Start with the [local setup](README.md#start-locally). The browser and JVM host live in `desktop/`, server programs in `runtime/` and the offline room template in `starter/`. Use the [warm development loop](doc/desktop-port.md#develop-with-a-warm-repl-and-shadow) for interactive changes. The root Clojure project is for packaging the starter.

## Verify changes

Run these from the repository root after installing the desktop npm dependencies. Set `CHROME_BIN` to Chrome or Chromium if it is outside PATH.

```sh
./scripts/room-contracts.sh resident
./scripts/test-resident-desktop.sh
```

The browser test builds the optimized app, runs the desktop logic tests and starts an isolated fictional profile on a random loopback port. It exercises browser and MCP actions, stops the host and verifies recovery. To include memory, schemas, simulations, room programs, coding evaluations and offline experiments, use `./scripts/room-contracts.sh` instead of the two commands above. See [contract groups](doc/room-contracts.md) for optional upstream checks.

## Dependency review

The host pins Dvergr in [runtime/deps.edn](runtime/deps.edn). Keep the coding benchmark artifact on the same release. Rerun the checks from a fresh checkout when updating either dependency. The optional directory replica has a [separate worker build](doc/browser-replica.md#opt-in-published-directory-reader).

The starter is packaged as data. To reproduce its contents from a fetched sandbox repository, run `clojure -M scripts/package_sandbox.clj /path/to/dvergr-sandbox`. For an update, review the source and its license, update the commit and digest in [starter_bundle.clj](starter/is/simm/documents/starter_bundle.clj), rebuild and verify the manifest and tests. Keep the sandbox checkout off the host classpath.

## Comparing against the alpha

The [archived application](https://github.com/replikativ/simmis/tree/archive/alpha) has a separate history. Run `python3 scripts/review-reference.py` to check the inventory of prior views. In a shallow or single-branch clone, first run `git fetch origin refs/heads/archive/alpha:refs/remotes/origin/archive/alpha`. Follow the [navigation acceptance plan](doc/navigation.md) and record behavioral gaps in the [roadmap](doc/roadmap.md).
