#!/usr/bin/env python3
"""Check historical and current VLSI-Bench evidence without calling an engine during replay."""
import argparse
import contextlib
import copy
import hashlib
from pathlib import Path
import re
import sqlite3
import subprocess
import sys
import tempfile

import bench_test
from protocol_test import ROOT
import verify_store as verifier
from eh_audit.physical import PHYSICAL_INPUTS
from eh_audit.rtl import RTL_INPUTS


def trusted_inputs():
    # Build these from the checkout only. Never load a script from the evidence.
    physical = ROOT / "benchmarks" / "physical"
    names = ("chain.v", "chain.sdc", "chain.tcl", "route.tcl", "tutorial.lib", "tutorial.lef")
    inputs = {n: hashlib.sha256((physical / n).read_bytes()).hexdigest() for n in names}
    technology = {n: inputs[n] for n in ("tutorial.lib", "tutorial.lef")}
    inputs["technology.json"] = verifier.digest(dict(suite="PHYSICAL", data=technology, version="vlsi-bench-1",
                                                      foundryQualified=False))
    assert verifier.digest(inputs) == PHYSICAL_INPUTS
    root = ROOT / "benchmarks" / "rtl"
    with tempfile.TemporaryDirectory(dir=ROOT/".work", prefix="ref-") as directory:
        subprocess.run([sys.executable, "-I", "-B", str(root / "oracles.py"), directory],
                       timeout=30, check=True)
        for t in range(1, 8):
            suite, case = f"T{t}", f"t{t}"
            files = [root / f"{case}.sv", root / "tb.sv", root / "oracles.py",
                     Path(directory) / f"{case}.in", Path(directory) / f"{case}.out"]
            if t in (5, 7):
                files.append(root / "rv32.sv")
            if t in (6, 7):
                files.append(root / "memory.sv")
            inputs = {path.name: hashlib.sha256(path.read_bytes()).hexdigest() for path in files}
            inputs["technology.json"] = verifier.digest(dict(suite=suite, data={}, version="vlsi-bench-1",
                                                              foundryQualified=False))
            assert verifier.digest(inputs) == RTL_INPUTS[suite], suite


def reject_changes(original, raw, check_edits, file_edits, audit):
    """Use correct hashes and lengths for each replacement, without changing the source store."""
    def expect_failure(edit):
        doc = copy.deepcopy(original)
        checks = {item["name"]: item for item in doc["checks"]}
        replacements = {}
        edit(doc, checks, replacements)
        assert doc != original
        try:
            audit(doc, lambda h: replacements[h] if h in replacements else raw(h))
        except ValueError:
            return
        raise AssertionError(f"Undetected change {edit}")

    for change in check_edits:
        expect_failure(lambda doc, checks, files: change(doc, checks))
    for label, name, transform in file_edits:
        def alter(doc, checks, replacements):
            a, = [a for a in checks[label]["artifacts"] if a["name"] == name]
            old = raw(a["blob"]["hash"])
            new = transform(old)
            assert old != new, (label, name)
            key = hashlib.sha256(new).hexdigest()
            a["blob"] = dict(hash=key, bytes=len(new))
            replacements[key] = new
        expect_failure(alter)
    return len(check_edits) + len(file_edits)


def rtl(ev, raw):
    sim, mapped, synth = "rtl-sim", "mapped-sim", "synthesis"

    def wave_signal(name, wrong):
        def change(data):
            symbol = re.search(rb"(?m)^\$var \S+ \d+ (\S+) "+name+rb" ", data)[1]
            return re.sub(rb"(?m)^(?:b[01xz]+ |[01xz])"+re.escape(symbol)+rb"$",
                          lambda _: wrong+symbol, data, count=1)
        return change

    checks = [
        lambda doc, _: doc["inputs"].update({"t1.in": "0"*64}),
        lambda doc, _: doc["inputs"].update({"t1.out": "0"*64}),
        lambda doc, _: doc["inputs"].update({"tb.sv": "0"*64}),
        lambda doc, _: doc["technology"].update(id="tutorial-other"),
        lambda _, cs: cs[sim]["configuration"].update(oracle="0"*64),
        lambda _, cs: cs[sim]["configuration"].update(sampleOffsetPs=5000),
        lambda _, cs: cs[sim]["configuration"].update(traceContract="unknown"),
        lambda _, cs: cs[sim]["configuration"].update(run=["sim"]),
        lambda _, cs: cs[mapped]["configuration"]["sources"].update({"gates.v": "0"*64}),
        lambda _, cs: cs[mapped]["measurements"]["samples"].update(value=3),
        lambda _, cs: cs[synth]["measurements"]["genericCells"].update(value=4),
        lambda _, cs: cs[sim].update(status="FAIL"),
        lambda _, cs: cs[synth].update(status="ERROR"),
    ]
    files = [
        (sim, "trace.vcd", wave_signal(b"clk", b"1")),
        (mapped, "trace.vcd", wave_signal(b"reset", b"1")),
        (sim, "trace.vcd", wave_signal(b"stimulus", b"b10 ")),
        (sim, "trace.vcd", wave_signal(b"observed", b"b0 ")),
        (mapped, "trace.vcd", lambda b: b.replace(b"#5000", b"#4500", 1)),
        (sim, "trace.vcd", lambda b: b.replace(b"#40000", b"#39999")),
        (sim, "trace.vcd", lambda b: b.replace(b"1ps", b"1ns")),
        (mapped, "simulation.log", lambda b: b.replace(b"EH_SAMPLE 2", b"EH_SAMPLE 3")),
        (sim, "simulation.log", lambda b: b.replace(b"EH_COMPLETE", b"missing")),
        (sim, "simulation.log", lambda b: b.replace(b"0000007", b"0000005", 1)),
        (synth, "synth.ys", lambda b: b.replace(b"check -assert", b"check")),
        (synth, "stats.json", lambda b: b.replace(b'"num_cells"', b'"missing"')),
        (synth, "synthesis.log", lambda b: b.split(b"End of script.")[0]),
        (synth, "synthesis.log", lambda b: b+b"\nERROR: synthesis was incomplete\n"),
        (synth, "synthesis.log", lambda b: b.replace(b'"num_ports"', b'"missing"')),
        (synth, "gates.v", lambda b: b.replace(b"module top", b"module different", 1)),
    ]
    return reject_changes(ev, raw, checks, files, verifier.audit_rtl)


def physical(ev, raw):
    route, timing = "routing", "timing"
    checks = [
        lambda doc, _: doc["inputs"].update({"tutorial.lef": "0"*64}),
        lambda doc, _: doc["inputs"].update({"chain.sdc": "0"*64}),
        lambda doc, _: doc["inputs"].update({"route.tcl": "0"*64}),
        lambda _, cs: cs[timing]["configuration"].update(periodNs=2),
        lambda _, cs: cs[timing]["configuration"].update(rc="parasitics extracted"),
        lambda _, cs: cs[route]["configuration"].update(signalOnly=False),
        lambda _, cs: cs[route]["measurements"]["slack"].update(unit="ps"),
        lambda _, cs: cs[route]["measurements"]["slack"].update(value=6),
        lambda _, cs: cs[route].update(observation="Production ready"),
    ]
    files = [
        (route, "routed.def", lambda b: b.replace(b"MICRONS 1000", b"MICRONS 500")),
        (route, "routed.def", lambda b: b.replace(b"x1 EHINV", b"x0 EHINV")),
        (route, "routed.def", lambda b: b.replace(b"PIN A )", b"PIN Y )")),
        (route, "routed.def", lambda b: b.replace(b"V12", b"V23", 1)),
        (route, "routed.def", lambda b: re.sub(rb"NEW metal1 \( \d+ \d+ \) V12", b"", b, count=1)),
        (route, "routed.def", lambda b: b.replace(b"END NETS", b"")),
        (route, "routed.def", lambda b: b.replace(b"+ ROUTED metal", b"+ ROUTED metal4 ( 0 0 ) ( * 500 ) NEW metal", 1)),
        (route, "routed.def", lambda b: b.replace(b"+ ROUTED metal", b"+ ROUTED metal3 ( 200 200 ) ( * 500 ) NEW metal", 1)),
        (route, "routed.def", lambda b: b.replace(b"+ ROUTED metal", b"+ ROUTED metal1 ( 200 30200 ) ( 39000 * ) NEW metal", 1)),
        (route, "violations.rpt", lambda _: b"one short\n"),
        (route, "routing.guide", lambda b: b.replace(b"stage0", b"stage2")),
        (route, "routing.guide", lambda b: b.replace(b"metal1", b"metal4")),
        (route, "routing.guide", lambda _: b"not empty\n"),
        (route, "openroad.log", lambda b: b.replace(b"Number of violations = 0.", b"Number of violations = 1.")),
        (route, "openroad.log", lambda b: b.replace(b"EH_ROUTE_COMPLETE", b"")),
        (route, "openroad.log", lambda b: b.replace(b"(MET)", b"(VIOLATED)")),
        (timing, "sta.log", lambda b: b.replace(b"0.516000", b"0.600000")),
        (timing, "sta.log", lambda b: b.replace(b"x2/Y", b"x3/Y")),
        (timing, "sta.log", lambda b: b.replace(b"0.072000", b"0.070000")),
        (timing, "sta.log", lambda b: b.replace(b"0.384000", b"0.383000")),
        (timing, "sta.log", lambda b: b.replace(b"^ x1/Y", b"v x1/Y")),
        (timing, "sta.log", lambda b: b + b"\nEH_STA_COMPLETE\n"),
    ]
    return reject_changes(ev, raw, checks, files, verifier.audit_physical)


def replay(work):
    before = verifier.inspect_store(work, "STANDARD")
    count = 0
    with contextlib.closing(sqlite3.connect((work / "harness.sqlite").as_uri()+"?mode=ro", uri=True)) as db:
        inspector = verifier.Inspector(work, db)
        cases = {}
        for (h,) in db.execute("SELECT hash FROM proofs"):
            ev = inspector.read(h)
            suite = inspector.read(ev["inputs"]["technology.json"])["suite"]
            cases[suite] = ev
        assert "T1" in cases or "PHYSICAL" in cases
        if "T1" in cases:
            assert before.get("rtlVectors", 0) >= 8 and before.get("rtlNetlists", 0) >= 1, before
            count = rtl(cases["T1"], inspector.raw)
            assert count == 29
        if "PHYSICAL" in cases:
            assert before.get("routedSignalNets") == 5 and before.get("timingPaths") == 2, before
            changed = physical(cases["PHYSICAL"], inspector.raw)
            assert changed == 31
            count += changed
    assert verifier.inspect_store(work, "STANDARD") == before
    print(f"Replayed {before.get('rtlVectors', 0)} samples, {before.get('rtlNetlists', 0)} netlists and "
          f"{before.get('routedSignalNets', 0)} physical nets. Rejected {count} changes.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path, help="Replay an existing benchmark store containing T1 or PHYSICAL")
    args = parser.parse_args()
    if args.workspace:
        replay(args.workspace.resolve())
    else:
        trusted_inputs()
        with tempfile.TemporaryDirectory(dir=ROOT/".work", prefix="bench-replay-") as directory:
            bench_test.run(Path(directory), ["T1"])
            replay(Path(directory))
