#!/usr/bin/env bash
# Two disposable installations. No proxy, host ports, production .env or model credentials.
set -euo pipefail
cd "$(dirname "$0")/.."
mode=${1:-}
usage() { echo "Usage: $0 [--pressure [SECONDS] | --journal | --storage]" >&2; exit 2; }
export SIMMIS_TRIAL_SECONDS=0
case "$mode" in
  ""|--journal|--storage) (( $# <= 1 )) || usage ;;
  --pressure)
    if (( $# > 1 )); then
      [[ $# == 2 && $2 =~ ^[1-9][0-9]{0,2}$ ]] || usage
      export SIMMIS_TRIAL_SECONDS=$2
    fi ;;
  *) usage ;;
esac
lab=$(mktemp -d)
prefix="pair$(openssl rand -hex 6)"
export SIMMIS_MEMORY=2304m SIMMIS_CPUS=1 SIMMIS_POOL_MIB=512 SIMMIS_POOL_MCPU=500
export SIMMIS_POOL_SLOTS=""
if [[ $mode == --pressure ]]; then export SIMMIS_POOL_SLOTS=2; fi
export SIMMIS_IMAGE=${SIMMIS_IMAGE:-ghcr.io/replikativ/simmis:edge}
export SIMMIS_PORT=47295 SIMMIS_URL=""
cp compose.yaml "$lab"
mkdir "$lab/deploy"
cp deploy/{limits.yaml,seccomp.json} "$lab/deploy"
# Speed up startup for short correctness checks only. Timed trials use
# the same compiler settings as the deployed server.
export TRIAL_JVM_OPTIONS=-XX:TieredStopAtLevel=1
if (( SIMMIS_TRIAL_SECONDS )); then export TRIAL_JVM_OPTIONS=""; fi
cat >"$lab/check.yaml" <<'YAML'
services:
  simmis:
    network_mode: none
    restart: "no"
    environment:
      SIMMIS_ROOM_DISPATCH: "1"
      SIMMIS_TRIAL_SECONDS: "${SIMMIS_TRIAL_SECONDS}"
      SIMMIS_HEAP: 1280m
      SIMMIS_PROCESSORS: "1"
      JAVA_TOOL_OPTIONS: "${TRIAL_JVM_OPTIONS}"
      SIMMIS_METRICS_TOKEN: ${TEST_TOKEN}
YAML
# Only the disposable test containers get this initializer. An ordinary
# health request consumes a marker and produces one synthetic warning.
if [[ -n $mode ]]; then
  # Docker recreates tmpfs on restart. Create the private child as the mapped user each boot.
  sed -e '/^umask 077/a mkdir -m700 "$SIMMIS_DIAGNOSTICS_DIR"' -e 's/ -m is.simm.desktop.server / -i \/emit.clj -m is.simm.desktop.server /' scripts/desktop.sh >"$lab/start"
  cat >"$lab/emit.clj" <<'CLJ'
(require '[is.simm.desktop.health :as health] '[replikativ.logging :as log])
(alter-var-root #'health/service
                (fn [service]
                  (fn [& args]
                    (let [serve (apply service args)]
                      (fn [uri auth]
                        (when (.delete (java.io.File. "/data/emit"))
                          (log/warn ::rehearsal {:stage :post :body "omitted"}))
                        (serve uri auth))))))
CLJ
  if [[ $mode == --pressure ]]; then cat deploy/check-pressure.clj >>"$lab/emit.clj"; fi
  chmod 755 "$lab/start"
  chmod 644 "$lab/emit.clj"
  cat >>"$lab/check.yaml" <<'YAML'
      SIMMIS_DIAGNOSTICS_DIR: /data/journal/private
    tmpfs: ["/data/journal:size=8m,mode=1777"]
    volumes:
      - ./start:/simmis/scripts/desktop.sh:ro
      - ./emit.clj:/emit.clj:ro
YAML
fi
overlays=()
if [[ $mode == --storage ]]; then
  cp deploy/{data.yaml,start.sh} "$lab/deploy/"
  echo '      - ./deploy/start.sh:/simmis/deploy/start.sh:ro' >>"$lab/check.yaml"
  overlays=(-f "$lab/deploy/data.yaml")
  export SIMMIS_DATA_MAX_MIB=384
fi
compose() {
  local project=$1
  shift
  SIMMIS_DATA_VOLUME="$prefix$project" TEST_TOKEN=$(cat "$lab/$project.token") docker compose --env-file /dev/null -p "$prefix$project" \
    -f "$lab/compose.yaml" -f "$lab/deploy/limits.yaml" -f "$lab/check.yaml" "${overlays[@]}" "$@"
}
cleanup() {
  if (( $? != 0 )); then for project in a b; do compose "$project" logs --tail=35 simmis >&2 || true; done; fi
  for project in a b; do compose "$project" down -v || echo "Check $prefix$project" >&2; done
  if [[ $mode == --storage ]]; then
    for project in a b; do docker volume rm "$prefix$project" >/dev/null || true; done
  fi
  rm -rf "$lab"
}
for project in a b; do openssl rand -hex 24 >"$lab/$project.token"; done
trap cleanup EXIT
probe() {
  compose "$1" exec -T -e command="$2" -e low="${3:-}" simmis bash -se <<'SH'
set -uo pipefail
url=http://127.0.0.1:47295
curl -fsS "$url/health/live" >/dev/null
expected=200
if [[ $low ]]; then expected=503; fi
# Readiness is cached for five seconds. Do not retry the command itself.
for _ in {1..15}; do
  status=$(curl -sS -m 5 -o /dev/null -w '%{http_code}' "$url/health/ready")
  if [[ $status == "$expected" ]]; then break; fi
  sleep .5
done
test "$status" = "$expected" || { echo "Expected readiness $expected, got $status" >&2; exit 1; }
test "$(cat /sys/fs/cgroup/machines/memory.max)" = 536870912
test "$(cat /sys/fs/cgroup/machines/cpu.max)" = '50000 100000'
test "$(cat /sys/fs/cgroup/cpu.max)" = '100000 100000'
metrics=$(curl -fsS -H "Authorization: Bearer $SIMMIS_METRICS_TOKEN" "$url/prometheus")
grep -qx 'simmis_memory_limit_bytes 2415919104' <<<"$metrics"
grep -qx 'simmis_pool_memory_limit_bytes 536870912' <<<"$metrics"
grep -q '^simmis_dispatch_queued ' <<<"$metrics"
grep -Fxq 'simmis_cpu_limit_cores{scope="pool"} 0.5' <<<"$metrics"
if [[ -n ${SIMMIS_POOL_SLOTS:-} ]]; then
  grep -qx "simmis_pool_slots $SIMMIS_POOL_SLOTS" <<<"$metrics"
fi
post() {
  curl -fsS -H 'Content-Type: application/edn' -H "Origin: $url" -H "Authorization: Bearer ${token:-}" --data-binary @- "$url/$1"
}
token=$(post login </data/simmis/desktop/account.edn | sed -n 's/.*:token "\([^"]*\)".*/\1/p')
test -n "$token"
room=$(echo '{}' | post observe | sed -n 's/.*:rooms \["\([^"]*\)".*/\1/p')
test -n "$room"
cmd="{:op :post :room \"$room\" :command \"$command\" :text \"Rehearsal\"}"
receipt=$(echo "$cmd" | post command)
if [[ $low ]]; then
  grep -Fq ':error :space' <<<"$receipt"
  grep -qx 'simmis_disk_size_bytes 402653184' <<<"$metrics"
  grep -qx 'simmis_diagnostics_disk_size_bytes 8388608' <<<"$metrics"
  exit 0
fi
test "$receipt" = "$(echo "$cmd" | post command)"
grep -q ':message "' <<<"$receipt"
echo "$room $receipt"
SH
}
ready() {
  for _ in {1..180}; do
    if ! compose "$1" ps --status running -q simmis | grep -q .; then break; fi
    if compose "$1" exec -T simmis curl -fs --max-time 3 http://127.0.0.1:47295/health/ready >/dev/null; then return; fi
    sleep 2
  done
  echo "Instance $1 did not become ready" >&2
  return 1
}
if [[ $mode == --storage ]]; then
  # These two volumes lose their contents on stop. Use only in this test.
  for project in a b; do
    docker volume create --driver local --opt type=tmpfs --opt device=tmpfs --opt o=size=384m "$prefix$project"
  done
  if compose a run --rm --no-deps -T -e SIMMIS_DATA_MAX_MIB=383 simmis true >"$lab/mismatch" 2>&1; then
    echo "Accepted an oversized data filesystem" >&2; exit 1
  fi
  grep -F 'expected at most 383 MiB' "$lab/mismatch" || { cat "$lab/mismatch"; exit 1; }
fi
for project in a b; do compose "$project" up -d --no-build simmis; done
ready a
ready b
command_id=$(cat /proc/sys/kernel/random/uuid)
first=$(probe a "$command_id")
second=$(probe b "$(cat /proc/sys/kernel/random/uuid)")
test "${first%% *}" != "${second%% *}"
if [[ -n $mode ]]; then
  if [[ $mode == --pressure ]]; then source deploy/check-pressure.sh; fi
  source deploy/check-journal.sh
  if [[ $mode == --storage ]]; then
    compose a exec -T simmis bash -ec '
      test "$(stat -f -c %T /data)" = tmpfs
      test "$(stat -f -c %b /data)" -eq "$((402653184 / $(stat -f -c %S /data)))"
      dd if=/dev/zero of=/data/fill bs=1M count=160 status=none'
    retry=$(cat /proc/sys/kernel/random/uuid)
    echo "Check read access and write refusal on A"
    probe a "$retry" low
    probe b "$(cat /proc/sys/kernel/random/uuid)" >/dev/null
    compose a exec -T simmis rm /data/fill
    echo "Check write recovery on A"
    probe a "$retry" >/dev/null
    test "$first" = "$(probe a "$command_id")"
    compose a exec -T simmis bash -ec 'grep -q "is.simm.desktop.health/full" /data/journal/private/events-*.edn'
    echo "Data pressure isolated and recovered"
  fi
  if [[ $mode != --pressure ]]; then exit 0; fi
fi
compose a stop simmis
probe b "$(cat /proc/sys/kernel/random/uuid)" >/dev/null
if [[ $mode != --pressure ]]; then
# Use A's allocation while it is stopped. Boot, checkpoint and run a copy in a fresh store.
compose a run --rm -T --no-deps simmis bash -c 'cd desktop; clojure -J-Xmx700m -M:server:machines -' <<'CLJ'
(require '[ableger.gvisor :as m] '[clojure.edn :as edn])
(let [opts (edn/read-string (System/getenv "SIMMIS_MACHINES"))
      rt (m/open-runtime (assoc opts :store "/tmp/guest-test" :account-memory 268435456 :account-cpus 2 :flags ["--ignore-cgroups"]))]
  (try
    (let [machine (m/boot! rt {:account "sample" :rootfs "/" :command ["sleep" "120"] :ready ["true"]})
          r (m/step rt machine {:seed :same :command ["python3" "-c" "print(sum(range(10000000)))"]})]
      (assert (= "49999995000000\n" (:out r)))
      (assert (= 0 (:exit r)))
      (assert (pos? (get-in (m/spent rt) ["sample" :cpu-us])))
      (println (slurp "/sys/fs/cgroup/machines/cpu.stat")))
    (finally (m/close-runtime! rt))))
CLJ
fi
compose a start simmis
probe b "$(cat /proc/sys/kernel/random/uuid)" >/dev/null
ready a
test "$first" = "$(probe a "$command_id")"
if [[ $mode == --pressure ]]; then trial a verify; fi
echo "Both instances passed"
