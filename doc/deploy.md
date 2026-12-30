# Run Simmis in a container

[`compose.yaml`](../compose.yaml) starts Simmis with everything that it needs,
[gVisor](https://gvisor.dev) included. Agents can then run Python, Node.js and [more](#more-programs-for-rooms) in
[sandboxes](room-agents.md#let-agents-run-programs), which Simmis allows only with gVisor. The
same setup serves your own computer, a server, and development.

You need Linux on x86-64 or ARM64 with control groups version 2 (every current distribution), Docker with
Compose 2.24 or newer, and 8 GB of memory. We have not tried Docker Desktop on macOS or Windows.

## On your own computer

```sh
git clone https://github.com/replikativ/simmis.git
cd simmis
docker compose up -d
```

This downloads the image that GitHub builds from every change of `main`, about 500 MB, for both processors. With
`--build` you make one from your checkout instead, in some minutes. A start takes less than a minute. Then open <http://127.0.0.1:47295>. Only this computer
can. Read the password of the first admin and sign in with it:

```sh
docker compose exec simmis cat /data/simmis/desktop/account.edn
```

An admin then chooses **Allow programs** under **People**, and the owner of a room which ones its
agents have.

## Settings

Put them into a file `.env` beside `compose.yaml`, one `NAME=value` in each line, and run `docker compose up -d`
again. The [settings of the server](desktop.md#settings-for-the-server), such as the keys of model providers, go
there too. `SIMMIS_ADMIN_EMAIL` counts only at the first start.

| Setting | Meaning |
|---|---|
| `SIMMIS_PORT` | The port on this computer, `47295` by default. |
| `SIMMIS_MEMORY` | The most memory for the server and all programs of rooms together, `5g`. With the REPL `8g`. |
| `SIMMIS_HEAP` | What the server itself may take of it, `3g`. |
| `SIMMIS_IMAGE` | Another image than `ghcr.io/replikativ/simmis:edge`. A release has its version as its name, and the newest is `latest`. |
| `COMPOSE_PROJECT_NAME` | Tells several instances on one computer apart, and names their volumes. |
| `COMPOSE_FILE` | The files to use, so that you need not name them in every command. |

## Use a subscription of Claude or ChatGPT

Agents of rooms can ask their models through a subscription instead of an API key. Sign in once:

```sh
docker compose run --rm simmis deploy/sign-in.sh claude   # or codex
```

It shows an address. Open it in any browser, and paste back the code from Claude, or enter the code that is shown at
ChatGPT. Then name what you signed in to in `.env`, such as `SIMMIS_MODELS=claude-code,codex-subscription`, and run
`docker compose up -d`. If the names were there already, use `docker compose restart simmis`.

- The logins stay in the volume, so they are part of a backup. Sign in here instead of copying the
  login of your own computer, because each renews itself and can end the other.
- For Claude this also installs Claude Code into the volume, which takes about 350 MB. Run it again to update it.
  Each answer of Claude runs it once, within `SIMMIS_MEMORY`.
- Neither works on its own here. Simmis gives them the conversation, and runs the tools that they ask for with
  the rights of the agent. They see no files and run no commands of the server.
- Agents of everybody use this one login. Whether your plan allows that is between you and the provider. With several people
  use an API key.

To work the other way round, with your own Claude Code or Codex in the rooms of Simmis, see [MCP](mcp.md).

## More programs for rooms

Agents have the Python and Node.js of the server. Give rooms more with an image, whose files their programs then
run with:

```sh
deploy/add-image.sh development              # Python, Node.js, Clojure, Java and a C compiler, 1.1 GB
deploy/add-image.sh studio                   # Blender, FFmpeg, ImageMagick and Python
deploy/add-image.sh science my/image:latest  # any image of Docker that has Python 3
docker compose restart simmis
```

The owner of each room then [chooses one](room-agents.md#choose-an-image). The first command builds
[`deploy/images/development`](../deploy/images/development/Dockerfile). The second builds
[Studio](../deploy/images/studio/Dockerfile) and checks a Blender export. For your own, make another directory there.

- **What counts of an image** is its files, its variables (`ENV`), and the labels `org.opencontainers.image.title` and
  `description`, which people see. Its user, its command and its ports do not. Programs always run as `nobody`.
- **Tell agents about tools** with an optional label such as `LABEL is.simm.commands="blender ffmpeg convert"`.
  A Run with programs enabled sees up to 16 distinct command names from the selected image. Separate them by spaces.
  Use up to 48 ASCII letters, digits or `._+-`, starting with a letter or digit. These are hints for `machine`.
  They neither install programs nor change what a room may run.
- **Rooms share its files** and cannot change them. What programs write is kept for their room, and counts for its limits.
- **Update** an image with the same command. After the restart, programs that ran with the old files have to be started again.
- **Take one away** with `docker compose run --rm simmis rm /data/images/science` and a restart.
- **Only you** can add one, not an admin in the browser. Its programs run in sandboxes like all others, and see what the room
  lets them see. So take images that you trust with that.

A room may use 1 GB of memory for its programs unless an admin gives it more. Projects in Java often need 2 to 4 GB, so raise
`SIMMIS_MEMORY` too.

## Develop with a REPL

```sh
docker compose -f compose.yaml -f deploy/dev.yaml up --build --watch
```

This is the same server, with your checkout in it:

- **Connect your editor** to nREPL on `127.0.0.1:47888`. You are in the
  running server, see [what to try there](desktop.md#develop-with-a-warm-repl-and-shadow).
- **Change a file** and it is copied into the container. The browser shows a change of the client by itself.
  Load a changed namespace of the server with `(require 'the.namespace :reload)`.
- **Change a `deps.edn`** and the container is built and started again.

Whoever reaches the REPL can do everything that the server can, and read every room. So it listens on this
computer only, and only with `dev.yaml`. For a server of your own use a tunnel, `ssh -L 47888:127.0.0.1:47888 server`,
and not on one where other people rely on their private rooms.

## On a server with https

Point a name to the server, open the ports 80 and 443, and write into `.env`:

```sh
SIMMIS_URL=https://simmis.example.com
COMPOSE_FILE=compose.yaml:deploy/https.yaml
```

The proxy gets its certificate by itself. If another web server has these ports already, leave `COMPOSE_FILE` out and
let it forward to `127.0.0.1` and `SIMMIS_PORT`, WebSockets included. It must keep the `Host` header and set
`X-Forwarded-For`.

**Links for forgotten passwords** need a mail account. Write [the file for it](desktop.md#mail-about-accounts), bring it
into the volume, and add `SIMMIS_SMTP_FILE=/data/smtp.edn` to `.env`:

```sh
docker compose run --rm -T simmis sh -c 'umask 077; cat >/data/smtp.edn' <smtp.edn
```

**Several instances** can share a computer. Give each a directory of its own with its own `.env`, in which
`COMPOSE_PROJECT_NAME`, `SIMMIS_PORT` and `SIMMIS_URL` differ, behind one web server. They share no data, no accounts and
no settings. Their limits of memory should fit into the computer together.

### Bound all room machines together

Use the optional [limits file](../deploy/limits.yaml) with an image built from this revision or later.
Include it on every Compose command for that project, before any HTTPS override. Older images ignore
the pool settings. Verify the startup line with the limits read back from the kernel.

```sh
docker compose -f compose.yaml -f deploy/limits.yaml up -d
docker compose -f compose.yaml -f deploy/limits.yaml logs simmis | grep 'Instance memory.max'
```

The example assumes at least four host CPUs. Tune the following together in the project's `.env`.

| Setting | Default with limits | Applies to |
|---|---|---|
| `SIMMIS_CPUS` | 4 | Container including the JVM. Unlike `SIMMIS_PROCESSORS`, Docker enforces it. |
| `SIMMIS_MEMORY` | 5g | Same container, including native memory and cache |
| `SIMMIS_POOL_MCPU` | 2000 | All room machines together, in thousandths of a CPU |
| `SIMMIS_POOL_MIB` | 1024 | All room machines together, in MiB |
| `SIMMIS_POOL_SLOTS` | unset | Optional maximum number of resident machine accounts |
| `SIMMIS_ROOM_DISPATCH` | unset | Set to `1` to rotate worker starts across rooms in one JVM |

The overlay leaves the JVM outside the machine pool. It also rotates the container logs of the server
and proxy. Without this overlay the usual settings are unchanged. Use both pool settings together,
only with the standard machine runtime. The server checks the pool against the parent cgroup.
The host can impose further restrictions.

Leave space for peak heap, native allocations, cache and recovery. The example pool can accommodate
one room using its entire default program memory allowance. Raise the pool and the instance together
for concurrent machines or larger rooms. At the pool ceiling Linux may kill a machine in another room
even when that room is below its own limit. Check `memory.events.local` and `cpu.stat` under
`/sys/fs/cgroup/machines` in the container. Do not infer the responsible room from the victim alone.

To limit contention, set `SIMMIS_POOL_SLOTS=2` with the overlay. With the example limits
each room and its forks together can use at most 512 MiB and one CPU. Smaller room limits
still apply. A third room gets exit 75 and can retry once another room ends or freezes its
last guest. Idle live guests count. Unused shares stay idle. Allow at least 10 millicpus per
slot and size each share for a real program, including its runtime.

### Bound data storage

The default named volume can use the whole host disk. For a new installation, provision a
dedicated filesystem with a hard capacity for this instance. Allow space for histories, large
files, programs and checkpoints. Keep the [diagnostic journal](#optional-local-diagnostic-journal)
on separately bounded storage. Budget separately for container logs, images and temporary files.

Expose an empty directory on that filesystem through a Docker volume. For example, if
`/srv/customer-a` is an existing 64 GiB mount, create a directory there for this instance only.
The container assigns ownership of its contents on first start.

```sh
mountpoint -q /srv/customer-a &&
  mkdir -m 700 /srv/customer-a/data &&
  docker volume create --driver local --opt type=none --opt o=bind \
    --opt device=/srv/customer-a/data customer-a-data
```

Use an image built with [the startup check](../deploy/start.sh). Include
[the data overlay](../deploy/data.yaml) in the project's `.env` for every Compose invocation.
Keep any other overlays in `COMPOSE_FILE`.

```dotenv
COMPOSE_FILE=compose.yaml:deploy/limits.yaml:deploy/data.yaml
SIMMIS_DATA_VOLUME=customer-a-data
SIMMIS_DATA_MAX_MIB=65536
```

Compose requires the named volume to exist. Before assigning users or writing data, the server
checks the total size reported by the filesystem mounted at `/data`. An unknown or larger size
stops startup. The filesystem enforces the limit. This check cannot detect two tenants sharing
a filesystem, reserve space, or see a per-directory quota if the filesystem reports the host
capacity. It runs only at startup. Verify `simmis_disk_size_bytes` and `simmis_disk_free_bytes`
after mounting. Changing the volume does not copy existing data. For an existing installation
[back up and restore](desktop.md#back-up-and-restore-an-instance) first.

### Rehearse two installations

On a development host set `SIMMIS_IMAGE` to a matching local build. Run
`./deploy/check-limits.sh` with one of the options below. The checks use two disposable
installations, each with at most 2304 MiB and one CPU. External networking is off. They omit
the proxy and paid models.

| Option | What the test checks |
|---|---|
| No option | Effective limits, a guest while A is stopped, and receipt replay after restarting A |
| `--journal` | Exhaust A’s 8 MiB journal, check delivery, loss counters, isolation and recovery |
| `--storage` | Reject an oversized volume, then test both journals and push A below the write reserve. Check readiness, reads, write refusal, diagnostics, B’s writes and recovery without a restart. Uses disposable 384 MiB memory filesystems that lose data on stop. |
| `--pressure` | Post, replay, save and read eight times per installation before and during two guest CPU loops on A. Check slot occupancy, third-account refusal, journal recovery, scheduled work, restart and file readback. |
| `--pressure 120` | Use normal JVM compilation. Run warm-up, baseline, guest load and recovery for at least 120 seconds **each**. Accepts 1 to 999 seconds. |

Use the short check for correctness. It limits JVM compilation to speed up startup. For
latency measurements, specify a duration. Allow time for startup, guest setup and restart
in addition to the four periods. Compare A with itself before, during and after load. B runs
the same requests without guests and helps identify changes that affect both installations.
The file history grows throughout the trial.

Each period prints completed cycles, elapsed time and the median, 95th percentile and
maximum milliseconds for posts, saves and file reads. Each installation issues one request
at a time. The cycle also includes reading the file head and replaying the post. Each guest
holds 64 MiB. A run fails if the guests exit before the loaded sample ends.

Under `:cpu`, `:server-us` and `:guest-us` are CPU microseconds used by the server group and
the machine pool during the cycles. Divide by `:elapsed-ms` and 1,000 to get average cores.
Compare `:throttled-periods` with `:periods` to see how often the instance hit its CPU quota.
This ratio counts periods. It cannot tell you how long a particular request waited.
A small sample or a single shared host cannot establish a latency guarantee.

To inspect synthetic events later, export `SIMMIS_TEST_JOURNALS=$(mktemp -d)` before running
a check with a journal. It leaves a copy under `a/` and `b/`.

## Keep it running

- **Back up** the volume `data` while Simmis is [stopped](desktop.md#back-up-and-restore-an-instance), with the
  owners of its files. `machines` in it holds running programs and may be left out.
- **Upgrade** with `git pull`, `docker compose pull` and `docker compose up -d`, after a backup.
  Pages that are open say that there is a new version, and reload when asked. Programs that ran
  may have to be started again.
- **Stop** with `docker compose stop`. It takes up to three minutes while running programs are saved.

## Watch it

| Address | Answer |
|---|---|
| `/health/live` | `live`, while the server answers at all. Docker asks for it. |
| `/health/ready` | `ready` when every open database can be read and takes changes, and at least 256 MB of the disk are free. Otherwise status 503, and the log of the server says why. |
| `/prometheus` | Measurements in the format of [Prometheus](https://prometheus.io), for who has the token. |

**When the disk gets full**, rooms stop in steps. With less than 2 GB free no program starts and no large file is taken. With less
than 256 MB nobody can post, save or start an agent. People can still read, and all goes on by itself once there is
room. If something else fills the disk completely, databases may stop taking changes. The log then says
`is.simm.desktop.health/closed`. Make room and start the server again.

Docker starts a server again that ended, but not one that hangs. So let another computer ask for `/health/ready` every
minute, and tell you when it fails. This one cannot report that it is gone.

For the measurements put `SIMMIS_METRICS_TOKEN` into `.env`, for example from `openssl rand -hex 32`, and send it as
`Authorization: Bearer …`. They hold numbers and the ids of databases, and no names or content. Worth an alert:

- `simmis_memory_used_bytes` above 90% of `simmis_memory_limit_bytes` for some minutes. It counts the server and all programs of rooms.
- `simmis_disk_free_bytes` below 4 GiB for five minutes (warning) or below 2 GiB (urgent).
- `simmis_rooms_blocked` above zero for two minutes. Check the logs for interrupted Runs or a failed
  workspace reset. Confirm pending effects before restarting.
- `simmis_runs_total` with the status `failed` or `interrupted` growing quickly, for example because a login of a model ran out.
- `konserve_operation_errors_total` growing at all.
- `simmis_log_total` with the level `error` growing at all, or `warn` much faster than usual. It counts by kind, such as
  `is.simm.desktop.server/request`. The text is only in the log of the server, because it can tell what people wrote.

Use `simmis_work{phase="…"}` for counts and `simmis_work_oldest_seconds` for ages on open rooms.
A worker moves through `prepare` (including optional program `restore`), `execute`, optional `helpers` and `handover`,
`record`, optional `publish`, `settle` and optional `evaluate`. The other phases count separate
obligations. Do not add them up as a Run count.

- During execution the phase switches to `provider` for a tracked chat call, `tool` for a single
  tool execution and `checkpoint` for a checkpoint attempt. The histogram
  `simmis_run_stage_seconds{stage="…"}` times these intervals on top-level workers, including
  failures. A provider interval includes dispatch checks and streaming. A checkpoint attempt
  can skip writing. These counts cannot establish spend or durability.
- `answer` counts published requests still awaiting a person. `recovery` counts rooms blocked by a failure.
- `source` measures an active scheduled read. Schedule ages measure lateness from the next effective
  check. A wiki waiting for review, capacity or a configuration change is reported under `review`,
  `capacity` or `held`. Other overdue checks appear under `due`. The alert requires more than
  five minutes of lateness for five consecutive minutes.
- Check increases in `simmis_operation_failures_total` by `stage` and `reason`, then look for
  `is.simm.desktop.incident/failure` in that instance's journal at the same time. Repeated clock
  faults are logged on transition. The counts do not establish whether an effect took place.

### Investigate a missing reply

Use the operation failures panel to find the stage and reason on the affected instance. The
counter resets on restart. Match the incident time and Run ID in the restricted journal to
the Run receipt and room history before deciding whether to intervene.

| Failed stage | What to check |
|---|---|
| `restore` | The agent could not resume its programs before hire. Check the workspace. |
| `handover` | The agent finished. Verify the saved program state before resuming. |
| `evidence`, `receipt`, `record-result` | Execution may have settled. Check the native receipt and whether the room journal already contains the result. |
| `publish`, `request`, `reply` | Check access, the original request and reply construction. Scheduled source reads can also report `request`. |
| `post` | Delivery is uncertain. Check the recorded response ID in the room. |
| `acknowledge` | Insertion returned successfully. The journal may lack confirmation. Recovery reuses the response ID. |

A missing reply alone is never a reason to hire the agent again. A `usage` failure concerns
the periodic instance meter. Check writes to the usage database separately from Run settlement.

### Diagnose scheduling and machine pressure

With `SIMMIS_ROOM_DISPATCH=1`, Spindel rotates between rooms with pending submissions. Forking
does not buy another place. The queue includes drainers and submitted operations. Inline turns
bypass it. Each worker need only enter for the next to start. A slow tool therefore does not
hold the rotation. This gives neither a CPU reservation nor a response deadline.

- `simmis_dispatch_queued` and `simmis_dispatch_oldest_seconds` show work waiting to start.
  For average wait over five minutes divide the rate of `simmis_dispatch_wait_seconds_total`
  by the rate of `simmis_dispatch_started_total` when there were starts.
- `simmis_fence_seconds` separates waiting for the instance lock (`phase="wait"`) from
  time inside it (`phase="held"`). Group by `stage` to distinguish a post, a workspace
  read, an observation after the long poll, and the final response check. Direct text
  saves report `save-check` and `save-publish` separately. Planning happens between them.
  Other ordinary requests are grouped as `command`, `mcp` or `other`. One request can
  have several stages. Background work and some routes are outside this measurement.
- Compare `simmis_cpu_seconds_total`, `simmis_cpu_throttled_seconds_total`,
  `simmis_cpu_limit_cores` and `simmis_memory_events_total` for `scope="instance"` and
  `scope="pool"`. The instance includes its pool. A rise in `event="oom_kill"` means the
  kernel killed a process. Check `simmis_pool_memory_used_bytes` against
  `simmis_pool_memory_limit_bytes`. Missing controllers and unlimited ceilings omit samples.
- With slots configured, `simmis_pool_occupied` counts distinct resident accounts against
  `simmis_pool_slots`. An idle live machine counts. A full pool may still be serving all
  demand. Watch for repeated increases in `simmis_pool_refusals_total` before resizing.
  This counter covers refusals by this server's Ableger runtime only.

The others are those of [Datahike](https://github.com/replikativ/datahike/blob/main/doc/http-routes.md#prometheus-metrics) and of Java.

### Private connector health

Compare rates for `simmis_connector_operations_total` by `stage` and
`outcome` with the `simmis_connector_operation_seconds` histogram by stage.
For example, compare connection starts (`connect`) with successful returns
(`callback`), then look for failures during `mirror-browse`, `mirror-select`,
`mirror-refresh` and `mirror-scheduled`. Include `busy` and `denied`
when looking for blocked attempts. Check `connection-check`,
`mirror-schedule-start` and `mirror-schedule-stop` for setup problems.
For `mirror-publish`, separate
verified success (`synced`) from `conflict`, `unverified` and `awaiting-upload`.
Duration includes time spent waiting for approval and provider responses.

These are completed attempts. A person can retry or stop at any point.
The counts cannot identify individual journeys or prove abandonment.
Investigate exceptions by time and operation in the restricted log or journal.
Keep account names, file paths, contents and provider responses out of labels.

### Optional local diagnostic journal

Give each server a private directory on local storage with its own enforced quota
outside the data volume. Rotation keeps up to seven segments of roughly 64 MiB
each. Allow headroom for a batch and filesystem metadata. The journal needs no
listener or metrics token. An invalid directory or another writer prevents startup.

With Docker, start the instance once without journaling. On a standard Linux Docker
host, `docker compose exec -T simmis cat /data/.users` gives the numeric owner and
group for that instance. With an externally managed user namespace use its host mapping.
Provision the directory for that owner with mode 0700. Set `SIMMIS_JOURNAL_PATH`
to its absolute host path in the project's `.env`. Add the [journal overlay](../deploy/diagnostics.yaml)
to the same Compose project and keep your existing overlays. For example, with limits enabled run

```sh
docker compose -f compose.yaml -f deploy/limits.yaml -f deploy/diagnostics.yaml up -d
```

The overlay requires an existing path. It does not create a filesystem quota.
For a source installation, set `SIMMIS_DIAGNOSTICS_DIR` to the directory
before running `scripts/desktop.sh`.

Warnings and errors retain event ID, source, time and optional Run ID,
stage, reason and exception class. The ordinary log still receives original
events and needs its own access and retention controls. The journal can
drop entries during overload or storage failure. With monitoring enabled,
compare `simmis_diagnostics_queued` to `simmis_diagnostics_capacity` and check
`simmis_diagnostics_disk_free_bytes` against `simmis_diagnostics_disk_size_bytes`.
These are filesystem values. Check separately for a tighter quota. After freeing space,
confirm `simmis_diagnostics_written_total` advances at the next warning. The writer can
stay alive through a failed batch. Check `simmis_diagnostics_up` and increases in
`simmis_diagnostics_dropped_total` or `simmis_diagnostics_failures_total`.

To count recent incidents, SSH to the host and start a separate
`clojure -M:diagnostics` from `desktop/` with `SIMMIS_DIAGNOSTICS_DIR` set to the host path and read access to the files.
This scans retained EDN files. A rotation can remove older files during the scan.

```clojure
(require '[replikativ.logging.journal :as journal])
(let [end (System/currentTimeMillis)]
  (journal/project-reduce (System/getenv "SIMMIS_DIAGNOSTICS_DIR")
                          (- end 3600000) end [[:kind] [:stage] [:reason]]
                          (fn [counts key] (update counts key (fnil inc 0))) {}))
```

For repeated queries use the [logging project](https://github.com/replikativ/logging)
with `clojure -M:lmdb` on the operator machine. Give each journal a separate, existing, private
local cache directory outside the instance quota. Read a local journal or a local copy.
Only the operator process needs LMDB. The first reduction builds the cache and later calls
refresh it, including removal of rotated segments.

```clojure
(require '[replikativ.logging.index :as index])
(index/project-reduce (System/getenv "SIMMIS_DIAGNOSTICS_DIR")
                      (System/getenv "SIMMIS_LOG_CACHE")
                      0 Long/MAX_VALUE [[:kind] [:stage] [:reason]]
                      (fn [counts key] (update counts key (fnil inc 0))) {})
```

### With charts and alerts in Telegram

[`deploy/watch`](../deploy/watch/compose.yaml) has Prometheus, Grafana and Alertmanager set up for this, with
[rules](../deploy/watch/alerts.yml) for instances, certificates and the computer. It takes about 350 MB of memory. It asks over
https like anybody else, so it can watch several instances and run on another computer. On the same one it
cannot tell you that the whole computer is gone.

```sh
cd deploy/watch
mkdir local
cp instance.example.yml local/instance-company.yml   # for each instance: its name and its SIMMIS_METRICS_TOKEN
cp sites.example.yml local/sites.yml                 # what has to answer
echo "GRAFANA_PASSWORD=$(openssl rand -hex 12)" > .env
docker compose up -d
```

For Telegram create a bot with @BotFather, add it to a group, and put its token into `local/telegram-token` and the id of
the group into `local/telegram-chat`. The programs in these containers have users of their own and must be able to read
`local`, so keep other people of the computer out of the directory above it, with `chmod 700 .`.

Grafana listens on this computer only. From another, use `ssh -L 47600:127.0.0.1:47600 server`, open
<http://127.0.0.1:47600> and sign in as `admin`. After changing a file, use `docker compose restart`.

### Checking an alert

First match the instance and the time. In Grafana, use Explore with the Prometheus source.
Check both `up` for the instance job and `probe_success` for its readiness URL. A missing
series can mean a missing target. Check that every instance has both entries in `local`.

| What you see | What to check |
|---|---|
| Readiness fails, measurements work | Look for `is.simm.desktop.health/full`, `closed` or `unreadable` in the server log. Check the data disk before restarting. |
| Readiness works, measurements fail | Check the scrape address and token. A missing token on the server gives 404 and a wrong one gives 401. |
| Both fail | Check the monitoring machine, network, proxy, certificate and instance process. A failure of the monitoring machine itself needs an independent check. |
| A Run fails or stops responding | Have a room member inspect Activity and the outcome. Check the log for the same time. The Run counter counts execution outcomes before the result is saved. It cannot confirm publication or settlement, or detect a stuck Run. |
| Usage cannot be written | Look for `is.simm.desktop.usage/unwritten`. Check database readiness and free space. The meter retries on the next cycle. Use the hourly records for usage, never a sum of Prometheus samples. |

The computer panels and filesystem alerts describe **the computer running the monitoring stack**.
For each Simmis instance check `simmis_disk_free_bytes / 1073741824` for GiB left on its own data disk.
The DataSpace alerts use this gauge independently of the computer alerts. Readiness can still be green
when there is too little space to start programs.

`simmis_runs_active` includes top-level model workers waiting for helpers. The latter also appear in
`simmis_runs_waiting_for_helpers`. The longest time since a worker started or last reported a step,
text or helper wait change is `simmis_run_silence_seconds`. A long tool call can be quiet, so this is
a clue for investigation. It does not trigger an alert. With no workers it reads zero.

Konserve metrics use `store_id="all"` across the instance. Operation, backend and level still distinguish
the work. Update any queries that filter individual store ids. Datahike still reports database ids.

On the instance host, use `docker compose logs --since 15m --timestamps simmis`. Keep logs private.
They can contain customer data or exception text. Share only the event kind, time, impact and action
in the monitoring group. Check the Docker logging driver's rotation and retention independently of
Prometheus. The supplied Prometheus limits are 60 days and 4 GB, whichever comes first.

After an intervention, check that both targets have recovered and that the affected work can proceed.
An alert clearing does not prove that a particular operation succeeded. Check its receipt before retrying
anything that could have an external effect.

## Calls

[`deploy/meet`](../deploy/meet/compose.yaml) runs [Jitsi](https://jitsi.org) for the button **Join room call**. One of them
can serve several instances. You need a name of its own for it, such as `meet.example.com`, and UDP port 10000 open for
sound and video. It takes about 550 MB of memory.

```sh
cd deploy/meet
./setup.sh https://meet.example.com 203.0.113.7   # its address, and the public IP address of this computer
docker compose up -d
```

`setup.sh` makes the secrets. Copy the lines of `simmis.env` into the `.env` of each instance and run `docker compose up -d` there.
Then let the web server with the certificate forward `meet.example.com` to `127.0.0.1:47700`, WebSockets included. If that
is the proxy of `deploy/https.yaml`, add `deploy/meet/https.yaml` to `COMPOSE_FILE` instead.

- **Who gets in:** only somebody with an invitation, which Simmis gives to the people of a room when they join. It is for this
  room and lasts five minutes. Whoever has the secret in `simmis.env` can make invitations to every call, so instances that
  share a Jitsi must trust each other's administrators.
- **What it reaches:** sound and video go through this server, encrypted on the way to it and from it, and not to a server of Jitsi or
  anybody else. Nothing is recorded unless you add the recorder below.
- **Moderator** is who joins first. That person can mute and remove others.

`MEET_PORT` and `MEET_MEDIA_PORT` in its `.env` change the ports.

### Transcripts

Add `transcription` as the last word for `setup.sh`, or set `COMPOSE_PROFILES=transcription` in its `.env`. Speech then
becomes text on this computer, with the model [Parakeet Ultra](https://huggingface.co/moondream/parakeet-ultra) in
[`deploy/meet/speech`](../deploy/meet/speech/server.py). It hears by itself which of 25 European languages somebody speaks.
It takes 2 GB of disk, up to 2 GB of memory, and four processors while people speak. `MEET_SPEECH_CPUS` in `.env` names another
number. The first start loads 740 MB from Hugging Face. Nothing that people say leaves this computer or is written into a log.

On a server with an AMD EPYC and four processors for it, sentences read aloud appeared 1.2 seconds after their end with three
people who all speak at once, and 2.1 seconds with eight. Of the words 4 % were wrong in English, 7 % in German and 6 % in French.
Expect more mistakes in real calls, most of all in names.

The same program writes down voice messages, recordings and shared screens in Simmis. `setup.sh` puts its address, `SIMMIS_SPEECH_URL`,
into `simmis.env`, and `deploy/meet/simmis.yaml` connects the two, so start the calls before Simmis. A Simmis outside of a container reaches it at
`ws://127.0.0.1:8011`, or the port that `MEET_SPEECH_PORT` names.

A call is written down unless somebody in it turns that off, see [Meeting notes](desktop.md#meeting-notes-and-screen-recordings).
For the finished text to come into the room, add `deploy/meet/simmis.yaml` to the `COMPOSE_FILE` of the instance. It can
read the transcripts of all calls of this Jitsi, so do this for one instance only. The files stay in
`deploy/meet/transcripts` until you delete them.

To see what is said while people still speak, also name the Simmis that shows it:

```sh
./setup.sh https://meet.example.com 203.0.113.7 transcription https://simmis.example.com
```

The transcriber then sends each finished sentence there. Its address ends in the secret `SIMMIS_CALL_SPEECH_SECRET` of
`simmis.env`, because the transcriber cannot send it in another way. If your web server keeps a log of requests, turn that off for
`/calls/speech/`. The proxy of `deploy/https.yaml` keeps none. To add this to calls that you have already, write the secret into
the `.env` of Simmis, and this line into `deploy/meet/transcriber.properties`:

```properties
org.jitsi.jigasi.transcription.SEND_JSON_REMOTE_URLS=https://simmis.example.com/calls/speech/<the secret>
```

Jitsi [plans to remove](https://jitsi.github.io/handbook/docs/devops-guide/transcription/) this transcriber for one that
gets the sound from its video bridge. We stay with the version in `compose.yaml` until that is ready for one's own server.

### Recordings

Add `recording` as well, as in `./setup.sh https://meet.example.com 203.0.113.7 transcription,recording https://simmis.example.com`.
[Jibri](https://github.com/jitsi/jibri) then joins a call as a hidden browser and films what everybody sees and hears. When
it is over, Simmis moves the video into the Memory of the room. For this it also needs `deploy/meet/simmis.yaml` in the
`COMPOSE_FILE` of the instance. As with transcripts, do this for one instance only.

- **One call at a time.** In a second call people read that it is not recorded. Its transcript is not affected.
- **What it takes:** 3 GB for the image, up to 3 GB of memory and three processors, or as many as `MEET_RECORDER_CPUS` says.
  In our trial an hour was about 300 MB. A video needs its size twice for a moment, and Simmis keeps 2 GB of its disk free. If
  there is less, the video waits in `deploy/meet/recordings` until there is room.
- **What is left there:** nothing, once the video is in the Memory. If the computer stops during a recording, its
  incomplete file stays. Delete it yourself.

For calls that you have already, write these lines into `deploy/meet/.env`, each password from `openssl rand -hex 32`, and
`SIMMIS_RECORDINGS_DIR=/recordings` into the `.env` of Simmis. Then `mkdir recordings`,
`chmod 777 recordings` and start both again:

```sh
COMPOSE_PROFILES=transcription,recording
MEET_TRANSCRIPTION=1
MEET_RECORDING=1
MEET_JIBRI_PASSWORD=...
MEET_RECORDER_PASSWORD=...
```

### Keep it safe

The versions of Jitsi are written in `compose.yaml`. After an update of Simmis run `docker compose up -d --build` in `deploy/meet`, which
ends calls for a moment. Then join real calls, and try to get in without a right to:

```sh
npm ci --prefix desktop
CHROME_BIN=/usr/bin/chromium node scripts/check-meet.cjs deploy/meet/simmis.env   # with RECORD=1 before it also a recording
```

## Which gVisor

On x86-64 the container has [simVisor](https://github.com/replikativ/simvisor/blob/simvisor/SIMVISOR.md), our fork of gVisor,
which saves only the memory that programs changed, so keeping and copying them is fast and
takes less disk. It is experimental. To go back to the official release, build with
`docker compose build --build-arg GVISOR_BUILD=official` and start again.
Programs that ran are started anew after such a change. ARM64 always has the official release.

## What the container may do

| Right | What for |
|---|---|
| `SYS_ADMIN` | gVisor creates namespaces and mounts for each sandbox. |
| `pivot_root`, in `seccomp.json` | gVisor leaves the files of the container. All else is Docker's own list. |
| No AppArmor profile | Docker's forbids mounts. |

Only [`start.sh`](../deploy/start.sh) has these rights on the computer. Before it starts the server it
enters a user namespace, where root is a user without any rights outside. Each instance has 65536 users of its
own, noted in `/data/.users`. Docker needs no setting for that. The programs of agents run in gVisor on top.

`docker compose run --rm simmis bash` gives you a shell with exactly the rights of the server. `docker compose exec`
enters as the root that Docker starts with.
