#!/usr/bin/env python3
"""Replay real immutable proof files and reject contradictory records in separate in-memory copies."""
from __future__ import annotations

import argparse
import contextlib
import copy
import hashlib
from pathlib import Path
import sqlite3
import tempfile

from protocol_test import Client, ROOT
from verify_store import Inspector, audit_cmos, inspect_store


def create(work):
    project = "evidence"
    with Client(work, ["--minimum-publish-mode", "STANDARD"]) as c:
        c.call("project_open", project=project)
        original = c.call("design_create", project=project, name="inv", gate="INV",
                          idempotencyKey="good")["publication"]
        bad = c.call("design_patch", project=project, base=original["revision"], edits=[dict(id="MN0", gate="GND")],
                     idempotencyKey="bad", error="VERIFICATION_FAILED")
        assert bad["details"]["proof"]
        physical = c.call("design_patch", project=project, base=original["revision"], layout=True,
                          idempotencyKey="layout")
        report = c.call("verify", project=project, revision=physical["publication"]["revision"], mode="SIGN_OFF")
        assert report["accepted"] and len(report["required"]) == 16


def verify(work):
    before = inspect_store(work, "STANDARD")
    assert (before["accepted"], before["rejected"], before["revisions"]) == (3,1,2)
    assert before.get("railProofs") == 4 and before.get("counterexamples") == 1, before
    with contextlib.closing(sqlite3.connect((work / "harness.sqlite").as_uri()+"?mode=ro", uri=True)) as db:
        inspector = Inspector(work, db)
        good = inspector.read(db.execute("SELECT hash FROM proofs WHERE mode='SIGN_OFF'").fetchone()[0])
        bad = inspector.read(db.execute("SELECT hash FROM proofs WHERE accepted=0").fetchone()[0])
        attempts = 0

        def reject(doc, name, filename, edit):
            nonlocal attempts
            evidence = copy.deepcopy(doc)
            check, = [v for v in evidence["checks"] if v["name"] == name]
            artifact, = [a for a in check["artifacts"] if a["name"] == filename]
            old = inspector.raw(artifact["blob"]["hash"])
            new = edit(old)
            assert old != new, (name, filename)
            # The replacement is self-consistent by length and digest. Only its meaning is wrong.
            key = hashlib.sha256(new).hexdigest()
            artifact["blob"] = dict(hash=key, bytes=len(new))
            try:
                audit_cmos(evidence, lambda h: new if h == key else inspector.raw(h))
            except ValueError:
                attempts += 1
            else:
                raise AssertionError(f"Undetected alteration in {name}/{filename}")

        reject(good, "reopen", "extracted.tsv", lambda b: b.replace(b"MN0", b"MN1"))
        reject(good, "schematic-drc", "drc.tsv", lambda b: b.replace(b"\t0", b"\t1"))
        reject(good, "erc", "erc.json", lambda _: b'["FLOATING:Y"]')
        reject(good, "truth", "truth.json", lambda b: b.replace(b'"output":"1"', b'"output":"0"'))
        reject(good, "simulation", "simulation.log", lambda b: b.replace(b"EH_DONE", b""))
        reject(good, "simulation", "simulation.log", lambda b: b.replace(b"EH_ROW 0 1", b"EH_ROW 0 z"))
        reject(good, "simulation", "trace.vcd", lambda _: b"no traces\n")
        reject(good, "equivalence", "proof.ys", lambda b: b.replace(b"-prove mismatch 0", b"-prove mismatch 1"))
        reject(good, "equivalence", "proof.v", lambda b: b.replace(b"drive_fault | logic_fault", b"logic_fault"))
        reject(good, "equivalence", "reference.v", lambda b: b.replace(b"o = 1'b1", b"o = 1'b0"))
        reject(good, "equivalence", "yosys.log", lambda _: b"No errors\n")
        reject(good, "equivalence", "yosys.log", lambda b: b + b"\nSAT proof finished - model found: FAIL!\n")
        reject(good, "partition-equivalence", "eqy-partition.json", lambda b: b.replace(b'"drive_fault"', b'"ignored"'))
        reject(good, "partition-equivalence", "eqy.log", lambda b: b.replace(b"Successfully proved designs", b"No result"))
        reject(good, "properties", "sby.log", lambda b: b.replace(b"pass for induction", b"inconclusive"))
        reject(good, "properties", "sby-status.txt", lambda _: b"UNKNOWN 0 0\n")
        reject(bad, "equivalence", "witness.json", lambda b: b.replace(b'"14"', b'"04"'))
        reject(bad, "equivalence", "yosys.log", lambda _: b"proof did fail\n")
        reject(good, "simulation", "trace.vcd", lambda b: b.replace(b"#10\n", b"#12\n"))
        reject(good, "simulation", "trace.vcd", lambda b: b.replace(b"1!\n", b"0!\n"))
        for name in ("properties", "partition-equivalence"):
            changed = copy.deepcopy(good)
            check, = [v for v in changed["checks"] if v["name"] == name]
            del check["configuration"]["model"]
            try:
                audit_cmos(changed, inspector.raw)
            except ValueError:
                attempts += 1
            else:
                raise AssertionError(f"Undetected formal model mismatch in {name}")
        assert attempts == 22
    assert inspect_store(work,"STANDARD") == before
    print(f"Verified SIGN_OFF and rejected {attempts} altered records without changing the store")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    parser.add_argument("--verify-existing", action="store_true")
    args = parser.parse_args()
    if args.workspace:
        if not args.verify_existing:
            create(args.workspace.resolve())
        verify(args.workspace.resolve())
    else:
        if args.verify_existing:
            parser.error("--verify-existing requires a workspace")
        with tempfile.TemporaryDirectory(dir=ROOT/".work",prefix="evidence-") as directory:
            create(Path(directory))
            verify(Path(directory))
