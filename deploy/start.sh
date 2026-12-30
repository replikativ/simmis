#!/bin/sh
# The first process of the container. It begins as root of the computer, with the right to make namespaces, and
# gives that up: the server runs as root of a user namespace of its own, whose users mean nothing outside.
# With arguments it runs them there instead: docker compose run --rm simmis bash
set -eu
groups=/sys/fs/cgroup

if [ "${1:-}" != inside ]; then
  [ "$(stat -fc %T $groups)" = cgroup2fs ] || { echo "Simmis needs control groups version 2, and a cgroup namespace of its own." >&2; exit 1; }
  # Check the mounted filesystem before assigning ownership or writing any data.
  if [ -n "${SIMMIS_DATA_MAX_MIB:-}" ]; then
    case "$SIMMIS_DATA_MAX_MIB" in
      0*|*[!0-9]*|??????????*) echo "Set SIMMIS_DATA_MAX_MIB to a positive decimal integer" >&2; exit 1 ;;
    esac
    blocks=$(stat -f -c %b /data)
    size=$(stat -f -c %S /data)
    bytes=$((blocks * size))
    if [ "$bytes" -le 0 ] || [ "$bytes" -gt "$((SIMMIS_DATA_MAX_MIB * 1048576))" ]; then
      echo "Data filesystem reports $bytes bytes, expected at most $SIMMIS_DATA_MAX_MIB MiB. Check the volume." >&2
      exit 1
    fi
  fi

  # A control group for the programs of rooms. One that has groups with limits has no processes of its own.
  [ -w $groups/cgroup.procs ] && mkdir -p $groups/server 2>/dev/null || mount -o remount,rw $groups
  mkdir -p $groups/server $groups/machines
  # Some of these are over by the time they move
  while read -r process; do echo "$process" >$groups/server/cgroup.procs; done 2>/dev/null <$groups/cgroup.procs || true
  echo $$ >$groups/server/cgroup.procs
  echo "+memory +cpu" >$groups/cgroup.subtree_control

  # Bound all machines together before delegating their child groups to Ableger.
  if [ -n "${SIMMIS_POOL_MIB:-}${SIMMIS_POOL_MCPU:-}${SIMMIS_POOL_SLOTS:-}" ]; then
    fail() { echo "Machine pool: $*" >&2; exit 1; }
    [ -z "${SIMMIS_MACHINES:-}" ] || fail "choose either the managed pool or custom SIMMIS_MACHINES"
    for value in "${SIMMIS_POOL_MIB:-}" "${SIMMIS_POOL_MCPU:-}"; do
      case "$value" in ''|0*|*[!0-9]*|??????????*) fail "set both limits to positive decimal integers" ;; esac
    done
    if [ -n "${SIMMIS_POOL_SLOTS:-}" ]; then
      case "$SIMMIS_POOL_SLOTS" in 0*|*[!0-9]*|??????????*) fail "set slots to a positive decimal integer" ;; esac
      [ "$((SIMMIS_POOL_MCPU / SIMMIS_POOL_SLOTS))" -ge 10 ] || fail "each slot needs at least 10 millicpus"
    fi
    bytes=$((SIMMIS_POOL_MIB * 1048576))
    quota=$((SIMMIS_POOL_MCPU * 100))
    total=$(cat "$groups/memory.max")
    [ "$total" = max ] || [ "$bytes" -lt "$total" ] || fail "leave memory for the server"
    read -r cpu period <"$groups/cpu.max"
    [ "$cpu" = max ] || [ "$((quota * period))" -lt "$((cpu * 100000))" ] || fail "leave CPU for the server"
    echo "$bytes" >"$groups/machines/memory.max"
    echo "$quota 100000" >"$groups/machines/cpu.max"
    echo "Instance memory.max=$total cpu.max=$cpu $period. Machines memory.max=$(cat "$groups/machines/memory.max") cpu.max=$(cat "$groups/machines/cpu.max")"
  fi

  # Docker or Podman may have given the container users of its own already
  if awk '$1 == 0 && $2 == 0 { found = 1 } END { exit !found }' /proc/self/uid_map; then
    # Every instance has other users. They stay the same, because its files belong to them.
    users=$(cat /data/.users 2>/dev/null || true)
    case "$users" in
      '') users=$((1073741824 + $(od -An -N2 -tu2 /dev/urandom) % 16384 * 65536))
          chown -R $users:$users /data
          echo $users >/data/.users ;;
      *[!0-9]*) echo "/data/.users is damaged" >&2; exit 1 ;;
    esac
    [ "$users" -ge 1073741824 ] && [ "$users" -lt 2147483648 ] || { echo "/data/.users is damaged" >&2; exit 1; }
    chown $users:$users $groups/cgroup.procs $groups/server/cgroup.procs $groups/machines $groups/machines/cgroup.*
    # The Clojure launcher takes the classpath that was prepared only in a project that it may write
    chown $users:$users /simmis/desktop && chown -R $users:$users /simmis/desktop/.cpcache
    # What a developer changes while it runs, see dev.yaml
    if [ -n "${SIMMIS_DEV:-}" ]; then
      mkdir -p /simmis/desktop/target /simmis/desktop/.shadow-cljs
      chown -R $users:$users /root /simmis/desktop/target /simmis/desktop/.shadow-cljs
    fi
    # Linux lets a namespace mount /proc only when nothing of it is covered, and Docker covers some. The files
    # below belong to the root that we stop being.
    awk '$5 ~ "^/proc/" { print $5 }' /proc/self/mountinfo | sort -r | while read -r covered; do umount "$covered"; done
    rm -f /run/unmapped /run/mapped
    mkfifo -m 666 /run/unmapped /run/mapped
    # Only a process outside of the new namespace may say who its users are
    { read -r _ </run/unmapped
      echo "0 $users 65536" >/proc/$$/uid_map
      echo "0 $users 65536" >/proc/$$/gid_map
      echo >/run/mapped; } &
    exec unshare --user --mount --keep-caps sh -c 'echo >/run/unmapped; read -r _ </run/mapped
      exec setpriv --reuid 0 --regid 0 --clear-groups --inh-caps=-all "$0" inside "$@"' "$0" "$@"
  fi
fi

[ "${1:-}" != inside ] || shift
if [ -z "${SIMMIS_MACHINES:-}" ]; then
  # simVisor saves only what changed
  case "$(/opt/gvisor/runsc --version)" in *-simvisor*) incremental=true ;; *) incremental=false ;; esac
  export SIMMIS_MACHINES="{:runsc \"/opt/gvisor/runsc\" :store \"/data/machines\" :images \"/data/images\" :cgroup \"$groups/machines\" :incremental? $incremental${SIMMIS_POOL_SLOTS:+ :account-slots $SIMMIS_POOL_SLOTS}}"
fi
if [ -n "${SIMMIS_URL:-}" ]; then
  live=wss://${SIMMIS_URL#https://}
else
  unset SIMMIS_URL
  live=ws://127.0.0.1:$SIMMIS_DESKTOP_PORT
fi
# The proxy finds both ports in the network of these containers
export SIMMIS_LISTEN=0.0.0.0 SIMMIS_LIVE_PORT=47297 SIMMIS_LIVE_URL="${live%/}/live/"
# What sign-in.sh installs comes last, so that it replaces nothing of the image
export HOME=/data/home PATH="$PATH:/data/tools/bin"
mkdir -p "$HOME" "$CODEX_HOME"
cd /simmis
[ $# = 0 ] || exec "$@"
# Images that add-image.sh has replaced or that somebody took away. What ran with them starts anew.
if [ -d /data/images/.files ]; then
  exec 9>/data/images/.lock; flock 9
  for files in /data/images/.files/*; do
    kept=
    for name in /data/images/*; do [ "$(readlink -f "$name")" != "$files" ] || kept=yes; done
    [ -n "$kept" ] || rm -rf "$files"
  done
  exec 9>&-
fi
if [ -n "${SIMMIS_DEV:-}" ]; then
  rm -f desktop/target/watch/js/app.js
  ./scripts/build.sh watch </dev/null &
  echo "Building the browser client"
  until [ -s desktop/target/watch/js/app.js ]; do kill -0 $! || exit 1; sleep 1; done
  exec ./scripts/desktop.sh --repl
fi
exec ./scripts/desktop.sh --built
