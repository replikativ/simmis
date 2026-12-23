"""Offline round trip. Set SIMMIS_TEST_MCP=1 only against a disposable demo."""
from argparse import Namespace
from contextlib import nullcontext
import base64
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import uuid

path = Path(__file__).resolve().parents[3] / "scripts/github-memory.py"
spec = importlib.util.spec_from_file_location("github_memory", path)
connector = importlib.util.module_from_spec(spec)
spec.loader.exec_module(connector)


class GitHubTest(unittest.TestCase):
    def test_review(self):
        self.assertEqual((["a"], ["b"]), connector.compare({}, {"b": 2}, {"a": 1}))
        with self.assertRaises(ValueError):
            connector.compare({"a": 0}, {"a": 1}, {"a": 2})
        with self.assertRaises(ValueError):
            connector.compare({"a": 0}, {}, {"a": 2})

    def test_roundtrip(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            working, cache, remote = root/"source", root/"cache", root/"remote.git"
            working.mkdir()
            cache.mkdir()
            def git(*args):
                return subprocess.check_output(["git", *args], cwd=working)
            git("init", "-q", "-b", "main")
            git("config", "user.name", "Fixture")
            git("config", "user.email", "fixture@example.invalid")
            (working/"Notes.md").write_text("First")
            (working/".hidden.md").write_text("Keep")
            git("add", ".")
            git("commit", "-qm", "Initial")
            git("clone", "-q", "--bare", ".", remote)
            args = Namespace(direction="pull", repo="example/notes", branch="main",
                             folder="Trial" + uuid.uuid4().hex[:8], reviewer=True,
                             port=int(os.getenv("SIMMIS_DESKTOP_PORT", "47296")),
                             room="studio", memory="studio", generation=2, approve=None)
            files = {}
            def fake(name, **kw):
                if name == "files":
                    if "path" in kw:
                        return {"document": {"base64": files[kw["path"]]}}
                    return {"files": [{"path": k} for k in files], "head": connector.digest(files)}
                if name == "save-file":
                    files[kw["path"]] = base64.b64encode(kw["text"].encode()).decode()
                else:
                    self.assertEqual("sync-files", name)
                    for edit in kw["changes"]:
                        key = kw["folder"] + "/" + edit["path"]
                        if edit.get("remove"):
                            files.pop(key)
                        else:
                            files[key] = edit["base64"]
                return {"receipt": {"revision": connector.digest(files)}}

            with (connector.desktop(args) if os.getenv("SIMMIS_TEST_MCP") == "1" else nullcontext(fake)) as call:
                def run(approve=None):
                    args.approve = approve
                    return connector.sync(args, call, cache, str(remote))

                before = call("files")["head"]
                plan = run()
                self.assertEqual(before, call("files")["head"])
                self.assertTrue(plan)
                run(plan)
                git("-C", cache, "config", "user.name", "Fixture")
                git("-C", cache, "config", "user.email", "fixture@example.invalid")
                file = "GitHub/" + args.folder + "/Notes.md"
                self.assertEqual("Rmlyc3Q=", call("files", path=file, download=True)["document"]["base64"])
                def edit(text):
                    call("save-file", path=file, basis=call("files")["head"],
                         command=str(uuid.uuid4()), text=text)
                edit("Second")
                args.direction = "push"
                old = run()
                edit("Third")
                with self.assertRaisesRegex(ValueError, "Plan changed"):
                    run(old)
                # Race the push after the preview has been verified.
                approved = run()
                original = subprocess.check_output
                def advance(argv, **kwargs):
                    if argv[:2] == ["git", "push"]:
                        (working/"Other.md").write_text("Concurrent")
                        original(["git", "add", "."], cwd=working)
                        original(["git", "commit", "-qm", "Concurrent"], cwd=working)
                        original(["git", "push", "-q", remote, "main"], cwd=working)
                    return original(argv, **kwargs)

                with patch.object(subprocess, "check_output", advance):
                    with self.assertRaises(subprocess.CalledProcessError):
                        run(approved)
                self.assertEqual(b"First", git("-C", remote, "show", "main:Notes.md"))
                args.direction = "pull"
                run(run())
                args.direction = "push"
                run(run())
                self.assertEqual(b"Concurrent", git("-C", remote, "show", "main:Other.md"))
                self.assertEqual(b"Third", git("-C", remote, "show", "main:Notes.md"))
                self.assertEqual(b"Keep", git("-C", remote, "show", "main:.hidden.md"))
                git("pull", "-q", "--ff-only", remote, "main")
                git("rm", "-q", "Notes.md", "Other.md")
                git("commit", "-qm", "Delete")
                git("push", "-q", remote, "main")
                args.direction = "pull"
                run(run())
                self.assertNotIn(file, [entry["path"] for entry in call("files")["files"]])


if __name__ == "__main__":
    unittest.main()
