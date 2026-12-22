#!/usr/bin/env python3
"""Replay real immutable proof files and reject contradictory records in separate in-memory copies."""
from __future__ import annotations

import argparse
import contextlib
import copy
import hashlib
import json
import re
from pathlib import Path
import sqlite3
import struct
import tempfile

from layout_test import shifted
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
        for mos, rail in (("MN0", "GND"), ("MP0", "VDD")):
            reject = c.call("design_patch", project=project, base=original["revision"],
                            edits=[dict(id=mos, gate=rail)], mode="RESEARCH",
                            idempotencyKey="analog-" + mos, error="VERIFICATION_FAILED")
            report = json.loads(c.artifact(project, reject["details"]["proof"]))
            failures = {"equivalence", "erc", "simulation", "truth", "transient", "pvt"}
            actual = {item["name"]: item["status"] for item in report["checks"]}
            assert actual == {k: "FAIL" if k in failures else "PASS" for k in report["policy"]["required"]}, actual
            assert failures <= set(actual) and c.call("project_state", project=project)["head"]["sequence"] == 1
        physical = c.call("design_patch", project=project, base=original["revision"], layout=True,
                          idempotencyKey="layout")
        report = c.call("verify", project=project, revision=physical["publication"]["revision"], mode="SIGN_OFF")
        assert report["accepted"] and len(report["required"]) == 16


def verify(work, existing=False):
    before = inspect_store(work, "STANDARD")
    with contextlib.closing(sqlite3.connect((work / "harness.sqlite").as_uri()+"?mode=ro", uri=True)) as db:
        defects, = db.execute("SELECT COUNT(*) FROM proofs WHERE mode='RESEARCH' AND accepted=0").fetchone()
        assert defects == 2 or (existing and defects == 0)  # archived runs precede the PVT fault cases
        assert (before["accepted"], before["rejected"], before["revisions"]) == (3,1+defects,2)
        assert before.get("railProofs") == 4+defects and before.get("counterexamples") == 1+defects, before
        assert before.get("spiceRuns", 0) + before.get("legacySpiceRuns", 0) == 6 + 4*defects
        assert before["cmosTimingPaths"] == 1 and before["cmosTransitions"] == 6
        inspector = Inspector(work, db)
        good = inspector.read(db.execute("SELECT hash FROM proofs WHERE mode='SIGN_OFF'").fetchone()[0])
        bad = inspector.read(db.execute("SELECT hash FROM proofs WHERE mode='STANDARD' AND accepted=0").fetchone()[0])
        attempts = 0

        def reject(doc, name, filename, edit):
            nonlocal attempts
            evidence = copy.deepcopy(doc)
            if name is None:
                old = inspector.raw(evidence["inputs"][filename])
            else:
                check, = [v for v in evidence["checks"] if v["name"] == name]
                artifact, = [a for a in check["artifacts"] if a["name"] == filename]
                old = inspector.raw(artifact["blob"]["hash"])
            new = edit(old)
            assert old != new, (name, filename)
            # The replacement is self-consistent by length and digest. Only its meaning is wrong.
            key = hashlib.sha256(new).hexdigest()
            if name is None:
                evidence["inputs"][filename] = key
            else:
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
        reject(good, "pvt", "slow.log", lambda b: re.sub(rb"(?m)^iavg\s*=\s*\S+", b"iavg = -2e-6", b))
        reject(good, "pvt", "slow.log", lambda b: re.sub(rb"(?m)^ts_0\s*=\s*\S+", b"ts_0 = 5.04e-9", b))
        reject(good, "pvt", "fast.log", lambda b: re.sub(rb"(?m)^vo_0_0\s*=\s*\S+", b"vo_0_0 = 3.12", b))
        reject(good, "pvt", "fast.log", lambda b: b.replace(b" done", b" stopped"))
        reject(good, "pvt", "slow.log", lambda b: b + b"\niavg = -2.0e-6\n")
        reject(good, "pvt", "slow.cir", lambda b: b.replace(b"w=600n", b"w=900n"))
        reject(good, "pvt", "typical.cir", lambda b: b.replace(b"0 10f", b"0 15f"))
        reject(good, "transient", "typical.cir", lambda b: b.replace(b"5.05n", b"5.08n"))
        reject(good, "pvt", "slow.dat", lambda b: b.replace(b"v(q0)", b"v(q3)"))
        reject(good, "pvt", "fast.dat", lambda b: b[:-100])
        reject(good, "pvt", "fast.dat", lambda b: b + b"\n")

        def changed_row(raw, index, col, value):
            lines = raw.splitlines(keepends=True)
            row = lines[index].split()
            row[col] = value
            lines[index] = b" ".join(row) + b"\n"
            return b"".join(lines)

        for index, col, value in [(2,0,b"0"), (17,1,b"1.0"), (3000,3,b"-0.0001"), (3,2,b"nan")]:
            reject(good, "pvt", "slow.dat", lambda b: changed_row(b, index, col, value))
        reject(good, "timing", "timing-slow.dat", lambda b: changed_row(b, 18, 1, b"0.01"))
        reject(good, "timing", "timing-fast.cir", lambda b: b.replace(b"FALL=1", b"RISE=1"))
        reject(good, "timing", "transitions.json", lambda b: re.sub(rb'"slewPs":[0-9.]+', b'"slewPs":2', b))
        reject(good, "timing", "transitions.json", lambda b: b.replace(b'"inputRises":true', b'"inputRises":false'))
        reject(good, "timing", "measured.lib", lambda b: b.replace(b"cell_fall", b"cell_rise"))
        reject(good, "timing", "timing.sdc", lambda b: b.replace(b"-period 1.0", b"-period 2.0"))
        reject(good, "timing", "timing.log", lambda b: b.replace(b"EH_STA_DONE", b""))
        reject(good, "timing", "timing.log", lambda b: b.replace(b"0.100000 ^ input", b"0.200000 ^ input"))
        reject(good, "timing", "timing.log", lambda b: b.replace(b"clock reconvergence pessimism", b"clock uncertainty"))
        reject(good, "timing", "timing.log", lambda b: b.replace(b"^ A (in)", b"v A (in)"))
        reject(good, "timing", "timing.log", lambda b: b.replace(b"v Y (out)", b"^ Y (out)"))
        reject(good, "timing", "timing.log", lambda b: b.replace(b"slack (MET)", b"slack (VIOLATED)"))
        reject(good, "timing", "timing.log", lambda b: b.replace(b"Startpoint: A", b"Startpoint: B"))
        reject(good, "timing", "timing.log", lambda b: b.replace(b"clock reference (rise edge)", b"clock inverted (fall edge)"))
        for name, metric, field, value in [
            ("area", "gateArea", "value", 12), ("transient","sampleMargin","value",1),
            ("pvt","delay","unit","ns"), ("pvt","averagePower","value",1),
            ("pvt","slow.fallDelay","value",3), ("timing","maxDelay","value",25),
            ("timing","slack","value",10),
        ]:
            changed = copy.deepcopy(good)
            check, = [v for v in changed["checks"] if v["name"] == name]
            check["measurements"][metric][field] = value
            try:
                audit_cmos(changed, inspector.raw)
            except ValueError:
                attempts += 1
            else:
                raise AssertionError(f"Undetected alteration of {name}.{metric}")
        assert attempts == 58

        def layer(b, target=None):
            index = b.index(b"\x00\x04\x08\x00\x00\x06\x0d\x02")+8
            old, = struct.unpack_from(">H", b, index)
            changed = target if target is not None else (45 if old == 46 else 46)
            return b[:index] + struct.pack(">H", changed) + b[index+2:]

        for file in ("native.gds", "roundtrip.gds"):
            reject(good, "gds-roundtrip", file, shifted)
            reject(good, "gds-roundtrip", file, layer)
            reject(good, "gds-roundtrip", file, lambda b: layer(b, 127))
            reject(good, "gds-roundtrip", file, lambda b: b[:110])
            reject(good, "gds-roundtrip", file, lambda b: b + b"\x01")
        reject(good, "gds-roundtrip", "gds.tsv", lambda b: b.replace(b"100", b"101", 1))
        reject(good, "gds-roundtrip", "gds.tsv", lambda b: b.replace(b"true", b"false", 1))
        reject(good, "gds-roundtrip", "gds.tsv", lambda b: b+b)
        reject(good, "layout-drc", "layout-drc.tsv", lambda b: b.replace(b"\t0", b"\t1"))
        reject(good, "layout-drc", "layout-drc.tsv", lambda b: b+b"unexplained error\n")
        reject(good, "ncc", "ncc.tsv", lambda b: b.replace(b"true", b"false"))
        reject(good, "ncc", "ncc.tsv", lambda b: b+b)
        reject(good, "ncc", "electric-layout-check.log", lambda b: b.replace(b"sizes match", b"sizes differ"))
        reject(good, None, "layout.gds", shifted)
        reject(good, None, "layout.json", lambda b: b.replace(b'"rectangles":100', b'"rectangles":101'))
        reject(good, None, "layout.json", lambda b: b.replace(b'"25":8', b'"25":9'))
        reject(good, None, "layout.json", lambda b: b.replace(b'"boundingBoxNm":[-', b'"boundingBoxNm":['))
        reject(good, None, "layout.json", lambda b: re.sub(rb'"geometryHash":"\w+"', b'"geometryHash":"0"', b))
        reject(good, None, "layout.jelib", lambda b: b.replace(b"mocmos", b"another"))
        assert attempts == 82
        for name, section, field, value in (
                ("layout-drc", "measurements", "gdsBoundingBox", dict(unit="um^2", value=12)),
                ("layout-drc", "measurements", "gdsBoundingBox", dict(unit="nm^2", value=393.24)),
                ("ncc", "configuration", "lambdaNm", 100),
                ("ncc", "configuration", "jar", "0"*64),
                ("gds-roundtrip", "configuration", "technology", "other")):
            changed = copy.deepcopy(good)
            check, = [v for v in changed["checks"] if v["name"] == name]
            check[section][field] = value
            try:
                audit_cmos(changed, inspector.raw)
            except ValueError:
                attempts += 1
            else:
                raise AssertionError(f"Undetected layout change to {name}.{field}")

        # All three reports can refer to the same modified log.
        changed = copy.deepcopy(good)
        logs = [file for c in changed["checks"] for file in c["artifacts"]
                if file["name"] == "electric-layout-check.log"]
        assert len(logs) == 3
        old = inspector.raw(logs[0]["blob"]["hash"])
        new = old.replace(b"sizes match", b"sizes differ")
        assert new != old
        key = hashlib.sha256(new).hexdigest()
        for file in logs:
            file["blob"] = dict(hash=key, bytes=len(new))
        try:
            audit_cmos(changed, lambda h: new if h == key else inspector.raw(h))
        except ValueError:
            attempts += 1
        else:
            raise AssertionError("Undetected NCC contradiction in shared Electric log")
        assert attempts == 88
        reject(bad, "erc", "erc.json", lambda b: b.replace(b"MN0", b"MP0"))
        reject(bad, "erc", "erc.json", lambda b: b.replace(b"FLOATING:Y", b"CONTENTION:Y"))
        reject(bad, "truth", "truth.json", lambda b: b.replace(b'"output":"z"', b'"output":"1"'))
        reject(bad, None, "logic.json", lambda b: b.replace(b"FLOATING:Y", b"FLOATING:A"))
        reject(good, "equivalence", "proof.v", lambda b: b.replace(b"~i[0]", b" i[0]"))
        reject(good, "equivalence", "proof.v", lambda b: b.replace(b"l3 = (i[0]", b"l3 = (~i[0]"))
        reject(good, "equivalence", "proof.v", lambda b: b.replace(b"(o[0] == l3)", b"(o[0] == 1'b0)"))
        reject(good, "equivalence", "proof.v", lambda b: b.replace(b".o(a)", b".o(b)"))
        reject(good, "partition-equivalence", "actual.v", lambda b: b.replace(b"~i[0]", b" i[0]"))
        reject(good, "partition-equivalence", "expected.v", lambda b: b.replace(b"drive_fault = 1'b0", b"drive_fault = 1'b1"))
        reject(good, "partition-equivalence", "verify.eqy", lambda b: b.replace(b"group o drive_fault", b"group o"))
        reject(good, "partition-equivalence", "verify.eqy", lambda b: b.replace(b"actual.v", b"expected.v"))
        reject(good, "properties", "proof.v", lambda b: b.replace(b"== (~i[0])", b"== (i[0])"))
        reject(good, "properties", "proof.v", lambda b: b.replace(b".o(observed)", b".o()"))
        reject(good, "properties", "verify.sby", lambda b: b.replace(b"depth 2", b"depth 1"))
        reject(good, "properties", "verify.sby", lambda b: b.replace(b"mode prove", b"mode cover"))

        # The new witness is syntactically valid and the observation is changed to agree with it.
        for wire, value in (("i", "0"), ("logic_fault", "1")):
            altered = copy.deepcopy(bad)
            sat = next(c for c in altered["checks"] if c["name"] == "equivalence")
            ref = next(x for x in sat["artifacts"] if x["name"] == "witness.json")
            witness = json.loads(inspector.raw(ref["blob"]["hash"]))
            entry = next(s for s in witness["signal"] if s["name"] == wire)
            assert entry["wave"] != value + "4"
            sat["observation"] = sat["observation"].replace(f"{wire}={entry['wave'][0]}", f"{wire}={value}")
            entry["wave"] = value + "4"
            data = json.dumps(witness).encode()
            key = hashlib.sha256(data).hexdigest()
            ref["blob"] = dict(hash=key, bytes=len(data))
            try:
                audit_cmos(altered, lambda h: data if h == key else inspector.raw(h))
            except ValueError:
                attempts += 1
            else:
                raise AssertionError(f"Undetected fabricated SAT witness for {wire}")
        assert attempts == 106
        assert before["conductionVectors"] == before["waveformVectors"] == 2*before["proofs"]
        assert before["directedVectors"] == before["conductionVectors"]
        assert before["layoutReports"] == 2 and before["gdsRectangles"] == 200
    assert inspect_store(work,"STANDARD") == before
    print(f"Verified SIGN_OFF and rejected {attempts} altered records without changing the store")


def presets(work, existing):
    """Exercise all standard functions through the public MCP interface with a fixed resource policy."""
    functions = ("INV", "BUFFER", "NAND2", "NOR2", "AND2", "OR2", "XOR2", "XNOR2", "MUX2", "HALF_ADDER", "FULL_ADDER")
    if not existing:
        work.mkdir(parents=True, exist_ok=True)
        assert not (work / "harness.sqlite").exists(), "use an empty workspace or --verify-existing"
        limits = work / "limits.json"
        with limits.open("x") as stream:
            json.dump(dict(cpus=1, memoryMiB=1024, diskMiB=2048, processes=8, taskSeconds=300,
                           processSeconds=90, outputBytes=2097152, strictOsLimits=False), stream)
        with Client(work, ["--limits", str(limits), "--minimum-publish-mode", "STANDARD"]) as c:
            for gate in functions:
                project = gate.lower()
                c.call("project_open", project=project)
                created = c.call("design_create", project=project, name="unit", gate=gate,
                                 layout=True, idempotencyKey="create")
                base = created["publication"]["revision"]
                report = c.call("verify", project=project, revision=base, mode="SIGN_OFF")
                assert report["accepted"] and report["revision"] == base and len(report["required"]) == 16, report
                assert c.call("project_state", project=project)["head"]["revision"] == base
                print(gate, "SIGN_OFF", report["proof"], flush=True)
    stats = inspect_store(work, "STANDARD")
    assert set(stats["heads"]) == {g.lower() for g in functions}
    assert stats["revisions"] == len(functions) and stats["proofs"] == stats["accepted"] == 2*len(functions)
    assert stats["conductionVectors"] == stats["directedVectors"] == stats["waveformVectors"] == 96
    assert stats["layoutReports"] == stats["nativeSchematics"] == stats["railProofs"] == stats["proofs"]
    assert stats["outcomes"] == {"PASS": len(functions)*(11 + 16)}
    print(json.dumps({k: v for k, v in stats.items() if k != "heads"}, sort_keys=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    parser.add_argument("--verify-existing", action="store_true")
    parser.add_argument("--all-presets", action="store_true", help="run full SIGN_OFF for all 11 built-in functions")
    args = parser.parse_args()

    def run(work):
        if args.all_presets:
            presets(work, args.verify_existing)
        else:
            if not args.verify_existing:
                create(work)
            verify(work, args.verify_existing)

    if args.workspace:
        run(args.workspace.resolve())
    else:
        if args.verify_existing:
            parser.error("--verify-existing requires a workspace")
        with tempfile.TemporaryDirectory(dir=ROOT/".work", prefix="evidence-") as directory:
            run(Path(directory))
