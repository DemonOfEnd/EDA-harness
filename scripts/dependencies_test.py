#!/usr/bin/env python3
"""Offline verification of download pins, archive boundaries and local file integrity."""
from __future__ import annotations

import hashlib
import io
import json
import os
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import patch

import build_engines
import digital_tools as suite
import distribution_test as distribution
import fetch

URL = "https://example.invalid/package.tgz"
PAYLOAD = b"Engineering Harness test archive member\n"
PIN = [".work/downloads/sample.tgz", hashlib.sha256(PAYLOAD).hexdigest(), URL]


class DependencyTest(unittest.TestCase):
    def setUp(self):
        (fetch.ROOT / ".work").mkdir(exist_ok=True)
        self.temp = tempfile.TemporaryDirectory(dir=fetch.ROOT / ".work")
        self.addCleanup(self.temp.cleanup)
        self.area = Path(self.temp.name)

    def test_pins(self):
        source = (fetch.ROOT / "scripts/dependencies.json").read_text()
        self.assertEqual(fetch.read_pins(source), fetch.PINS)
        self.assertTrue({"electric", "ngspice", "opensta", "openroad", "sby", "eqy",
                         "digital-linux-x64", "digital-darwin-x64"} <= fetch.PINS.keys())
        fetch.validate(fetch.ROOT / "gradle/wrapper/gradle-wrapper.jar", fetch.WRAPPER)
        for file in ("", "src/X.java", "/outside", "vendor/any", ".work/downloads/../x",
                     ".work/downloads/foo/bar", ".work/downloads/\\other"):
            with self.assertRaises(SystemExit):
                fetch.read_pins(json.dumps({"a": [file, PIN[1], URL]}))
        for url in ["http://example.invalid/a", "https://a@host/b", "file:///x", "https://host/one\ntwo"]:
            with self.assertRaises(SystemExit):
                fetch.read_pins(json.dumps({"a": [PIN[0], PIN[1], url]}))
        for raw in ['{"a": [], "a": []}', json.dumps({"a": PIN, "b": PIN}),
                    json.dumps({"a": [PIN[0], PIN[1][:-1], URL]}), '[]']:
            with self.assertRaises(SystemExit):
                fetch.read_pins(raw)

    def test_junit_inventory(self):
        module = self.area / "kernel"
        code = module / "src/test/kotlin/eh/kernel/ExampleTest.kt"
        code.parent.mkdir(parents=True)
        code.write_text("class ExampleTest {\n    @Test fun first() {}\n    @Test fun second() {}\n}\n")
        reports = module / "build/test-results/test"
        reports.mkdir(parents=True)
        xml = reports / "TEST-eh.kernel.ExampleTest.xml"
        record = ('<testsuite name="eh.kernel.ExampleTest" tests="2" failures="0" errors="0" skipped="0">'
                  '<testcase classname="eh.kernel.ExampleTest" name="first()"/>'
                  '<testcase classname="eh.kernel.ExampleTest" name="second()"/></testsuite>')
        with self.assertRaises(SystemExit):
            distribution.junit_inventory(self.area, ("kernel",))
        xml.write_text(record)
        self.assertEqual(distribution.junit_inventory(self.area, ("kernel",)), (1, 2))
        for bad in (record.replace('tests="2"', 'tests="0"'), record.replace('skipped="0"', 'skipped="1"'),
                    record.replace('second()', 'first()'), record.replace('second()', 'different()'),
                    record.replace('ExampleTest', 'OldTest'), record[:-12],
                    record.replace('"/>', '"><skipped/></testcase>'),
                    record.replace('"/>', '"><failure/></testcase>'),
                    record.replace('"/>', '"><error/></testcase>')):
            xml.write_text(bad)
            with self.assertRaises(SystemExit):
                distribution.junit_inventory(self.area, ("kernel",))
        xml.write_text(record)
        (reports / "TEST-extra.xml").write_text(record)
        with self.assertRaises(SystemExit):
            distribution.junit_inventory(self.area, ("kernel",))

    def test_launch_permissions(self):
        binaries = self.area / "bin"
        binaries.mkdir()
        posix = binaries / "engineering-harness"
        posix.write_text("CLASSPATH=$APP_HOME/lib/app.jar\n")
        (binaries / "engineering-harness.bat").write_text("set CLASSPATH=%APP_HOME%\\lib\\app.jar\n")
        posix.chmod(0o755)
        distribution.launchers(self.area, {"app.jar"})
        posix.chmod(0o644)
        with self.assertRaises(SystemExit):
            distribution.launchers(self.area, {"app.jar"})

    def test_opensta_inputs(self):
        rev = fetch.PINS["opensta"][2].rsplit("/", 1)[1]
        source = self.area / ("OpenSTA-" + rev)
        source.mkdir()
        self.assertIn("flex", build_engines.GROUPS["sta"])
        self.assertIn("flex", fetch.PINS)
        self.assertEqual(build_engines.opensta_revision(source), rev)
        for directory in ("OpenSTA", "OpenSTA-" + "0"*40, "OpenSTA-" + rev[:8]):
            with self.assertRaises(SystemExit):
                build_engines.opensta_revision(self.area / directory)

    def test_offline_integrity(self):
        with patch.object(fetch, "ROOT", self.area), patch.object(fetch, "PINS", {"sample": PIN}):
            dest = self.area / PIN[0]
            with self.assertRaises(SystemExit):
                fetch.fetch("sample", True)
            dest.write_bytes(PAYLOAD)
            fetch.fetch("sample", True)
            dest.write_bytes(b"changed")
            with self.assertRaises(SystemExit):
                fetch.fetch("sample", True)
            self.assertEqual(dest.read_bytes(), b"changed")
            dest.unlink()
            local = self.area / "copy"
            local.write_bytes(PAYLOAD)
            dest.symlink_to(local)
            with self.assertRaises(SystemExit):
                fetch.fetch("sample", True)
            dest.unlink()
            dest.parent.rmdir()
            dest.parent.symlink_to(self.area, target_is_directory=True)
            with self.assertRaises(SystemExit):
                fetch.fetch("sample", True)

    def test_boundaries(self):
        for name in ("/absolute", "../../x", "oss-cad-suite/../x", "other/tool", "oss-cad-suite/a\\b"):
            with self.assertRaises(SystemExit):
                suite.member_path(tarfile.TarInfo(name))
        for kind, link in [(tarfile.FIFOTYPE, ""), (tarfile.CHRTYPE, ""), (tarfile.LNKTYPE, "bin/x"),
                           (tarfile.SYMTYPE, "/outside"), (tarfile.SYMTYPE, "../../outside")]:
            item = tarfile.TarInfo(suite.BASE + "/bin/link")
            item.type, item.linkname = kind, link
            with self.assertRaises(SystemExit):
                suite.member_path(item)
        item = tarfile.TarInfo(suite.BASE + "/bin/a")
        item.size = suite.MAX_BYTES+1
        with self.assertRaises(SystemExit):
            list(suite.members([item]))

    def test_exact_installation(self):
        archive = self.area / "bundle.tgz"
        with tarfile.open(archive, "w:gz") as tar:
            command = tarfile.TarInfo(suite.BASE + "/bin/program")
            command.size, command.mode = len(PAYLOAD), 0o755
            tar.addfile(command, io.BytesIO(PAYLOAD))
            ref = tarfile.TarInfo(suite.BASE + "/bin/alias")
            ref.type, ref.linkname = tarfile.SYMTYPE, "program"
            tar.addfile(ref)
        with tarfile.open(archive, "r:gz") as tar:
            tar.extractall(self.area, members=suite.members(tar), filter="data")
        target = self.area / suite.BASE
        command, ref = target/"bin/program", target/"bin/alias"
        suite.verify_existing(archive, target)
        command.chmod(0o644)
        with self.assertRaises(SystemExit):
            suite.verify_existing(archive, target)
        command.chmod(0o755)
        command.write_bytes(b"x" * len(PAYLOAD))
        with self.assertRaises(SystemExit):
            suite.verify_existing(archive, target)
        command.write_bytes(PAYLOAD)
        extra = target / "additional"
        extra.write_bytes(PAYLOAD)
        with self.assertRaises(SystemExit):
            suite.verify_existing(archive, target)
        extra.unlink()
        os.link(command, self.area/"link")
        with self.assertRaises(SystemExit):
            suite.verify_existing(archive, target)
        (self.area/"link").unlink()
        ref.unlink()
        ref.symlink_to(archive)
        with self.assertRaises(SystemExit):
            suite.verify_existing(archive, target)


if __name__ == "__main__":
    unittest.main()
