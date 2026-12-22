#!/usr/bin/env bash
# Offline acceptance suite. Only source-level dependency tests use siblings.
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
    spindel)
      cd ../spindel
      revision spindel
      clojure -M:test -n org.replikativ.spindel.tests.core-test \
        -n org.replikativ.spindel.tests.track-deltas-test \
        -n org.replikativ.spindel.tests.await-op-test \
        -n org.replikativ.spindel.tests.work-test ;;
    dvergr|harness|runtime)
      cd ../dvergr
      revision dvergr
      # A single Kaocha invocation avoids loading the entire test tree twice.
      targets=()
      if [[ $1 != harness ]]; then
        targets+=(
          dvergr.runtime.group-commit-bus-test
          dvergr.runtime.durable-cursor-bus-test
          dvergr.room.store.memory-test
          dvergr.room.store.datahike-test
          dvergr.agent.sci-program-test
          dvergr.agent.review-test
          dvergr.agent.conversation-capture-test
          dvergr.chat.compaction-test
          dvergr.discourse.attention-test
          dvergr.discourse.llm-test
          dvergr.discourse.llm-budget-test
          dvergr.discourse.llm-turn-test
          dvergr.resource.wallet-closure-test
          dvergr.model.reservation-test
          dvergr.agent.spend-test
          dvergr.model.codex-subscription-test
          dvergr.chat.agent-test/provider-failure-does-not-turn-previous-known-usage-into-a-complete-total
          dvergr.fork-settlement-test
          dvergr.effects-test
          dvergr.room.effect-test
          dvergr.room.communication-test
          dvergr.room.program-test
          dvergr.room.delivery-test
          dvergr.room.capabilities-test
          dvergr.room.resident-test
          dvergr.room.continuation-test
          dvergr.room.ownership-test
          dvergr.room.commit-test
          dvergr.agent.run-test/room-effects-require-the-original-admitted-run
          dvergr.agent.run-test/cancelling-an-owned-run-cancels-its-task-and-ends-it-after-the-join
          dvergr.replay-contract-test
          dvergr.runtime.peer-bus-review-test
          dvergr.prepared-room-registration-test
          dvergr.rooms-orphans-test
          dvergr.agent.run-test/runs-a-stopped-process-left-running-are-failed-when-the-room-opens
          dvergr.agent.resume-funding-test
          dvergr.exact-room-close-test
        )
      fi
      if [[ $1 != dvergr ]]; then
        targets+=(
          dvergr.chat.agent-test/tool-usage-preserves-uncertainty
          dvergr.chat.agent-test/context-limit-stops-before-dispatch
          dvergr.chat.agent-test/room-speaker-drives-the-turn-harness
          dvergr.agent.program-test/measured-model-failure-is-not-an-unmeasured-provider-call
          dvergr.agent.program-test/controlled-stop-persists-failure-and-accounted-usage-without-output-nudging
          dvergr.agent.program-test/llm-program-lifts-the-native-turn-loop
          dvergr.agent.program-test/a-protocol-run-spends-its-own-dispatch-admissions
          dvergr.agent.program-test/llm-worker-enforces-dispatch-authority-and-returns-only-unused-units
          dvergr.agent.run-resume-test/a-stopped-run-continues-from-its-last-turn
          dvergr.agent.run-resume-test/a-resumed-run-keeps-the-limits-its-original-hire-set
          dvergr.agent.run-resume-test/programmed-hire-pauses-and-resumes-at-the-funded-step
          dvergr.agent.run-resume-test/resuming-a-speaker-does-not-buy-another-output-reminder
          dvergr.agent.run-resume-test/a-programmed-pause-cannot-certify-an-evaluation
          dvergr.agent.run-resume-test/only-explicit-host-resume-can-pass-an-unanswered-gap
          dvergr.agent.program-test/missing-output-reminder-uses-one-ordinary-readmission
          dvergr.agent.program-test/llm-program-settles-at-budget-boundary
          dvergr.agent.program-test/cancellation-between-model-steps-does-not-start-another-step
          dvergr.sandbox.agent-programming-test/nested-sci-harness-inspects-only-its-run-tree
          dvergr.agent.evaluation-acknowledgement-test/jsonl-distinguishes-verdicts-and-faults-with-the-same-status
          dvergr.agent.evaluation-acknowledgement-test/capped-effect-log-preserves-totals-and-reports-loss-in-jsonl
        )
      fi
      args=()
      for target in "${targets[@]}"; do args+=(--focus "$target"); done
      clojure -M:test "${args[@]}" ;;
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
    resident) cd runtime; clojure -M:test -m is.simm.desktop.suite ;;
    resident-browser) ./scripts/test-resident-desktop.sh ;;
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
    baseline|replacement) groups+=(memory schemas simulation programs coding experiments resident resident-browser) ;;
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
