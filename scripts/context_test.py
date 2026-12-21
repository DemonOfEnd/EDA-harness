#!/usr/bin/env python3
"""Measure canonical JSON data against actual unique text artifacts and check mandatory content."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import tempfile

from protocol_test import Client, ROOT


def context(c, p, budget=4096, **arguments):
    result = c.rpc("tools/call", {"name": "project_context", "arguments": {
        "project": p, "budgetBytes": budget, **arguments}})
    data = result["structuredContent"]
    assert not result.get("isError") and data["ok"], data
    text = result["content"][0]["text"].encode("utf-8")
    assert json.loads(text) == data
    assert text.startswith(b'{"data":') and text.endswith(b',"ok":true}')
    payload_bytes = len(text)-len(b'{"data":,"ok":true}')
    packet = data["data"]
    assert packet["contextBytes"] == payload_bytes <= budget
    return packet


def measure(c, p, **args):
    packet = context(c, p, **args)
    r = c.artifact(p, packet["revision"])
    e = c.artifact(p, packet["proof"])
    revision = json.loads(r)
    evidence = json.loads(e)
    assert packet["required"] == evidence["policy"]["required"]
    assert packet["rules"] == evidence["policy"]["rules"]
    assert packet["statuses"] == {check["name"]: check["status"] for check in evidence["checks"]}
    assert packet["findings"] == {check["name"]: check["findings"] for check in evidence["checks"] if check["findings"]}
    assert packet["accepted"] == all(packet["statuses"][name] == "PASS" for name in packet["required"])
    assert packet["technology"] == revision["technology"]
    files = revision["artifacts"] + [a for check in evidence["checks"] for a in check["artifacts"]]
    selected = {f["blob"]["hash"] for f in files if f["representation"] != "waveform" and
                (f["mediaType"].startswith("text/") or f["mediaType"] in {"application/json", "application/vnd.electric.jelib"})}
    for item in revision["artifacts"]:
        if item["representation"] in {"intent", "constraint", "technology"}:
            body = c.artifact(p, item["blob"]["hash"])
            assert packet["requirements"][item["name"]] == json.loads(body)
    raw = len(r) + len(e) + sum(len(c.artifact(p, h)) for h in selected)
    assert packet["rawTextBytes"] == raw
    print(json.dumps({"project": p, "accepted": packet["accepted"], "textBytes": raw,
                      "contextBytes": packet["contextBytes"], "savingPercent": round(100*(1-packet["contextBytes"]/raw), 2),
                      "proof": packet["proof"]}), flush=True)
    return packet


def run(work):
    with Client(work) as c:
        for gate in ("INV", "XOR2", "MUX2", "HALF_ADDER", "FULL_ADDER"):
            p = gate.lower()
            c.call("project_open", project=p)
            created = c.call("design_create", project=p, gate=gate, name=p, idempotencyKey="create")
            pub = created["publication"]
            summary = measure(c, p)
            assert summary["accepted"] and summary["published"] and summary["revision"] == pub["revision"]
            assert summary["requirements"]["intent.json"]["gate"] == gate
            assert summary["contextBytes"] * 2 <= summary["rawTextBytes"]
            narrow = c.call("project_context", project=p, budgetBytes=512, error="RESOURCE_LIMIT")
            assert narrow["details"]["requiredBytes"] > 512
            exact = context(c, p, narrow["details"]["requiredBytes"])
            assert exact["required"] == summary["required"]
            for kind in ("COMPONENT", "SUBCIRCUIT", "PATTERN", "DECISION", "CONSTRAINT"):
                notes = c.call("memory_query", project=p, kind=kind)
                assert notes and all(n["technologyManifest"] == summary["technology"]["manifest"] and
                                     n["provenance"] == pub["proof"] for n in notes)
            route = c.call("project_query", project=p, operation="path", relation="derivedFrom",
                           start="file/logic.json", destination="file/design.jelib")
            assert route["path"] == ["file/logic.json", "file/extracted.tsv", "file/design.jelib"]

        p = "inv"
        base = c.call("project_state", project=p)["head"]["revision"]
        nmos = next(node for node in c.call("design_inspect", project=p)["instances"] if node["type"] == "N")
        bad = c.call("design_patch", project=p, base=base, idempotencyKey="bad",
                     edits=[{"id": nmos["id"], "gate": "VDD"}], error="VERIFICATION_FAILED")
        proof = bad["details"]["proof"]
        failed = measure(c, p, proof=proof)
        assert not failed["published"] and not failed["accepted"] and failed["findings"]["truth"]
        assert c.call("project_state", project=p)["head"]["revision"] == base
        c.call("project_context", project=p, proof=proof, revision=base, error="CONFLICT")
        c.call("project_context", project="xor2", proof=proof, error="NOT_FOUND")
        c.call("project_context", project=p, proof=proof, focus="top", error="INVALID_INPUT")
        narrow = c.call("project_context", project=p, proof=proof, budgetBytes=512, error="RESOURCE_LIMIT")
        assert not narrow["details"]["accepted"] and narrow["details"]["statuses"]["truth"] == "FAIL"
        assert c.call("memory_query", project=p, kind="FAILURE", text="truth")[0]["trust"] == "REJECTED"
        second = c.call("design_patch", project=p, base=base, idempotencyKey="resize", nWidth=4)["publication"]
        focused = measure(c, p, budget=6144, since=base, focus="device/"+nmos["id"], depth=1)
        assert focused["revision"] == second["revision"] and focused["delta"]["since"] == base
        ids = c.call("project_query", project=p, operation="changes", since=base)
        assert not ids["truncated"] and ids["entities"] == focused["delta"]["changed"]
        width = "device/"+nmos["id"]+"/width"
        assert width in ids["entities"] and "logic.json" not in focused["delta"]["artifacts"]
        assert any(node["id"] == width and node["attributes"]["value"] == "4" for node in focused["subgraph"]["vertices"])
        sign = c.call("verify", project=p, revision=second["revision"], mode="SIGN_OFF")
        assert not sign["accepted"] and sign["checks"]["layout-drc"]["status"] == "NOT_RUN"
        failure = context(c, p, budget=8192, proof=sign["proof"])
        assert failure["published"] and not failure["accepted"] and failure["findings"]["layout-drc"]
        assert not failure["otherRejectedProofs"]
        saved = context(c, p, budget=8192)
        assert saved["otherRejectedProofs"][0]["proof"] == sign["proof"] and saved["accepted"]
        assert saved["otherRejectedProofs"][0]["findings"] == failure["findings"]
        small = c.call("project_context", project=p, budgetBytes=512, error="RESOURCE_LIMIT")["details"]
        assert small["accepted"] and small["otherRejectedProofs"] == [sign["proof"]]
        assert small["statuses"] == saved["statuses"] and small["revision"] == saved["revision"]
        listed = c.call("project_query", **small["review"])
        assert len(listed["entries"]) == 1 and listed["publicationProof"] == saved["proof"]
        rejected = listed["entries"][0]
        assert rejected["proof"] == sign["proof"] and rejected["statuses"] == failure["statuses"]
        assert not rejected["accepted"] and rejected["statuses"]["layout-drc"] == "NOT_RUN"
    with Client(work, ["--read-only"]) as c:
        assert saved == context(c, "inv", budget=8192)
        assert not context(c, "inv", proof=proof)["accepted"]
        print("Context checks passed across restart and read-only access", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    opt = parser.parse_args()
    if opt.workspace:
        run(opt.workspace.resolve())
    else:
        with tempfile.TemporaryDirectory(dir=ROOT / ".work", prefix="ctx-") as directory:
            run(Path(directory))
