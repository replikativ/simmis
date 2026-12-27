# Run Simmis on a server

The files in [`deploy`](../deploy) build a container with everything that Simmis needs,
[gVisor](https://gvisor.dev) included, and put a proxy with https in front of it. Agents can
then run Python and Node.js in [sandboxes](room-agents.md#let-agents-run-python-or-nodejs), which
Simmis allows only with gVisor.

You need a server with Linux on x86-64 or ARM64, control groups version 2 (every current
distribution), Docker with Compose, 8 GB of memory, and a name that leads to the server. Use a
server that does nothing else.

## Give containers users of their own

gVisor needs rights in the container that would make its root the root of the whole server. So
let Docker map the users of containers to others, which have no rights outside. Write this into
`/etc/docker/daemon.json`, next to what is there, and restart Docker:

```json
{"userns-remap": "default"}
```

It holds for all containers of this Docker. Images and volumes that you already have are hidden until you
take it out again. Without it Simmis runs too and warns at the start: whoever breaks out of the server
process then has the whole computer. Programs of agents have to leave gVisor first in both cases.

## Start

```sh
git clone https://github.com/replikativ/simmis.git
cd simmis
echo 'SIMMIS_URL=https://simmis.example.com' > deploy/.env
docker compose -f deploy/compose.yaml up -d --build
```

The first build takes some minutes, and so does the first start. Ports 80 and 443 have to be
reachable, because the proxy gets its certificate through them. To try it on your own computer use
`https://localhost`; your browser will warn about the certificate.

Read the password of the first admin and sign in with it:

```sh
docker compose -f deploy/compose.yaml exec simmis cat /data/simmis/desktop/account.edn
```

Put [settings](desktop.md#settings-for-the-server), such as `SIMMIS_ADMIN_EMAIL` or the keys of model
providers, into `deploy/.env` before the first start, one `NAME=value` in each line.
`SIMMIS_HEAP` is the memory of the server itself, `3g` unless you change it. The programs of rooms
[come on top of it](desktop.md#run-programs-in-machines).

An admin then chooses **Allow programs** under **People**, and the owner of a room which ones its
agents have.

## Keep it running

- **Back up** the volume `simmis_data` while Simmis is [stopped](desktop.md#back-up-and-restore-an-instance).
  `machines` in it holds running programs and may be left out.
- **Upgrade** with `git pull` and the same `up` command, after a backup. Programs that ran
  may have to be started again.
- **Stop** with `docker compose -f deploy/compose.yaml stop`. It takes up to three minutes while running
  programs are saved.

## Which gVisor

On x86-64 the container has [simVisor](https://github.com/replikativ/simvisor/blob/simvisor/SIMVISOR.md), our fork of gVisor,
which saves only the memory that programs changed, so keeping and copying them is fast and
takes less disk. It is experimental. To go back to the official release, build with
`docker compose -f deploy/compose.yaml build --build-arg GVISOR_BUILD=official` and start again.
Programs that ran are started anew after such a change. ARM64 always has the official release.

## What the container may do

| Right | What for |
|---|---|
| `SYS_ADMIN` | gVisor creates namespaces and mounts for each sandbox, and Simmis control groups for the limits of rooms. |
| `pivot_root`, in `seccomp.json` | gVisor leaves the files of the container. All else is Docker's own list. |
| No AppArmor profile | Docker's forbids mounts. |

With Podman use `--userns=auto:size=65536 --cgroupns=private --security-opt unmask=ALL` and the same
rights. We test Docker.
