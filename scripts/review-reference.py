#!/usr/bin/env python3
"""Check the legacy view map and locate evidence for one replacement review."""
import argparse
from collections import Counter
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
BASE = "522c1faf18ca6185ee07525718a64a9bd31121f4"
AREAS = ("src", "test", "extension", "scripts", "examples", "resources", "public")
VIEWS = "src/is/simm/uis/web/desktop/views/"


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True).splitlines()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--files", action="store_true", help="print every baseline path")
    parser.add_argument("--find", metavar="ERE", help="search baseline and replacement code and tests with git grep")
    args = parser.parse_args()
    files = git("ls-tree", "-r", "--name-only", BASE, "--", *AREAS)
    views = Counter(Path(p).stem for p in files if p.startswith(VIEWS))
    document = (ROOT / "doc/simmis-map.md").read_text()
    table = document.split("| Reference views |", 1)[1].split("\n\n", 1)[0]
    mapped = Counter(name.strip() for row in table.splitlines()[2:]
                     for name in row.split("|")[1].split(","))
    print("Baseline", BASE, dict(Counter(p.split("/")[0] for p in files)))
    if views != mapped or not views:
        print("Missing views", dict(views - mapped), "extra entries", dict(mapped - views))
        return 1
    print(f"{len(views)} view names accounted for. Behavior needs separate evidence.")
    if args.files:
        print(*files, sep="\n")
    if args.find:
        for label, paths in [("Reference", [BASE, "--", *AREAS]),
                             ("Replacement", ["--", "desktop/src", "desktop/test", "runtime"])]:
            print(label, flush=True)
            result = subprocess.run(["git", "grep", "-nI", "-iE", "-e", args.find, *paths], cwd=ROOT)
            if result.returncode == 1:
                print("No text matches")
            elif result.returncode:
                return result.returncode
    return 0


if __name__ == "__main__":
    sys.exit(main())
