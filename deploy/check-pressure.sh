# Sourced from check-limits.sh. The fixture handles only files local to the disposable installation.
trial() {
  compose "$1" exec -T simmis bash -se -- "$2" <<'SH'
rm -f "/data/$1.out"
touch "/data/$1.start"
curl -fsS http://127.0.0.1:47295/health/live >/dev/null
for ((i=0; i<2*(120+SIMMIS_TRIAL_SECONDS); i++)); do
  if test -s "/data/$1.out"; then
    cat "/data/$1.out"
    echo
    ! grep -q failed "/data/$1.out" || exit 1
    exit 0
  fi
  sleep .5
done
exit 1
SH
}
pair() {
  trial a exercise >"$lab/a.out" & local child=$!
  trial b exercise >"$lab/b.out"
  wait "$child"
  for project in a b; do echo "$project $(cat "$lab/$project.out")"; done
}
check_pool() {
  compose "$1" exec -T simmis bash -se -- "$2" "$3" <<'SH'
metrics=$(curl -fsS -H "Authorization: Bearer $SIMMIS_METRICS_TOKEN" http://127.0.0.1:47295/prometheus)
grep -x "simmis_pool_occupied $1" <<<"$metrics"
grep -x "simmis_pool_refusals_total $2" <<<"$metrics"
SH
}
if (( SIMMIS_TRIAL_SECONDS )); then
  echo "Warm-up A and B"
  pair
fi
echo "Baseline A and B"
pair
trial a guest >"$lab/guest" & guest_pid=$!
pressure() {
  compose a exec -T simmis bash -ec '
    count=0
    for f in /sys/fs/cgroup/machines/a-*/memory.current; do
      if [[ -f $f ]] && (( $(cat "$f") > 67108864 )); then ((count+=1)); fi
    done
    (( count >= 2 ))'
}
for _ in {1..90}; do
  pressure && break
  if ! kill -0 "$guest_pid" 2>/dev/null; then cat "$lab/guest"; exit 1; fi
  sleep 1
done
pressure
trial a refuse
check_pool a 2 1
check_pool b 0 0
echo "Two guests on A, writes on A and B"
pair
pressure
wait "$guest_pid"
cat "$lab/guest"
check_pool a 0 1
compose a exec -T simmis cat /sys/fs/cgroup/machines/cpu.stat
if (( SIMMIS_TRIAL_SECONDS )); then
  echo "After guests stop on A"
  pair
fi
