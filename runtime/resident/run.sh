#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
root=$(mktemp -d)
trap 'rm -rf -- "$root"' EXIT
export DVERGR_HOME="$root/home"
case "${1:-resident}" in
  programs|walkthrough)
    if [[ $1 == programs ]]; then
      args=(is.simm.rooms.programs-test)
    else
      args=(is.simm.examples.team-walkthrough "$root")
    fi
    clojure -J-Djdk.virtualThreadScheduler.parallelism=32 -M:test -m "${args[@]}"
    exit 0 ;;
  resident|team) suite="${1:-resident}" ;;
  *) echo "usage: $0 [resident|team|programs|walkthrough]" >&2; exit 2 ;;
esac
for phase in seed replace verify; do
  clojure -J-Djdk.virtualThreadScheduler.parallelism=32 -M:test \
    -m is.simm.simulation."${suite}"-test "$phase" "$root"
done
