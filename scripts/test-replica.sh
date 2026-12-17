#!/usr/bin/env bash
# Build isolated probes without modifying the desktop or a dependency checkout.
set -euo pipefail
cd "$(dirname "$0")/.."
here=$PWD
dh=${DATAHIKE_DIR:-$here/../datahike-async-reads}
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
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
  memory)
    cd "$work"
    mkdir test
    cp "$here/desktop/bench/memory_replica.cljs" test/replica.cljs
    cat >deps.edn <<'EDN'
{:paths ["test"]
 :deps {org.replikativ/geschichte {:mvn/version "0.1.49"}}
 :aliases {:cljs {:extra-deps {org.clojure/clojurescript {:mvn/version "1.12.134"}
                               thheller/shadow-cljs {:mvn/version "3.3.6"}}}}}
EDN
    ;;
  *) echo "usage: $0 [indexes|memory]" >&2; exit 2 ;;
esac
cat >shadow-cljs.edn <<'EDN'
{:deps {:aliases [:cljs]}
 :builds {:replica {:target :browser :output-dir "out" :asset-path "/out"
                    :modules {:test {:init-fn replica/init}}}}}
EDN
clojure -J-Xmx3g -J-Xss4m -J-XX:ActiveProcessorCount=4 "${overrides[@]}" -M:cljs -m shadow.cljs.devtools.cli compile replica
node "$here/desktop/bench/replica.cjs" "$work" "${1:-indexes}"
