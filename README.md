# Simmis

Simmis is a collaborative desktop for people and agents. A room brings together conversation, programs and shared Memories. Agents work on branches. Reviewers can inspect the changes, ask for revisions and decide what to adopt.

This release candidate is for local evaluation with fictional data. It replaces the alpha application. Start with a fresh profile. There is no migration of alpha data or configuration.

## Start locally

Use Linux, JDK 22, Clojure CLI, Node 22 or newer, npm, Git, OpenSSL and flock. The first build fetches dependencies, including the pinned Dvergr release.

```sh
npm ci --prefix desktop
./scripts/build-resident-desktop.sh release
./scripts/intake-desktop.sh --built
```

Open [the desktop](http://127.0.0.1:47295/). The launcher prints the path to a private file containing the generated reviewer login. Use a new state directory or a free port if another instance is running. The launcher honors `XDG_STATE_HOME` and `SIMMIS_DESKTOP_PORT`.

Start in **Team room** and open its Memory. Try the [optional business examples](http://127.0.0.1:47295/?examples=1&workspace=intake) for synthetic intake and campaigns. Live providers require separate configuration. Keep this host on loopback and use fictional data even when trying a provider.

## Explore

- [Roadmap](doc/roadmap.md) records the current phase, release gates and next acceptance exercise.
- [Desktop walkthrough and MCP](doc/desktop-port.md) covers room settings, shared documents, proposals and the local client.
- [System specification](doc/simmis-spec.md), [room programming](doc/room-programs.md) and [agent model](doc/room-agents.md) describe how the host works.
- [Proposal lifecycle](doc/proposal-lifecycle.md) and [temporal navigation](doc/temporal-navigation.md) explain how to inspect changes and experiments.
- [Migration map](doc/desktop-migration.md) tracks coverage of the [previous alpha](https://github.com/replikativ/simmis/tree/522c1faf18ca6185ee07525718a64a9bd31121f4).
- [Contributing](CONTRIBUTING.md) covers development, verification and release checks.

[MIT license](LICENSE.md)
