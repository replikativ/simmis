#!/usr/bin/env python3
"""Reproduce the licensed projection from the pinned Foerster Marketing report."""
import hashlib
import json
from pathlib import Path
import subprocess

root = Path(__file__).resolve().parents[1]
revision = "6214db991e8e29512cb7fe85174d25f1eddef5c2"
path = "results/kettle-and-pine/warehouse/report.json"
raw = subprocess.check_output(["git", "-C", root.parent / "foerster-marketing", "show", revision + ":" + path])
report = json.loads(raw)
fixture = {"source": "replikativ/foerster-marketing", "revision": revision,
           "sha256": hashlib.sha256(raw).hexdigest(),
           "draws": report["demand-draws"], "states": report["states"]}
target = root / "runtime/resident/is/simm/desktop/warehouse.json"
if json.loads(target.read_text()) != fixture:
    raise SystemExit("Warehouse fixture diverged from pinned report")
print("Warehouse scenarios, plan evidence and source digest agree.")
