#!/usr/bin/env python3
"""Exercise all six evidence statuses with a real JELIB, Icarus and Yosys over STDIO."""
import argparse
from collections import Counter
import json
from pathlib import Path
import tempfile

from protocol_test import Client, ROOT
from verify_store import inspect_store, OUTCOMES


PROJECT = "statuses"
MANDATORY = {"reopen", "structure", "erc", "schematic-drc", "truth", "simulation", "equivalence"}


def run(work):
    tally = Counter()
    seen = set()

    def examine(client, proof_id, expected, revision=None):
        assert proof_id not in seen
        seen.add(proof_id)
        evidence = json.loads(client.artifact(PROJECT, proof_id))
        assert evidence["policy"]["required"] == sorted(MANDATORY)
        if revision is not None:
            assert evidence["revision"] == revision
        checks = {c["name"]: c for c in evidence["checks"]}
        actual = {name: checks[name]["status"] for name in MANDATORY}
        assert actual == expected, (actual, expected)
        tally.update(actual.values())
        for name, result in actual.items():
            item = checks[name]
            assert item["configuration"]["execution"]["processMillis"] > 0
            if result == "PASS":
                assert item["observation"] and any(f["blob"]["bytes"] for f in item["artifacts"])
            else:
                assert item["findings"] and item["findings"][0]["message"].strip()
        summary = client.call("evidence_read", project=PROJECT, hash=proof_id, format="summary")
        assert summary["accepted"] == (set(actual.values()) == {"PASS"})
        return checks

    with Client(work, ["--minimum-publish-mode", "STANDARD"]) as c:
        c.call("project_open", project=PROJECT)
        first = c.call("design_create", project=PROJECT, name="unit", gate="INV",
                       mode="STANDARD", idempotencyKey="good")
        pub = first["publication"]
        revision = pub["revision"]
        examine(c, pub["proof"], dict.fromkeys(MANDATORY, "PASS"), revision)
        native = c.call("design_export", project=PROJECT, artifact="design.jelib", file="source.jelib")
        (work / "imports/source.jelib").write_bytes((work / native["file"]).read_bytes())
        rejected = c.call("design_import", project=PROJECT, base=revision, gate="BUFFER",
                          file="source.jelib", sha256=native["artifact"]["blob"]["hash"], idempotencyKey="wrong",
                          mode="STANDARD", error="VERIFICATION_FAILED")
        defects = {"simulation", "equivalence", "truth"}
        examine(c, rejected["details"]["proof"], {k: "FAIL" if k in defects else "PASS" for k in MANDATORY})

    def assert_head(c):
        assert c.call("project_state", project=PROJECT)["head"] == dict(project=PROJECT, revision=revision, sequence=1)
        assert not list((work / "runs").iterdir())
        assert not any(c.call("engine_capabilities")["reserved"].values())

    def constrained(**changes):
        config = dict(cpus=1, memoryMiB=768, diskMiB=256, processes=4, taskSeconds=60, processSeconds=30)
        path = work / "limits.json"
        path.write_text(json.dumps({**config, **changes}))
        return ["--limits", str(path)]

    for reason in ("UNSUPPORTED", "TIMEOUT"):
        args = ["--electric", str(work / "absent.jar")] if reason == "UNSUPPORTED" else constrained(processMillis=1)
        with Client(work, args) as c:
            result = c.call("verify", project=PROJECT, revision=revision, mode="STANDARD")
            assert not result["accepted"]
            statuses = {k: reason if k == "reopen" else "NOT_RUN" for k in MANDATORY}
            checks = examine(c, result["proof"], statuses, revision)
            assert checks["reopen"]["findings"][0]["code"] == reason
            if reason == "TIMEOUT":
                assert checks["reopen"]["configuration"]["execution"]["processMillis"] == 1
            for name in MANDATORY - {"reopen"}:
                assert checks[name]["configuration"]["blockedBy"] == "reopen"
                assert checks[name]["findings"][0]["code"] == "NATIVE_INPUT"
            assert_head(c)
    with Client(work, constrained(processes=1)) as c:
        result = c.call("verify", project=PROJECT, revision=revision, mode="STANDARD")
        assert not result["accepted"]
        digital = {"simulation", "equivalence"}
        expected = {name: "ERROR" if name in digital else "PASS" for name in MANDATORY}
        checks = examine(c, result["proof"], expected, revision)
        for name in digital:
            assert checks[name]["findings"][0]["code"] == "RESOURCE_LIMIT"
        assert_head(c)
    with Client(work) as c:
        assert_head(c)
        assert c.call("project_state", project=PROJECT)["verification"]["proof"] == pub["proof"]
    audit = inspect_store(work, "STANDARD")
    assert set(tally) == OUTCOMES and set(audit["outcomes"]) == OUTCOMES
    assert audit["proofs"] == len(seen) == 5 and audit["accepted"] == audit["revisions"] == 1 and audit["rejected"] == 4
    print(json.dumps(dict(mandatory=tally, count=sum(tally.values()), audit=audit), sort_keys=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    opt = parser.parse_args()
    if opt.workspace:
        run(opt.workspace.resolve())
    else:
        with tempfile.TemporaryDirectory(dir=ROOT/".work", prefix="status-") as directory:
            run(Path(directory))
