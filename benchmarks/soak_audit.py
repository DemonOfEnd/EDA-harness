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
            gate = GATES[index % len(GATES)]
            require(intent["gate"] == gate and intent["nWidth"] == 3 + index % 3 and
                    intent["pWidth"] == 6 + index % 5, f"intent mismatch at {seq}")
            checks = {ch["name"]: ch for ch in ev["checks"]}
            require(checks["simulation"]["engine"] == "iverilog" and checks["equivalence"]["engine"] == "yosys",
                    f"verification engines changed at {seq}")
            logs = {a["name"]: a["blob"] for a in checks["simulation"]["artifacts"]}
            require(logs["trace.vcd"]["bytes"] > 0, f"missing VCD at {seq}")
            raw = inspector.path(logs["simulation.log"]["hash"]).read_text()
            observed = [line for line in raw.splitlines() if line.startswith("EH_")]
            reference = list(rows(gate))
            require(observed == reference + ["EH_DONE"], f"Boolean mismatch at {seq}")
            netlist = logs["switches.v"]["hash"]
            require(netlist == ev["inputs"]["switches.v"], f"simulation input mismatch at {seq}")
            counts[gate] += 1
            vectors += len(reference)
    require(vectors == progress["vectors"] and sum(counts.values()) == progress["n"], "exposure mismatch")
    result.update(gates=dict(counts), vectors=vectors, pacedSeconds=progress["active"],
                  elapsedSeconds=progress["end"]-progress["start"], sessions=progress["restarts"],
                  longestTransactionSeconds=progress["max_transaction_seconds"])
    print(json.dumps(result, sort_keys=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dir", type=Path, required=True)
    parser.add_argument("--seconds", type=int, default=36000)
    args = parser.parse_args()
    run(args.dir.resolve(), args.seconds)
