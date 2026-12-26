#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
case "${1:-compile}" in
  compile|release) mode=${1:-compile}; builds=(view app) ;;
  watch) mode=watch; builds=(view watch) ;;
  *) echo "usage: $0 [compile|release|watch]" >&2; exit 2 ;;
esac
cd desktop
node build-word.mjs
exec clojure -J-Xmx3g -J-XX:ActiveProcessorCount=4 -M:build -m shadow.cljs.devtools.cli "$mode" "${builds[@]}"
