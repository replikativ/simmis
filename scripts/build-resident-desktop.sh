#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
case "${1:-compile}" in
  compile|release) mode=${1:-compile} ;;
  *) echo "usage: $0 [compile|release]" >&2; exit 2 ;;
esac
npm run build:css
cd desktop
exec clojure -J-Xmx3g -J-XX:ActiveProcessorCount=4 -M:build -m shadow.cljs.devtools.cli "$mode" app
