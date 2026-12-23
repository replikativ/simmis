#!/usr/bin/env python3
"""Review a GitHub branch against one folder in a local Simmis Memory."""
import argparse
import base64
import difflib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import uuid
from contextlib import contextmanager

PIN = "refs/simmis/synced"
TEXT = {".md", ".markdown", ".txt", ".csv", ".tsv"}
TYPES = TEXT | {".pdf", ".png", ".jpg", ".jpeg", ".gif", ".webp",
                ".xlsx", ".docx", ".pptx", ".ods", ".odt", ".odp"}


def check(ok, message):
    if not ok:
        raise ValueError(message)


def digest(obj):
    return hashlib.sha256(json.dumps(obj, sort_keys=True).encode()).hexdigest()


def selected(path):
    parts = path.split("/")
    if any(part.startswith(".") for part in parts) or Path(path).suffix.lower() not in TYPES:
        return False
    check(path.isprintable() and not set(path).intersection("\\:") and
          all(part.strip() for part in parts), f"Unsupported path {path!r}")
    return True


@contextmanager
def desktop(args):
    cmd = [sys.executable, Path(__file__).with_name("desktop-mcp.py"), "--port", str(args.port)]
    if args.reviewer:
        cmd.append("--reviewer")
    with subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as proc:
        def send(method, params):
            msg = dict(method=method, params=params, jsonrpc="2.0")
            if method != "notifications/initialized":
                msg["id"] = str(uuid.uuid4())
            print(json.dumps(msg), file=proc.stdin, flush=True)
            if "id" in msg:
                reply = json.loads(proc.stdout.readline())
                check("result" in reply, "MCP request refused")
                return reply["result"]

        def call(name, **fields):
            fields.update(memory=args.memory, generation=args.generation)
            if args.room:
                fields["room"] = args.room
            reply = send("tools/call", dict(name="simmis_" + name, arguments=fields))
            data = json.loads(reply["content"][0]["text"])
            check(not reply.get("isError") and not data.get("error"),
                  f"Memory refused {name} ({data.get('error', 'unknown')})")
            return data

        send("initialize", dict(protocolVersion="2025-11-25", capabilities={},
                                clientInfo=dict(name="memory-sync", version="1")))
        send("notifications/initialized", {})
        yield call


def compare(base, local, remote):
    incoming, outgoing, conflicts = [], [], []
    for path in sorted(base.keys() | local.keys() | remote.keys()):
        if local.get(path) == remote.get(path):
            continue
        if local.get(path) == base.get(path):
            incoming.append(path)
        elif remote.get(path) == base.get(path):
            outgoing.append(path)
        else:
            conflicts.append(path)
    check(not conflicts, f"Both sides changed {conflicts!r}. Reconcile these files first.")
    return incoming, outgoing


def sync(args, call, cache, url):
    def git(*argv, data=None):
        return subprocess.check_output(["git", *argv], cwd=cache, input=data)

    def ref(rev):
        return git("rev-parse", "--verify", rev).strip().decode()

    def tree(rev):
        files = {}
        for row in git("ls-tree", "-rz", rev).split(b"\0")[:-1]:
            meta, path = row.decode().split("\t", 1)
            if selected(path):
                mode, kind, oid = meta.split()
                check(mode == "100644" and kind == "blob", f"Unsupported Git entry {path!r}")
                files[path] = oid
        check(len(files) <= 128, "Too many selected Git files")
        return files

    branch = "refs/heads/" + args.branch
    folder = "GitHub/" + args.folder
    if not (cache / "HEAD").exists():
        git("init", "--bare", "--quiet", "--object-format=sha1")
    git("check-ref-format", branch)
    git("fetch", "--quiet", "--no-tags", url, branch)
    tip = ref("FETCH_HEAD")
    base = git("for-each-ref", "--format=%(objectname)", PIN).decode().strip()
    if base:
        git("merge-base", "--is-ancestor", base, tip)
    remote = tree(tip)
    snapshot = call("files")
    basis = snapshot["head"]
    local, content = {}, {}
    for entry in snapshot["files"]:
        if entry["path"].startswith(folder + "/"):
            path = entry["path"][len(folder)+1:]
            if selected(path):
                check(len(local) < 128, "Too many selected Memory files")
                doc = call("files", revision=basis, path=entry["path"], download=True)["document"]
                content[path] = base64.b64decode(doc["base64"], validate=True)
                local[path] = git("hash-object", "--stdin", data=content[path]).decode().strip()
    pull = args.direction == "pull"
    if not base:
        check(pull and all(remote.get(k) == v for k, v in local.items()),
              "First pull needs an empty folder or a matching subset of the branch.")
    incoming, outgoing = compare(tree(base) if base else {}, local, remote)
    check(pull or not incoming, "Incoming changes pending. Pull first.")
    paths = incoming if pull else outgoing
    changes = []
    print(f"{args.direction} {args.repo}@{tip} ({args.branch}) • {args.memory}/{folder} @ {basis}")
    for path in paths:
        blob = None
        if path in remote:
            check(int(git("cat-file", "-s", remote[path])) <= 1048576, f"Too large {path!r}")
            blob = git("cat-file", "blob", remote[path])
        old, new = (content.get(path), blob) if pull else (blob, content.get(path))
        print("Delete" if new is None else "Add" if old is None else "Change", repr(path))
        if Path(path).suffix.lower() in TEXT:
            def lines(raw):
                return (raw or b"").decode().splitlines(keepends=True)
            for line in difflib.unified_diff(lines(old), lines(new), "before", "after"):
                print("".join(c if c.isprintable() else repr(c)[1:-1] for c in line.rstrip("\n")))
        else:
            for label, raw in (("before", old), ("after", new)):
                if raw is not None:
                    print(label, len(raw), "bytes", hashlib.sha256(raw).hexdigest())
        if pull:
            changes.append(dict(path=path, remove=True) if new is None else
                           dict(path=path, base64=base64.b64encode(new).decode()))
    check(sum(len(c.get("base64", "")) for c in changes) <= 1398104 and len(paths) <= 128,
          "Change set too large for one atomic publication")
    if base == tip and not paths:
        print("No changes in this direction.")
        return
    check(pull or paths, "Pull to acknowledge the matching Git revision first.")
    token = digest([vars(args) | {"approve": None}, tip, base, basis, local, remote])
    if not args.approve:
        print("To approve this exact plan, repeat with --approve", token)
        return token
    check(token == args.approve, "Plan changed. Preview again.")
    check(call("files")["head"] == basis, "Memory changed. Preview again.")
    if pull and changes:
        result = call("sync-files", command=str(uuid.uuid5(uuid.NAMESPACE_URL, token)),
                      basis=basis, repository=args.repo, commit=tip, folder=folder, changes=changes)
        print("Published Memory revision", result["receipt"]["revision"])
    elif not pull:
        git("read-tree", tip)
        for path in paths:
            if path in local:
                oid = git("hash-object", "-w", "--stdin", data=content[path]).decode().strip()
                info = f"100644 {oid}"
            else:
                info = "0 " + "0" * 40
            git("update-index", "-z", "--index-info", data=f"{info}\t{path}\0".encode())
        tree_id = git("write-tree").strip().decode()
        changed = git("diff-tree", "--no-renames", "--name-only", "-r", "-z", tip, tree_id)
        check(set(changed.decode().split("\0")[:-1]) == set(paths),
              "Git tree differs from approved paths")
        check(tree(tree_id) == local, "Git tree differs from approved bytes")
        commit = git("commit-tree", tree_id, "-p", tip,
                     "-m", f"Publish {folder} from Simmis Memory {basis}").decode().strip()
        git("push", f"--force-with-lease={branch}:{tip}", url, f"{commit}:{branch}")
        tip = commit
    git("update-ref", PIN, tip)
    print("Synced at", tip)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("direction", choices=["pull", "push"])
    parser.add_argument("repo", help="owner/repository")
    parser.add_argument("--branch", default="main")
    parser.add_argument("--room")
    parser.add_argument("--memory", required=True)
    parser.add_argument("--generation", type=int, required=True)
    parser.add_argument("--folder", required=True, help="subfolder under GitHub/")
    parser.add_argument("--port", type=int, default=int(os.getenv("SIMMIS_DESKTOP_PORT", "47295")))
    parser.add_argument("--reviewer", action="store_true", help="use the local demo reviewer")
    parser.add_argument("--approve")
    args = parser.parse_args()
    check(re.fullmatch(r"[A-Za-z0-9-]+/[A-Za-z0-9_][A-Za-z0-9_.-]*", args.repo), "Invalid repo")
    check(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,99}", args.folder), "Invalid folder")
    # Do not inherit the caller's repository, worktree or index in a hook.
    for key in ("GIT_DIR", "GIT_WORK_TREE", "GIT_COMMON_DIR", "GIT_INDEX_FILE",
                "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES"):
        os.environ.pop(key, None)
    os.umask(0o077)
    state = Path(os.getenv("XDG_STATE_HOME", Path.home() / ".local/state"))
    key = digest([args.repo, args.branch, args.reviewer, args.memory, args.folder, args.port])
    cache = state / "simmis/github" / key
    cache.mkdir(parents=True, exist_ok=True)
    with (cache / "sync.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        with desktop(args) as call:
            sync(args, call, cache, f"https://github.com/{args.repo}.git")


if __name__ == "__main__":
    try:
        main()
    except (KeyError, ValueError, OSError, subprocess.CalledProcessError) as error:
        sys.exit(f"Stopped: {error}")
