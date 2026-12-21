#!/usr/bin/env python3
"""Verify custom CMOS synthesis, proof lineage, negative imports and an asynchronous comparator via MCP."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import tempfile

from protocol_test import Client, ROOT
from tasks_test import wait
from verify_store import inspect_store


def evidence(client, project, result, table, synthesized=True):
    pub = result["publication"]
    doc = json.loads(client.artifact(project, pub["revision"]))
    files = {f["name"]: f["blob"]["hash"] for f in doc["artifacts"]}
    proof = json.loads(client.artifact(project, pub["proof"]))
    checks = {ch["name"]: ch for ch in proof["checks"]}
    assert all(checks[ch]["status"] == "PASS" for ch in proof["policy"]["required"]), checks
    actual = json.loads(client.artifact(project, files["logic.json"]))
    reference = json.loads(client.artifact(project, files["rtl.json"]))
    encoded = json.dumps({"schema": 1, **table}, sort_keys=True, separators=(",", ":")).encode()
    contract = "TABLE/" + hashlib.sha256(encoded).hexdigest()
    root, = client.call("project_query", project=project, operation="list", revision=pub["revision"], kind="cell")
    assert root["id"] == "top" and root["attributes"]["function"] == contract
    assert checks["structure"]["configuration"]["gate"] == contract
    inputs = [format(i, f"0{len(table['inputs'])}b") for i in range(len(table["rows"]))]
    for rep in actual, reference:
        assert rep["inputs"] == table["inputs"] and rep["outputs"] == table["outputs"]
    assert [(b["input"], b["bits"]) for b in reference["branches"]] == list(enumerate(table["rows"]))
    assert all(not r["violations"] for r in actual["rows"])
    assert [(r["input"], r["output"]) for r in actual["rows"]] == list(zip(inputs, table["rows"]))
    log, = [f for f in checks["simulation"]["artifacts"] if f["name"] == "simulation.log"]
    lines = client.artifact(project, log["blob"]["hash"]).decode().splitlines()
    assert [line for line in lines if line.startswith("EH_ROW")] == [
        f"EH_ROW {i} {o}" for i, o in zip(inputs, table["rows"])]
    assert lines.count("EH_DONE") == 1
    assert ("mapping.json" in files) == synthesized
    if synthesized:
        mapping = json.loads(client.artifact(project, files["mapping.json"]))
        assert mapping["outputs"] == table["outputs"] and sorted(mapping["order"]) == sorted(table["inputs"])
        steps = mapping["steps"]
        transforms = {t["output"]: t for t in doc["transforms"]}
        root = "plan.tsv" if "plan.tsv" in files else "circuit.tsv"
        assert transforms["mapping.json"]["inputs"] == ["intent.json"]
        assert "mapping.json" in transforms[root]["inputs"]
        assert transforms[root]["operation"] == "complementary-cmos"
        for bits, expected in zip(inputs, table["rows"]):
            nets = dict(zip(table["inputs"], map(int, bits)))
            for gate in steps:
                kind, out = gate["function"], gate["output"]
                a = nets[gate["a"]]
                assert out not in nets and kind in {"INV", "NAND2", "NOR2"}
                if kind == "INV":
                    nets[out] = 1-a
                else:
                    b = nets[gate["b"]]
                    nets[out] = 1 - ((a & b) if kind == "NAND2" else (a | b))
            assert "".join(str(nets[y]) for y in table["outputs"]) == expected
        count = sum(2 if s["function"] == "INV" else 4 for s in steps)
        assert count == client.call("design_inspect", project=project)["devices"]
        print(project, mapping["topology"], "gates", len(steps), "MOS", count, "native", files["design.jelib"], flush=True)
    return files


def run(work):
    majority = dict(inputs=["LEFT", "CENTER", "RIGHT"], outputs=["VOTE"],
                    rows=[str(int(bin(x).count("1") >= 2)) for x in range(8)])
    project = "voter"
    with Client(work) as c:
        caps = c.call("engine_capabilities")
        assert caps["functionTable"]["rowOrder"] == "ascending-binary-msb-first"
        c.call("project_open", project=project)
        for i, (delta, error) in enumerate([
            (dict(inputs=["A", "A", "B"]), "INVALID_INPUT"),
            (dict(outputs=["EH_W0"]), "INVALID_INPUT"),
            (dict(inputs=["VDD", "C", "T"]), "INVALID_INPUT"),
            (dict(rows=["1", "0"]), "INVALID_INPUT"),
            (dict(rows=["0", "1"]*4), "INVALID_INPUT"),
            (dict(rows=["0"]*7+["z"]), "INVALID_INPUT"),
            (dict(rows=["0"]*8), "UNSUPPORTED"),
            (dict(schema=2), "INVALID_INPUT"),
            (dict(unknown="file"), "INVALID_INPUT")
        ]):
            c.call("design_create", project=project, name="vote", gate={**majority, **delta},
                   idempotencyKey=f"bad{i}", error=error)
        assert c.call("project_state", project=project)["head"]["sequence"] == 0
        args = dict(project=project, name="vote", gate=majority, idempotencyKey="majority")
        first = c.call("design_create", **args)
        assert c.call("design_create", **args) == first
        files = evidence(c, project, first, majority)
        native = c.artifact(project, files["design.jelib"])
        (work / "imports/source.jelib").write_bytes(native)
        mirror = "copy"
        c.call("project_open", project=mirror)
        reread = dict(project=mirror, file="source.jelib", sha256=files["design.jelib"])
        wrong = dict(majority, rows=[str(bin(x).count("1") % 2) for x in range(8)])
        rejected = c.call("design_import", **reread, gate=wrong, idempotencyKey="parity", error="VERIFICATION_FAILED")
        report = json.loads(c.artifact(mirror, rejected["details"]["proof"]))
        defects = {"truth", "simulation", "equivalence"}
        states = {ch["name"]: ch["status"] for ch in report["checks"]}
        mandatory = defects | {"erc", "reopen", "schematic-drc", "structure"}
        assert set(report["policy"]["required"]) == mandatory
        assert states == {k: "FAIL" if k in defects else "PASS" for k in mandatory | {"area"}}, states
        assert c.call("project_state", project=mirror)["head"]["sequence"] == 0
        imported = c.call("design_import", **reread, gate=majority, idempotencyKey="right")
        imported_files = evidence(c, mirror, imported, majority, synthesized=False)
        for name in ("design.jelib", "extracted.tsv", "logic.json", "rtl.json"):
            assert files[name] == imported_files[name]
        print("Wrong specification rejected by", sorted(defects), "and matching JELIB reopened", flush=True)
        changed = c.call("design_patch", project=project, base=first["publication"]["revision"],
                         idempotencyKey="nor", topology="NOR", mode="RESEARCH", layout=True)
        altered = evidence(c, project, changed, majority)
        assert files["mapping.json"] != altered["mapping.json"] and files["logic.json"] == altered["logic.json"]
        sign = c.call("verify", project=project, revision=changed["publication"]["revision"], mode="SIGN_OFF")
        assert sign["accepted"] and len(sign["required"]) == 16, sign
        print("Voter SIGN_OFF", sign["proof"], flush=True)
        project = "compare"
        compare = dict(inputs=["A1", "A0", "B1", "B0"], outputs=["GT", "EQ", "LT"],
                       rows=[f"{int(a>b)}{int(a==b)}{int(a<b)}" for a in range(4) for b in range(4)])
        c.call("project_open", project=project)
        task = c.call("task_submit", project=project, operation="design_create", idempotencyKey="compare",
                      arguments=dict(name="cmp", gate=compare, hierarchical=True, layout=True, mode="RESEARCH"))
        done = wait(c, project, task["id"])
        files = evidence(c, project, done["result"], compare)
        assert files["plan.tsv"] == files["hierarchy.tsv"]
        assert done["result"]["verification"]["checks"]["hierarchy"]["status"] == "PASS"
        check = c.call("task_submit", project=project, operation="verify", idempotencyKey="compare-signoff",
                       arguments=dict(revision=done["result"]["publication"]["revision"], mode="SIGN_OFF"))
        sign = wait(c, project, check["id"], timeout=360)["result"]
        assert sign["accepted"] and len(sign["required"]) == 17, sign
        proof = json.loads(c.artifact(project, sign["proof"]))
        timing, = [item for item in proof["checks"] if item["name"] == "timing"]
        assert timing["configuration"]["directedEdges"] == 64
        records, = [f for f in timing["artifacts"] if f["name"] == "transitions.json"]
        arcs = json.loads(c.artifact(project, records["blob"]["hash"]))
        assert len(arcs) == 240 and len({(a["input"], a["output"]) for a in arcs}) == 12
        assert timing["measurements"]["slack"]["value"] >= 0
        print("Comparator SIGN_OFF", sign["proof"], timing["measurements"], flush=True)
    with Client(work) as c:
        assert c.call("project_state", project=project)["head"]["revision"] == done["result"]["publication"]["revision"]
        assert c.call("design_create", **args) == first
    summary = inspect_store(work)
    assert summary["cmosTimingPaths"] == 15 and summary["cmosTransitions"] == 276
    assert summary["spiceRuns"] == 18 and summary["spiceRows"] > 740000
    print("Verified custom function store", summary, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    opt = parser.parse_args()
    if opt.workspace:
        run(opt.workspace.resolve())
    else:
        with tempfile.TemporaryDirectory(dir=ROOT/".work", prefix="tables-") as directory:
            run(Path(directory))
