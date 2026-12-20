#!/usr/bin/env python3
"""Check a finished paced endurance run using both storage integrity and independent Boolean equations."""
from __future__ import annotations

import argparse
from collections import Counter
import contextlib
import json
from pathlib import Path
import sqlite3
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
from verify_store import Inspector, inspect_store, require  # noqa: E402

GATES = ("INV", "NAND2", "NOR2", "XOR2", "MUX2", "HALF_ADDER")


def rows(gate):
    if gate == "MAJORITY":
        for word in range(8):
            bits = f"{word:03b}"
            yield f"EH_ROW {bits} {int(bits.count('1') >= 2)}"
        return
    if gate == "CMP":
        # Derive the ordering from the most significant unequal input pair, independently of integer comparison.
        for word in range(16):
            bits = f"{word:04b}"
            mismatch = next(((a, b) for a,b in zip(bits[:2],bits[2:]) if a != b), None)
            expected = "010" if mismatch is None else "100" if mismatch[0] == "1" else "001"
            yield f"EH_ROW {bits} {expected}"
        return
    width = {"INV": 1, "MUX2": 3}.get(gate, 2)
    for n in range(1 << width):
        bits = format(n, f"0{width}b")
        a, b, select = (int(v) for v in bits.ljust(3, "0"))
        value = {"INV": str(1-a), "NAND2": str(1-a*b), "NOR2": str(int(a+b == 0)),
                 "XOR2": str(a ^ b), "MUX2": str(b if select else a),
                 "HALF_ADDER": str(a ^ b) + str(a & b)}[gate]
        yield f"EH_ROW {bits} {value}"


def run(base, seconds):
    progress = json.loads((base / "progress.json").read_text())
    require(progress["state"] == "passed" and progress["active"] >= seconds, "endurance target not met")
    settings = progress.get("settings")
    if settings is not None:
        require(settings["seconds"] >= seconds and settings["profile"] in ("classic", "mixed"),
                "unexpected duration or workload")
    schedule = ("MAJORITY", "CMP") + GATES if settings and settings["profile"] == "mixed" else GATES
    state = base / "state"
    result = inspect_store(state, "STANDARD")
    require(result["heads"] == {"soak": progress["head"]} and
            result["revisions"] == result["proofs"] == result["accepted"] == progress["n"] and
            result["objects"] == progress["verified_objects"], "progress and actual publications disagree")
    counts = Counter()
    vectors = 0
    with contextlib.closing(sqlite3.connect((state / "harness.sqlite").as_uri()+"?mode=ro", uri=True)) as db:
        inspector = Inspector(state, db)
        require(db.execute("SELECT COUNT(*) FROM requests").fetchone()[0] == progress["n"], "unexpected request count")
        for seq, proof, key in db.execute("""SELECT r.seq,r.proof,q.token FROM revisions r LEFT JOIN requests q
                ON q.project=r.project AND q.result=r.hash AND q.state='PUBLISHED' ORDER BY r.seq"""):
            index = seq - 1
            require(key == f"iteration{index}", f"idempotency mismatch at {seq}")
            ev = inspector.read(proof)
            intent = inspector.read(ev["inputs"]["intent.json"])
            gate = schedule[index % len(schedule)]
            reference = list(rows(gate))
            contract = gate
            if gate in ("MAJORITY", "CMP"):
                pins = (["LEFT", "CENTER", "RIGHT"], ["VOTE"]) if gate == "MAJORITY" else (
                    ["A1", "A0", "B1", "B0"], ["GT", "EQ", "LT"])
                contract = dict(inputs=pins[0], outputs=pins[1], schema=1,
                                rows=[line.split()[-1] for line in reference])
                require("mapping.json" in ev["inputs"], f"missing synthesized network at {seq}")
            require(intent.get("hierarchical", False) == (gate == "CMP") and
                    ("hierarchy" in ev["policy"]["required"]) == (gate == "CMP"),
                    f"hierarchy mismatch at {seq}")
            require(intent["gate"] == contract and intent["nWidth"] == 3 + index % 3 and
                    intent["pWidth"] == 6 + index % 5, f"intent mismatch at {seq}")
            checks = {ch["name"]: ch for ch in ev["checks"]}
            require(checks["simulation"]["engine"] == "iverilog" and checks["equivalence"]["engine"] == "yosys",
                    f"verification engines changed at {seq}")
            logs = {a["name"]: a["blob"] for a in checks["simulation"]["artifacts"]}
            require(logs["trace.vcd"]["bytes"] > 0, f"missing VCD at {seq}")
            raw = inspector.path(logs["simulation.log"]["hash"]).read_text()
            observed = [line for line in raw.splitlines() if line.startswith("EH_")]
            require(observed == reference + ["EH_DONE"], f"Boolean mismatch at {seq}")
            netlist = logs["switches.v"]["hash"]
            require(netlist == ev["inputs"]["switches.v"], f"simulation input mismatch at {seq}")
            counts[gate] += 1
            vectors += len(reference)
    require(vectors == progress["vectors"] and sum(counts.values()) == progress["n"], "exposure mismatch")
    result.update(gates=dict(counts), vectors=vectors, pacedSeconds=progress["active"],
                  elapsedSeconds=progress["end"]-progress["start"], sessions=progress["restarts"],
                  longestTransactionSeconds=progress["max_transaction_seconds"])
    if settings:
        result.update(build=settings["build"], profile=settings["profile"])
    print(json.dumps(result, sort_keys=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dir", type=Path, required=True)
    parser.add_argument("--seconds", type=int, default=36000)
    args = parser.parse_args()
    run(args.dir.resolve(), args.seconds)
