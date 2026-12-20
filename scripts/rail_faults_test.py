#!/usr/bin/env python3
"""Inject one gate fault via MCP, verify native terminals, both MOS networks and the unchanged project head."""
from __future__ import annotations

import argparse
from collections import Counter
import json
from pathlib import Path
import tempfile

from protocol_test import Client, ROOT
from verify_store import inspect_store


def run(work):
    results = Counter()
    with Client(work, ["--minimum-publish-mode", "STANDARD"]) as c:
        for gate in ("INV", "BUFFER", "NAND2", "NOR2"):
            project = gate.lower()
            c.call("project_open", project=project)
            ok = c.call("design_create", project=project, name="unit", gate=gate, idempotencyKey="good")
            base = ok["publication"]["revision"]
            assert ok["verification"]["accepted"] and ok["verification"]["checks"]["equivalence"]["status"] == "PASS"
            spec = c.call("design_inspect", project=project)
            terminals = sorted(spec["instances"], key=lambda m: m["id"])
            pins = {k for k, kind in spec["ports"].items() if kind == "IN"}
            assert pins == ({"A"} if gate in ("INV", "BUFFER") else {"A", "B"})
            for device in terminals:
                # The first stage of a buffer drives an internal gate. Its value must be independently checked.
                if device["gate"] not in pins:
                    continue
                for stuck in sorted((pins | {"GND", "VDD"}) - {device["gate"]}):
                    ident = device["id"]
                    change = dict(project=project, base=base, edits=[dict(id=ident, gate=stuck)],
                                  idempotencyKey=f"fault-{ident}-{stuck}")
                    error = c.call("design_patch", **change, error="VERIFICATION_FAILED")
                    proof_id = error["details"]["proof"]
                    proof = json.loads(c.artifact(project, proof_id))
                    assert proof["revision"] != base
                    # A second Electric process must report all requested terminals before scoring the failure.
                    tsv = c.artifact(project, proof["inputs"]["extracted.tsv"]).decode()
                    native = {r[1]: r[3] for r in (line.split("\t") for line in tsv.splitlines()) if r[0] == "mos"}
                    assert native == {m["id"]: stuck if m["id"] == ident else m["gate"] for m in terminals}
                    checks = {ch["name"]: ch for ch in proof["checks"]}
                    states = {name: check["status"] for name,check in checks.items()}
                    description = (gate, ident, device["gate"], stuck, states)
                    assert states["reopen"] == states["structure"] == "PASS", description
                    for name in ("truth", "erc", "simulation", "equivalence"):
                        assert states[name] == "FAIL", description
                    sat = checks["equivalence"]
                    assert sat["configuration"]["model"] == "static-cmos-rails-v2"
                    witness, = [f for f in sat["artifacts"] if f["name"] == "witness.json"]
                    signals = json.loads(c.artifact(project, witness["blob"]["hash"]))["signal"]
                    assert len(signals) == 4, description
                    bits = {s["name"]: s["data"][0] if s["wave"] == "=4" else s["wave"][0] for s in signals}
                    assert bits["drive_fault"] == bits["mismatch"] == "1", description
                    assert len(bits["i"]) == len(pins) and set(bits["i"]) <= {"0","1"}
                    assert bits["logic_fault"] == ("1" if device["type"] == "P" else "0"), description
                    assert f'i={bits["i"]} ' in sat["observation"]
                    # At the reported input, the independent conduction analysis must also see a conflict or float.
                    logic = json.loads(c.artifact(project, proof["inputs"]["logic.json"]))
                    row = logic["rows"][int(bits["i"], 2)]
                    assert row["input"] == bits["i"] and row["violations"], (description, row)
                    assert c.call("project_state", project=project)["head"]["revision"] == base
                    assert c.call("design_patch", **change, error="VERIFICATION_FAILED")["details"]["proof"] == proof_id
                    results[device["type"]] += 1
            print(gate, "rejected", dict(results), flush=True)
    stats = inspect_store(work, "STANDARD")
    assert results == {"N": 16, "P": 16}, results
    assert (stats["proofs"],stats["accepted"],stats["rejected"],stats["revisions"]) == (36,4,32,4), stats
    print(json.dumps({"faults": results, "audit": stats}, sort_keys=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    opt = parser.parse_args()
    if opt.workspace:
        run(opt.workspace.resolve())
    else:
        with tempfile.TemporaryDirectory(dir=ROOT/".work",prefix="rail-faults-") as directory:
            run(Path(directory))
