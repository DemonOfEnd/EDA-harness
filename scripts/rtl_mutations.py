#!/usr/bin/env python3
"""Check that each RTL oracle rejects a targeted defect in a real Icarus simulation."""
from __future__ import annotations

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
RTL = ROOT / "benchmarks/rtl"
MUTANTS = {
    "t1": ("t1.sv", "xor xor0", "or xor0"),
    "t2": ("t2.sv", "carry[0] = stimulus[16]", "carry[0] = 0"),
    "t3": ("t3.sv", "y = a-b", "y = a+b"),
    "t4": ("t4.sv", "if (acc != 0)", "if (acc == 0)"),
    "t5": ("rv32.sv", "result = $signed(a) >>> b[4:0]", "result = a >> b[4:0]"),
    "t6": ("memory.sv", "tag[slot] == word[3:2]", "1'b1"),
    "t7": ("memory.sv", "if (word == 0) gpio <= merged", "if (word == 0) gpio <= 0"),
}


def exercise(work):
    env = {"PATH": os.environ["PATH"], "HOME": str(work), "TMPDIR": str(work), "LC_ALL": "C"}
    if "SystemRoot" in os.environ:
        env["SystemRoot"] = os.environ["SystemRoot"]

    def invoke(*args):
        return subprocess.run(args, check=True, capture_output=True, timeout=90,
                              cwd=work, text=True, env=env).stdout.splitlines()

    invoke(sys.executable, "-I", "-B", str(RTL / "oracles.py"), ".")
    for suite, (source, before, after) in MUTANTS.items():
        design = [suite+".sv"]
        if suite in ("t5", "t7"):
            design.append("rv32.sv")
        if suite in ("t6", "t7"):
            design.append("memory.sv")
        for file in design + ["tb.sv"]:
            (work / file).write_bytes((RTL / file).read_bytes())
        (work / "stimulus.hex").write_bytes((work / f"{suite}.in").read_bytes())
        reference = (work / f"{suite}.out").read_text().splitlines()
        for defect in (False, True):
            if defect:
                text = (work / source).read_text()
                assert text.count(before) == 1
                (work / source).write_text(text.replace(before, after))
            invoke("iverilog", "-g2012", "-s", "tb", "-o", "sim", *design, "tb.sv")
            output = invoke("vvp", "-n", "sim")
            rows = [s for s in output if s.startswith("EH_SAMPLE ")]
            assert len(rows) == len(reference) and output.count(f"EH_COMPLETE {len(rows)}") == 1
            changed = [i for i, line in enumerate(rows) if line != f"EH_SAMPLE {i} {reference[i]}"]
            assert bool(changed) == defect, (suite, defect, changed[:5])
            if defect:
                print(json.dumps({"suite": suite.upper(), "firstMismatch": changed[0], "mismatches": len(changed),
                                  "samples": len(rows), "mutant": after, "rejected": True}), flush=True)


if __name__ == "__main__":
    (ROOT / ".work").mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=ROOT / ".work", prefix="mutants-") as directory:
        exercise(Path(directory))
