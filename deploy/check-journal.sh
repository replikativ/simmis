# Sourced by check-limits.sh --journal after both installations are ready.
signal() {
  compose "$1" exec -T -e expected="$2" simmis bash -se <<'SH'
touch /data/emit
curl -fsS http://127.0.0.1:47295/health/live >/dev/null
for _ in {1..50}; do
  metrics=$(curl -fsS -H "Authorization: Bearer $SIMMIS_METRICS_TOKEN" http://127.0.0.1:47295/prometheus)
  if grep -qx "simmis_diagnostics_${expected}_total 1" <<<"$metrics"; then
    grep '^simmis_diagnostics_' <<<"$metrics"
    exit 0
  fi
  sleep .2
done
exit 1
SH
}
compose a exec -T simmis bash -ec 'test "$(stat -f -c %T /data/journal)" = tmpfs; dd if=/dev/zero of=/data/journal/fill bs=4096 count=2050 || test "$(stat -c %s /data/journal/fill)" = 8388608'
signal a dropped | tee "$lab/loss"
grep -qx 'simmis_diagnostics_dropped_total 1' "$lab/loss"
grep -qx 'simmis_diagnostics_disk_free_bytes 0' "$lab/loss"
probe a "$(cat /proc/sys/kernel/random/uuid)" >/dev/null
signal b written | tee "$lab/other"
grep -qx 'simmis_diagnostics_written_total 1' "$lab/other"
grep -qx 'simmis_diagnostics_dropped_total 0' "$lab/other"
probe b "$(cat /proc/sys/kernel/random/uuid)" >/dev/null
compose a exec -T simmis rm /data/journal/fill
signal a written | tee "$lab/recovered"
grep -qx 'simmis_diagnostics_written_total 1' "$lab/recovered"
grep -Eq '^simmis_diagnostics_disk_free_bytes [1-9][0-9]*$' "$lab/recovered"
for project in a b; do
  if [[ -n ${SIMMIS_TEST_JOURNALS:-} ]]; then
    mkdir -m700 "$SIMMIS_TEST_JOURNALS/$project"
    compose "$project" exec -T simmis bash -ec 'cat /data/journal/private/events-*.edn' >"$SIMMIS_TEST_JOURNALS/$project/events-0000000000000000001.edn"
  fi
  compose "$project" exec -T simmis bash -ec 'grep -q rehearsal /data/journal/private/events-*.edn && ! grep -q omitted /data/journal/private/events-*.edn'
done
echo "Both journals passed"
