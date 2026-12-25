#!/usr/bin/env python3
"""Local stdio bridge to the desktop on this computer, with the rights of one account."""
import argparse
import http.client
import json
import os
from pathlib import Path
import re
import sys


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--port", type=int, default=int(os.getenv("SIMMIS_DESKTOP_PORT", "47295")))
    cli.add_argument("--account", type=Path, help="EDN file with :email and :password, by default the first admin's")
    args = cli.parse_args()
    root = Path(os.getenv("XDG_STATE_HOME", Path.home() / ".local/state")) / "simmis/desktop"
    profile = (args.account or root / "account.edn").read_text()
    credentials = dict(re.findall(r':(email|password) "([^"]+)"', profile))
    headers = {"Origin": f"http://127.0.0.1:{args.port}", "Content-Type": "application/json"}

    def post(path, data):
        conn = http.client.HTTPConnection("127.0.0.1", args.port, timeout=300)
        try:
            conn.request("POST", path, json.dumps(data), headers)
            reply = conn.getresponse()
            if reply.status != 200:
                raise RuntimeError(f"Desktop refused request ({reply.status})")
            return json.load(reply)
        finally:
            conn.close()

    headers["Authorization"] = "Bearer " + post("/login", credentials)["token"]
    try:
        for line in sys.stdin:
            result = post("/mcp", json.loads(line))
            if result is not None:
                print(json.dumps(result), flush=True)
    finally:
        try:
            post("/logout", {})
        except (OSError, RuntimeError):
            pass


if __name__ == "__main__":
    main()
