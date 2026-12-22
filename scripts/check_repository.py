#!/usr/bin/env python3
"""Reject ignored paths even if staged with -f, unreviewed binaries and vendored Electric."""
from __future__ import annotations

import argparse
import hashlib
import io
import pathlib
import subprocess
import sys
import zipfile

from fetch import PINS, validate

ROOT = pathlib.Path(__file__).resolve().parents[1]
WRAPPER = "gradle/wrapper/gradle-wrapper.jar"
WRAPPER_SHA = "81a82aaea5abcc8ff68b3dfcb58b3c3c429378efd98e7433460610fecd7ae45f"
FORBIDDEN = [
    "vendor/electric/source/com/sun/electric/Main.java", "vendor/electric/electric-9.08.1.jar",
    "third_party/README.md", "third-party/eqy.py", "kernel/src/main/java/com/sun/electric/Foo.java",
    "gradle/wrapper/other.jar", ".work/bin/yosys", "runtime/ngspice", "tools/sby", "lib/a.jar",
    "build/libs/harness.jar", "storage/build/tmp/Foo.kt", "storage/build/gradle.lockfile",
    ".gradle/caches/state.json", "docs/.cache/page.md", "scripts/__pycache__/x.pyc",
    "benchmarks/artifacts/report.json", "docs/tmp/report.md", ".env", "test.sqlite-wal",
    "harness/src/test/resources/corpus.jelib", "output.vcd", "download.tar.gz", "cache/.lock",
    "scripts/eh_audit/venv/trace.py", "scripts/eh_audit/external.py",
    "scripts/vendor/eqy.py", "docs/dependencies/license.md", "benchmarks/cache/traces.json",
    "scripts/eda/tool.py", "examples/third_party/other.v", "docs/caches/agent.md", "benchmarks/bazel-bin/a.json",
    "docs/.serena/test.md", "scripts/.rtk/history.json", "docs/.codex/notes.md",
    "scripts/.pytest_cache/README.py", "scripts/.mypy_cache/state.json", "benchmarks/.hypothesis/generated.py",
    "scripts/__pypackages__/example.py", "scripts/.ruff_cache/version.json", "scripts/.direnv/start.sh",
    "notes.tmp.md", "local.gradle.kts", "scripts/versions.local.json", "scripts/install-cache.json",
    "scripts/.tmp/runner.py", "scripts/libexec/eqy.py", "scripts/electric-release/unpack.py",
    "benchmarks/run.json", "benchmarks/pvt/metrics.json", "benchmarks/working/trace.v",
    "benchmarks/outputs/dut.sv", "benchmarks/physical/routed.def", "benchmarks/physical/mapped.v",
    "benchmarks/results/generated.py", "docs/.tmp/reference.md", "docs/backups/install.md",
    "kernel/src/testing/eh/Unused.kt", "vlsi/src/main/java/somevendor/Electric.java",
    "vlsi/src/test/resources/CACHE.json", "config/dev.json", "examples/download/test.sv",
    "scripts/install.bak.py", "benchmarks/workbench.old.py", "scripts/eqy.py", "scripts/sby.py",
    "docs/operations/notes.bak.md", "harness/src/main/kotlin/eh/harness/Task.old.kt",
    "benchmarks/rtl/mapped.sv",
]
ALLOWED = [
    WRAPPER, "gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.properties",
    "gradle/verification-metadata.xml", "kernel/src/main/kotlin/eh/kernel/Model.kt",
    "scripts/fetch.py", "docs/operations/install.md", "storage/gradle.lockfile",
    "scripts/eh_audit/__init__.py", "scripts/eh_audit/common.py", "scripts/eh_audit/thermal.py", "scripts/eh_audit/rtl.py",
    "scripts/eh_audit/physical.py", "scripts/eh_audit/layout.py", "scripts/eh_audit/schematic.py",
    "scripts/eh_audit/switches.py", "scripts/eh_audit/formal.py",
    "scripts/eh_audit/analog.py", "scripts/eh_audit/timing.py", "scripts/eh_audit/optimization.py",
    "scripts/dependencies.json", "scripts/digital_tools.py", ".github/workflows/verification.yml",
    "README.md", "ARCHITECTURE.md", "CHANGELOG.md", "THIRD_PARTY_NOTICES.md",
    "docs/adr/002-publication.md", "scripts/rail_faults_test.py", "benchmarks/rtl/t4.sv",
    "benchmarks/physical/tutorial.lef", "electric-worker/src/main/java/eh/electric/Worker.java",
    "storage/src/main/resources/schema.sql",
    "thermal/src/main/resources/META-INF/services/eh.kernel.Backend",
    "vlsi/src/test/kotlin/eh/vlsi/SatEvidenceTest.kt",
]


def git(*args: str, data: bytes = b"", codes: tuple[int, ...] = (0,)) -> bytes:
    p = subprocess.run(["git", *args], input=data, stdout=subprocess.PIPE, cwd=ROOT, check=False)
    if p.returncode not in codes:
        raise SystemExit(f"git {args[0]} returned {p.returncode}")
    return p.stdout


def ignored(paths: list[str]) -> set[str]:
    if not paths:
        return set()
    raw = git("check-ignore", "--no-index", "--stdin", "-z",
              data=("\0".join(paths) + "\0").encode(), codes=(0, 1))
    return set(filter(None, raw.decode().split("\0")))


def electric_sources() -> set[bytes]:
    jar, checksum, _ = PINS["electric"]
    validate(ROOT / jar, checksum)
    with zipfile.ZipFile(ROOT / jar) as source:
        entries = [item for item in source.infolist() if item.filename.endswith(".java")]
        if not entries:
            sys.exit("No Electric Java sources in reference JAR")
        result = {hashlib.sha256(source.read(item)).digest() for item in entries}
    print(f"Reference: {len(entries)} pinned Electric Java sources, {len(result)} distinct digests")
    return result


def scan(compare_electric=False) -> None:
    failures = []
    upstream = electric_sources() if compare_electric else set()
    missing = set(FORBIDDEN) - ignored(FORBIDDEN)
    blocked = ignored(ALLOWED)
    if missing or blocked:
        failures.append(f"ignore rule regression, leaked={sorted(missing)}, blocked={sorted(blocked)}")

    paths = set()
    blobs: dict[str, set[str]] = {}
    # Include commits lost from refs and reflogs when their objects still exist locally.
    inventory = git("cat-file", "--batch-all-objects", "--batch-check=%(objecttype) %(objectname)")
    commits = sorted({row.split()[1] for row in inventory.decode().splitlines() if row.startswith("commit ")})
    for ref in [*commits, "INDEX"]:
        raw = git("ls-files", "-s", "-z") if ref == "INDEX" else git("ls-tree", "-r", "-z", ref)
        for record in filter(None, raw.split(b"\0")):
            meta, name = record.split(b"\t", 1)
            mode, field2, field3 = meta.decode().split()
            path = name.decode()
            oid = field2 if ref == "INDEX" else field3
            if mode not in {"100644", "100755"}:
                failures.append(f"{ref} contains a link or submodule at {path}")
                continue
            paths.add(path)
            blobs.setdefault(oid, set()).add(path)

    for path in sorted(ignored(sorted(paths))):
        failures.append(f"disallowed path in index or history: {path}")
    if blobs:
        data = git("cat-file", "--batch-check=%(objectname) %(objectsize)",
                   data=("\n".join(blobs) + "\n").encode())
        limit = 4 * 1024 * 1024
        small = []
        for line in data.decode().splitlines():
            oid, size = line.split()
            if int(size) > limit:
                failures.append(f"oversized blob {oid} at {sorted(blobs[oid])}")
            else:
                small.append(oid)
        # Batch to avoid a new Git process for every historical blob. Bound peak buffering.
        for start in range(0, len(small), 16):
            chunk = small[start:start + 16]
            stream = io.BytesIO(git("cat-file", "--batch", data=("\n".join(chunk) + "\n").encode()))
            for oid in chunk:
                identity, kind, size = stream.readline().decode().split()
                if identity != oid or kind != "blob":
                    sys.exit("Unexpected git cat-file response")
                content = stream.read(int(size))
                if len(content) != int(size) or stream.read(1) != b"\n":
                    sys.exit("Truncated git cat-file response")
                check_content(oid, content, blobs, failures, upstream)

    if failures:
        sys.exit("\n".join(failures))
    print(f"OK: {len(commits)} commits, index, {len(paths)} unique paths, {len(blobs)} blobs,"
          f" {len(FORBIDDEN) + len(ALLOWED)} path checks")


def check_content(oid, content, blobs, failures, upstream=()):
    if upstream and hashlib.sha256(content).digest() in upstream:
        failures.append(f"Identical Electric source contents at {sorted(blobs[oid])}")
    elif blobs[oid] == {WRAPPER}:
        if hashlib.sha256(content).hexdigest() != WRAPPER_SHA:
            failures.append(f"unverified Gradle Wrapper JAR {oid}")
    elif b"\0" in content or content.startswith((b"PK\x03\x04", b"\x7fELF")):
        failures.append(f"unexpected binary at {sorted(blobs[oid])}")
    elif b"package com.sun.electric" in content and any(
            f.endswith((".java", ".kt")) for f in blobs[oid]):
        failures.append(f"Electric source at {sorted(blobs[oid])}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--compare-electric", action="store_true",
                        help="Also match all text against exact Java contents in the local pinned JAR")
    scan(parser.parse_args().compare_electric)
