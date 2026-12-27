#!/bin/sh
# The first process of the container: a control group for the programs of rooms, then the server.
set -eu
groups=/sys/fs/cgroup
[ "$(stat -fc %T $groups)" = cgroup2fs ] || { echo "Simmis needs control groups version 2, and a cgroup namespace of its own." >&2; exit 1; }
[ -w $groups/cgroup.procs ] && mkdir -p $groups/server 2>/dev/null || mount -o remount,rw $groups
mkdir -p $groups/server $groups/machines
# A group that has groups with limits has no processes of its own. Some of these are over by the time they move.
while read -r process; do echo "$process" >$groups/server/cgroup.procs; done 2>/dev/null <$groups/cgroup.procs || true
echo $$ >$groups/server/cgroup.procs
echo "+memory +cpu" >$groups/cgroup.subtree_control

if awk '$1 == 0 && $2 == 0 { found = 1 } END { exit !found }' /proc/self/uid_map; then
  echo "WARNING: root in this container is root of the computer. See doc/deploy.md to give the container users of its own." >&2
fi
if [ -z "${SIMMIS_MACHINES:-}" ]; then
  # simVisor saves only what changed
  case "$(/opt/gvisor/runsc --version)" in *-simvisor*) incremental=true ;; *) incremental=false ;; esac
  export SIMMIS_MACHINES="{:runsc \"/opt/gvisor/runsc\" :store \"/data/machines\" :cgroup \"$groups/machines\" :incremental? $incremental}"
fi
cd /simmis
exec ./scripts/desktop.sh --built
