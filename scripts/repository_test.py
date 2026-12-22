#!/usr/bin/env python3
"""Test the content checks and the real index and history scan in a disposable local repository."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

from check_repository import ROOT, check_content


class RepositoryTest(unittest.TestCase):
    def test_forced_index_entry_and_unreferenced_commit(self):
        work = ROOT / ".work"
        work.mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=work, prefix="git-audit-") as raw:
            root = Path(raw)
            env = {k: v for k,v in os.environ.items() if not k.startswith("GIT_")}
            env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull, HOME=raw,
                       GIT_CEILING_DIRECTORIES=str(work), GIT_AUTHOR_NAME="Fixture", GIT_COMMITTER_NAME="Fixture",
                       GIT_AUTHOR_EMAIL="test@example.invalid", GIT_COMMITTER_EMAIL="test@example.invalid")

            def git(*args):
                return subprocess.check_output(["git", *args], cwd=root, env=env, text=True).strip()

            def audit():
                return subprocess.run([sys.executable, "scripts/check_repository.py"], cwd=root, env=env,
                                      capture_output=True, text=True)

            git("init", "--quiet", "--template=")
            (root / "scripts").mkdir()
            for item in (".gitignore", "scripts/check_repository.py", "scripts/fetch.py", "scripts/dependencies.json"):
                shutil.copyfile(ROOT / item, root / item)
            initial = audit()
            self.assertEqual(0, initial.returncode, initial.stderr)
            # The fixture contains no engine, source, credential, or downloaded payload.
            name = "benchmarks/run.json"
            (root / "benchmarks").mkdir()
            (root / name).write_text("{}\n")
            self.assertEqual(name, git("check-ignore", name))
            git("add", "--force", "--", name)
            staged = audit()
            self.assertNotEqual(0, staged.returncode)
            self.assertIn(name, staged.stderr)
            orphan = git("commit-tree", git("write-tree"), "-m", "Orphan test tree")
            self.assertEqual("commit", git("cat-file", "-t", orphan))
            git("rm", "--cached", "--quiet", "--", name)
            self.assertEqual("", git("ls-files"))
            self.assertEqual("", git("rev-list", "--all"))
            old = audit()
            self.assertNotEqual(0, old.returncode)
            self.assertIn(name, old.stderr)
            # Local display substitutions must not conceal the original tree.
            empty = git("commit-tree", git("write-tree"), "-m", "Empty replacement")
            git("replace", orphan, empty)
            self.assertEqual("", git("ls-tree", "-r", orphan))
            with self.subTest("replacement ref"):
                replaced = audit()
                self.assertNotEqual(0, replaced.returncode)
                self.assertIn(name, replaced.stderr)
            # A local ignore rule may differ from the root policy used for commits.
            more = "benchmarks/unreviewed-session.json"
            (root / more).write_text("{}\n")
            (root / "benchmarks/.gitignore").write_text("!unreviewed-session.json\n")
            git("add", "--", more)
            self.assertEqual(more, git("ls-files"))
            with self.subTest("nested ignore"):
                nested = audit()
                self.assertNotEqual(0, nested.returncode)
                self.assertIn(more, nested.stderr)

    def test_exact_upstream_copy_with_unrecognized_name(self):
        # The path is allowed and the contents are text. The upstream digest must disqualify it.
        sample = b"fixture with upstream text\n"
        paths = {"abc": {"docs/appendix.md"}}
        corpus = {hashlib.sha256(sample).digest()}
        failures = []
        check_content("abc", sample, paths, failures, corpus)
        self.assertTrue(failures)
        failures.clear()
        check_content("abc", b"Original design notes\n", paths, failures, corpus)
        self.assertFalse(failures)

    def test_wrapper_text_alias_and_non_source_files(self):
        for paths, data in [
            ({"gradle/wrapper/gradle-wrapper.jar", "README.md"}, b"identical text\n"),
            ({"docs/operations/part.md"}, b"\xf3\x91"),
            ({"scripts/session_test.py"}, b"\x01\x07\x1f"),
            ({"docs/operations/input.md"}, b"version https://git-lfs.github.com/spec/v1\noid sha256:" + b"a"*64 + b"\nsize 100\n"),
            ({"electric-worker/src/main/java/eh/electric/Unexpected.java"}, b"package \tcom.sun.electric.tool;\n"),
        ]:
            with self.subTest(paths=paths):
                failures = []
                check_content("abc", data, {"abc": paths}, failures)
                self.assertTrue(failures, paths)
        failures = []
        check_content("abc", "Схема\tλ\r\n".encode(), {"abc": {"docs/operations/real.md"}}, failures)
        self.assertFalse(failures)

    def test_only_the_reviewed_wrapper_can_be_binary(self):
        for path, data in [("scripts/test.py", b"PK\x03\x04body"),
                           ("gradle/wrapper/gradle-wrapper.jar", b"other binary"),
                           ("kernel/src/main/java/Move.java", b"package com.sun.electric.other;")]:
            failures = []
            check_content("abc", data, {"abc": {path}}, failures)
            self.assertTrue(failures, path)


if __name__ == "__main__":
    unittest.main()
