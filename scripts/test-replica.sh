#!/usr/bin/env bash
# Build isolated probes without modifying the desktop or a dependency checkout.
set -euo pipefail
cd "$(dirname "$0")/.."
here=$PWD
dh=${DATAHIKE_DIR:-$here/../datahike-async-reads}
work=$(mktemp -d)
cleanup() {
  if [[ -n ${fixture_pid:-} ]]; then
    kill "$fixture_pid" 2>/dev/null || true
    wait "$fixture_pid" || true
  fi
  rm -rf -- "$work"
}
trap cleanup EXIT
overrides=()
case "${1:-indexes}" in
  indexes)
    git -C "$dh" archive 2f105b2618f3961b541ca0dd9c47744722787d86 | tar -x -C "$work"
    cp desktop/bench/replica.cljs "$work/test/"
    cd "$work"
    # Only the historical index probe needs a Konserve override.
    overrides=(-Sdeps '{:deps {org.replikativ/konserve {:mvn/version "0.9.419"}}}')
    ln -s "$dh/node_modules" node_modules
    mkdir -p target/classes
    javac --release 8 -cp "$(clojure -Spath -M:cljs)" -d target/classes java/src/datahike/java/{IEntity,QueryResult}.java
    ;;
  memory|remote)
    cd "$work"
    mkdir test
    cp "$here/desktop/bench/memory_replica.cljs" test/replica.cljs
    cat >deps.edn <<'EDN'
{:paths ["test"]
 :deps {org.replikativ/geschichte {:mvn/version "0.1.49"}}
 :aliases {:cljs {:extra-deps {org.clojure/clojurescript {:mvn/version "1.12.134"}
                               thheller/shadow-cljs {:mvn/version "3.3.6"}}}}}
EDN
    if [[ $1 == remote ]]; then
      cp "$here/desktop/bench/remote_replica.cljs" test/replica.cljs
      mkdir -p test/konserve test/is/simm test/kabel
      if [[ -z ${RELEASED_KABEL:-} ]]; then
        cp "${KABEL_DIR:-$here/../kabel}/src/kabel/client.cljs" test/kabel/
      fi
      cp "${KONSERVE_DIR:-$here/../konserve-binary}/src/konserve/tiered.cljc" test/konserve/
      cp "$here/runtime/src/is/simm/memory.clj" test/is/simm/
      overrides=(-Sdeps "{:deps {metosin/jsonista {:mvn/version \"1.0.2\"} org.replikativ/geheimnis {:mvn/version \"0.2.41\"} org.replikativ/konserve-sync {:local/root \"${KONSERVE_SYNC_DIR:-$here/../konserve-sync}\"}}}")
      clojure -J-XX:ActiveProcessorCount=4 "${overrides[@]}" -M "$here/desktop/bench/remote_fixture.clj" >fixture.log 2>&1 &
      fixture_pid=$!
    fi
    ;;
  *) echo "usage: $0 [indexes|memory|remote]" >&2; exit 2 ;;
esac
cat >shadow-cljs.edn <<'EDN'
{:deps {:aliases [:cljs]}
 :builds {:replica {:target :browser :output-dir "out" :asset-path "/out"
                    :modules {:test {:init-fn replica/init}}}}}
EDN
clojure -J-Xmx3g -J-Xss4m -J-XX:ActiveProcessorCount=4 "${overrides[@]}" -M:cljs -m shadow.cljs.devtools.cli compile replica
if [[ -n ${fixture_pid:-} ]]; then
  for i in {1..120}; do
    [[ -s ready ]] && break
    kill -0 "$fixture_pid" 2>/dev/null || break
    sleep 1
  done
  [[ -s ready ]] || { cat fixture.log >&2; exit 1; }
fi
node "$here/desktop/bench/replica.cjs" "$work" "${1:-indexes}"
