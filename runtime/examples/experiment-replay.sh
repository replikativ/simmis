#!/usr/bin/env bash
# Isolated synthetic rehearsal. Publish only a complete, checked report.
set -euo pipefail
cd "$(dirname "$0")/../.."
mkdir -p target
tmp=$(mktemp -d target/replay.XXXXXXXX)
trap 'rm -rf -- "$tmp"' EXIT
export DVERGR_HOME="$PWD/$tmp/home"
(
  cd runtime
  clojure -J-Djdk.virtualThreadScheduler.parallelism=32 -M:test \
    -m is.simm.lab.replay "../$tmp/profile" "../$tmp/report.json"
)
python3 - "$tmp" <<'PY'
import json
import sys
from pathlib import Path

directory = Path(sys.argv[1])
report = json.loads((directory / "report.json").read_text())
template = Path("desktop/experiment.html").read_text()
encoded = json.dumps(report, ensure_ascii=True).replace("<", r"\u003c")
if template.count("__REPORT__") != 1:
    raise ValueError("Expected one report slot")
output = directory / "experiment.html"
output.write_text(template.replace("__REPORT__", encoded))
output.replace("target/experiment.html")
PY
printf 'Open file://%s/target/experiment.html\n' "$PWD"
