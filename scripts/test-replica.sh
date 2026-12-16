#!/usr/bin/env bash
# Build against a pinned Datahike test fixture without editing the checkout.
set -euo pipefail
cd "$(dirname "$0")/.."
here=$PWD
dh=${DATAHIKE_DIR:-$here/../datahike-async-reads}
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
git -C "$dh" archive 2f105b2618f3961b541ca0dd9c47744722787d86 | tar -x -C "$work"
cp desktop/bench/replica.cljs "$work/test/"
cd "$work"
ln -s "$dh/node_modules" node_modules
mkdir -p target/classes
javac --release 8 -cp "$(clojure -Spath -M:cljs)" -d target/classes java/src/datahike/java/{IEntity,QueryResult}.java
cat >shadow-cljs.edn <<'EDN'
{:deps {:aliases [:cljs]}
 :builds {:replica {:target :browser :output-dir "out" :asset-path "/out"
                    :modules {:test {:init-fn replica/init}}}}}
EDN
clojure -J-Xmx3g -J-Xss4m -J-XX:ActiveProcessorCount=4 -Sdeps '{:deps {org.replikativ/konserve {:mvn/version "0.9.419"}}}' -M:cljs -m shadow.cljs.devtools.cli compile replica
node "$here/desktop/bench/replica.cjs" "$work"
