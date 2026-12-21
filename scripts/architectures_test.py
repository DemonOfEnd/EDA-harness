#!/usr/bin/env python3
"""Measure equivalent designs, check every detached native input, then publish an explicit edit."""
from __future__ import annotations

import argparse
import json
import math
from pathlib import Path
import tempfile

from protocol_test import Client, ROOT
from tasks_test import wait
from verify_store import inspect_store


def run(work):
    with Client(work) as c:
        for gate, hierarchical in (("XOR2", False), ("FULL_ADDER", True)):
            project = gate.lower()
            c.call("project_open", project=project)
            first = c.call("design_create", project=project, name="unit", gate=gate,
                           hierarchical=hierarchical, idempotencyKey="base")
            base = first["publication"]["revision"]
            args = dict(project=project, revision=base, objective="DELAY")
            job = c.call("optimize", **args, candidates=3, seed=76, alternatives=True, idempotencyKey="alternatives")
            item = wait(c, project, job["id"], timeout=360)
            result = item["result"]
            report = json.loads(c.artifact(project, result["report"]))
            assert result["trials"] == 3 and result["feasible"] and not result["published"]
            assert report["plan"]["baseline"] == base
            digests, metrics = set(), []
            for index, topology in enumerate(("STATIC", "NAND", "NOR")):
                trial = report["trials"][index]
                measure = trial["measurement"]
                intent = measure["intent"]
                assert intent["gate"] == gate and intent["topology"] == topology
                assert intent["hierarchical"] == hierarchical
                assert (intent["nWidth"], intent["pWidth"], intent["length"]) == (3, 6, 2)
                proof = json.loads(c.artifact(project, measure["proof"]))
                assert proof["revision"] == measure["revision"] and proof["policy"]["mode"] == "RESEARCH"
                assert not trial["excludedBy"] and all(v["status"] == "PASS" for v in proof["checks"])
                checks = {v["name"]: v for v in proof["checks"]}
                assert {"erc", "truth", "reopen", "schematic-drc", "simulation", "equivalence",
                        "area", "transient", "pvt"} <= checks.keys()
                assert ("hierarchy" in proof["policy"]["required"]) == hierarchical
                if hierarchical:
                    assert proof["inputs"]["plan.tsv"] == proof["inputs"]["hierarchy.tsv"]
                native = proof["inputs"]["design.jelib"]
                jelib = c.artifact(project, native).splitlines()
                assert b"Hdesign|9.08" in jelib and any(row.startswith(b"Cunit;1{sch}|") for row in jelib)
                digests.add(native)
                values = measure["metrics"]
                pvt = checks["pvt"]["measurements"]
                assert values["delayPs"] == pvt["delay"]["value"] > 0
                assert values["powerUw"] == pvt["averagePower"]["value"] > 0
                assert values["gateAreaLambda2"] == checks["area"]["measurements"]["gateArea"]["value"] > 0
                metrics.append(values)
                print(gate, topology, len(checks), "PASS", json.dumps(values, sort_keys=True), flush=True)
            assert len(digests) == 3
            assert report["selected"] in report["pareto"]
            assert metrics[report["selected"]]["delayPs"] == min(v["delayPs"] for v in metrics)
            assert c.call("project_state", project=project)["head"]["revision"] == base
            points = [dict(nWidth=3, pWidth=6, topology=t) for t in ("NAND", "NOR")]
            sweep = c.call("experiment_run", **args, points=points, idempotencyKey="sweep")
            replay = wait(c, project, sweep["id"])["result"]
            assert replay["cacheHits"] == replay["trials"] == 3
            # Explicitly exercise a non-baseline architecture regardless of the optimizer's choice.
            chosen = 1 if metrics[1]["delayPs"] <= metrics[2]["delayPs"] else 2
            new_topology = points[chosen-1]["topology"]
            edit = c.call("design_patch", project=project, base=base, idempotencyKey="publish", mode="RESEARCH",
                          topology=new_topology)
            assert edit["publication"]["sequence"] == 2 and edit["verification"]["accepted"]
            observation = edit["verification"]["checks"]["pvt"]["measurements"]["delay"]["value"]
            assert math.isclose(observation, metrics[chosen]["delayPs"], rel_tol=1e-5)
            inspected = c.call("design_inspect", project=project)
            assert inspected["intent"]["hierarchical"] == hierarchical and inspected["intent"]["topology"] == new_topology
            print(gate, "report", result["report"], "Pareto", report["pareto"], "edited", new_topology, flush=True)
    stats = inspect_store(work)
    assert stats["experimentReports"] == 4 and stats["experimentTrials"] == 12 and stats["measurements"] == 6, stats


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    opt = parser.parse_args()
    if opt.workspace:
        run(opt.workspace.resolve())
    else:
        with tempfile.TemporaryDirectory(dir=ROOT / ".work", prefix="architectures-") as directory:
            run(Path(directory))
