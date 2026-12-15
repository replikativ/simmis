#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
case "${1:-test}" in
  test)  args=(is.simm.intake.room-test) ;;
  restart) args=(is.simm.intake.process-test) ;;
  smc)   args=(is.simm.intake.inference) ;;
  live)  args=(is.simm.intake.room-test live) ;;
  demo)  args=(is.simm.intake.ui) ;;
  *) echo "usage: $0 [test|restart|smc|live|demo]" >&2; exit 2 ;;
esac
root=$(mktemp -d)
trap 'rm -rf -- "$root"' EXIT
export DVERGR_HOME="$root/home"
if [[ ${1:-} == restart ]]; then
  for phase in seed interrupt restore; do
    clojure -J-Djdk.virtualThreadScheduler.parallelism=32 -M:test -m "${args[@]}" "$phase" "$root"
  done
  exit 0
fi
case "${1:-test}" in
  smc)    aliases=-M ;;
  demo)   aliases=-M:examples ;;
  *)      aliases=-M:test ;;
esac
clojure -J-Djdk.virtualThreadScheduler.parallelism=32 "$aliases" -m "${args[@]}"
