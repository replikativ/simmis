#!/usr/bin/env bash
# Offline acceptance suite.
set -euo pipefail
cd "$(dirname "$0")/.."
root=$(mktemp -d)
trap 'rm -rf -- "$root"' EXIT
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -Djdk.virtualThreadScheduler.parallelism=32"
revision() {
  if [[ -e .git ]]; then
    printf '%s %s\n' "$1" "$(git describe --always --dirty --exclude='*')"
  fi
}
revision simmis
run() (
  set -e
  echo "=== $1 ==="
  export DVERGR_HOME="$root/$1"
  case "$1" in
    raster)
      cd runtime
      clojure -M:test:raster-test -e "(require 'is.simm.simulation.raster-test)
        (System/exit (if (clojure.test/successful? (clojure.test/run-tests
          'is.simm.simulation.raster-test 'is.simm.simulation.dynamics-test)) 0 1))" ;;
    takeover)
      cd runtime
      local_dir=$(mktemp -d "$root/takeover-XXXXXXXX")
      clojure -P -M:test
      clojure -M:test -m is.simm.rooms.ownership-probe original "$local_dir" &
      first=$!
      if ! clojure -M:test -m is.simm.rooms.ownership-probe successor "$local_dir"; then
        kill "$first" 2>/dev/null || true
        wait "$first" || true
        exit 1
      fi
      wait "$first" ;;
    memory)
      cd runtime
      clojure -M:test -e "(require 'is.simm.memory-test)
        (System/exit (if (clojure.test/successful? (clojure.test/run-tests 'is.simm.memory-test)) 0 1))" ;;
    schemas) cd runtime; clojure -M:test -m is.simm.schema.managed-test ;;
    experiments)
      cd runtime
      clojure -M:test -e "(require 'clojure.test)
        (let [suites '[is.simm.reference-memory-test is.simm.wiki-eval-test
                       is.simm.workflow-eval-test is.simm.shop-test]]
          (run! require suites)
          (let [result (apply clojure.test/run-tests suites)]
            (System/exit (if (and (pos? (:test result)) (clojure.test/successful? result)) 0 1))))" ;;
    coding)
      cd runtime/coding
      clojure -M:test -e "(require 'clojure.test 'is.simm.simulation.coding.rss-test)
        (let [result (clojure.test/run-tests 'is.simm.simulation.coding.rss-test)]
          (System/exit (if (and (pos? (:test result)) (clojure.test/successful? result)) 0 1)))" ;;
    formal) cd formal; clojure -M:check ;;
    resident) cd runtime; clojure -M:test -m is.simm.desktop.suite ;;
    resident-browser) ./scripts/test-desktop.sh ;;
    simulation) cd runtime; clojure -M:test -m is.simm.simulation.suite ;;
    programs) cd runtime; ./resident/run.sh programs ;;
    restart) cd runtime; ./resident/intake.sh restart ;;
    team) cd runtime; ./resident/run.sh team ;;
    *) echo "Unknown contract group: $1" >&2; exit 2 ;;
  esac
)
groups=()
for selection in "${@:-baseline}"; do
  case "$selection" in
    baseline) groups+=(formal memory schemas simulation programs coding experiments resident resident-browser) ;;
    *) groups+=("$selection") ;;
  esac
done
failed=()
for group in "${groups[@]}"; do
  set +e
  run "$group"
  result=$?
  set -e
  if (( result )); then failed+=("$group(exit=$result)"); fi
done
if (( ${#failed[@]} )); then
  echo "Failed groups: ${failed[*]}" >&2
  exit 1
fi
