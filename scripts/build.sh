#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
case "${1:-compile}" in
  compile|release) mode=${1:-compile}; build=app ;;
  watch) mode=watch; build=watch ;;
  *) echo "usage: $0 [compile|release|watch]" >&2; exit 2 ;;
esac
cd desktop
node build-word.mjs
exec clojure -J-Xmx3g -J-XX:ActiveProcessorCount=4 -M:build -m shadow.cljs.devtools.cli "$mode" "$build"
