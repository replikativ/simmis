#!/usr/bin/env python3
"""Manage a local, read-only Simmis client or relay its stdio messages."""
import argparse
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=int(os.getenv("SIMMIS_DESKTOP_PORT", "47295")))
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("serve").add_argument("credential", type=Path)
    grant = commands.add_parser("grant")
    for field in ["label", "room", "memory"]:
        grant.add_argument(field)
    grant.add_argument("generation", type=int)
    grant.add_argument("credential", type=Path)
    grant.add_argument("--minutes", type=int, default=60)
    revoke = commands.add_parser("revoke")
    revoke.add_argument("id")
    for command in [grant, revoke, commands.add_parser("list"), commands.add_parser("choices")]:
        command.add_argument("--account", required=True, type=Path)
    args = parser.parse_args()
    headers = {"Origin": f"http://127.0.0.1:{args.port}", "Content-Type": "application/json"}

    def post(path, payload):
        timeout = 135 if path == "/mcp-client" and payload.get("action") == "grant" else 60
        conn = http.client.HTTPConnection("127.0.0.1", args.port, timeout=timeout)
        try:
            conn.request("POST", path, json.dumps(payload), headers)
            response = conn.getresponse()
            if response.status != 200:
                sys.exit(f"Simmis refused the request ({response.status})")
            return json.load(response)
        finally:
            conn.close()

    if args.command == "serve":
        token = args.credential.read_text().strip()
        if not re.fullmatch("[0-9a-f-]{72}", token):
            sys.exit("Expected a room credential")
        headers["Authorization"] = "Bearer " + token
        for line in sys.stdin:
            reply = post("/mcp", json.loads(line))
            if reply is not None:
                print(json.dumps(reply), flush=True)
        return

    request = {"action": args.command}
    if args.command == "grant":
        request.update({k: vars(args)[k] for k in ["label", "room", "memory", "generation", "minutes"]})
        request["reference"] = secrets.token_hex(4)
        print(json.dumps(request, indent=2))
        if not sys.stdin.isatty() or input("Share all published text in this Memory with this client and its provider? Type SHARE: ") != "SHARE":
            sys.exit("Cancelled")
    if args.command == "revoke":
        request["id"] = args.id
    login = dict(re.findall(r':(email|password) "([^"]+)"', args.account.read_text()))
    headers["Authorization"] = "Bearer " + post("/login", login)["token"]
    try:
        result = post("/mcp-client", request)
        if "error" in result:
            sys.exit({"unavailable": "Start the paired reviewer and try again.",
                      "declined": "Review declined.", "changed": "Review expired or access changed."}
                     .get(result["error"], "Simmis refused the request"))
        if args.command == "grant":
            token = result.pop("token")
            try:
                with os.fdopen(os.open(args.credential, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as out:
                    out.write(token)
            except OSError:
                post("/mcp-client", {"action": "revoke", "id": result["id"]})
                raise
        print(json.dumps(result, indent=2))
    finally:
        post("/logout", {})


if __name__ == "__main__":
    main()
