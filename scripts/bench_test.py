#!/usr/bin/env python3
"""Run the requested trusted VLSI-Bench fixtures through a real MCP server."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import tempfile
from protocol_test import Client, ROOT
from tasks_test import wait
from verify_store import inspect_store


def run(work, suites):
    project = "benchmark"
    traces = {}
    with Client(work) as c:
        c.call("project_open", project=project)
        c.call("benchmark_run", project=project, suite="untrusted", idempotencyKey="invalid", error="INVALID_INPUT")
        for suite in suites:
            task = c.call("benchmark_run", project=project, suite=suite, idempotencyKey=f"run-{suite}")
            result = wait(c, project, task["id"], timeout=360)["result"]
            assert result["suite"] == suite and result["accepted"]
            proof = json.loads(c.artifact(project, result["proof"]))
            assert proof["revision"] == result["revision"] and proof["policy"]["required"] == result["required"]
            assert all(check["status"] == "PASS" for check in proof["checks"])
            if suite == "PHYSICAL":
                route = next(ch for ch in proof["checks"] if ch["name"] == "routing")
                artifacts = {a["name"]: a["blob"] for a in route["artifacts"]}
                assert artifacts["violations.rpt"]["bytes"] == 0
                body = c.artifact(project, artifacts["routed.def"]["hash"]).decode()
                assert body.count("+ ROUTED metal") == 5
            elif suite in {f"T{i}" for i in range(1,8)}:
                counts = [4, 787, 643, 46, 778, 615, 473]
                rows = counts[int(suite[1:])-1]
                traces[suite] = 2*rows
                checks = {check["name"]: check for check in proof["checks"]}
                assert set(checks) == {"rtl-sim", "mapped-sim", "synthesis"}
                expected = c.artifact(project, proof["inputs"][suite.lower()+".out"]).decode().splitlines()
                assert len(expected) == rows
                gates = {a["name"]: a["blob"] for a in checks["synthesis"]["artifacts"]}
                assert checks["mapped-sim"]["configuration"]["sources"] == {"gates.v": gates["gates.v"]["hash"]}
                assert checks["synthesis"]["measurements"]["genericCells"]["value"] > 0
                for name in ("rtl-sim", "mapped-sim"):
                    value = checks[name]
                    assert value["measurements"]["samples"]["value"] == rows
                    artifacts = {a["name"]: a["blob"] for a in value["artifacts"]}
                    assert artifacts["trace.vcd"]["bytes"] > 100
                    log = c.artifact(project, artifacts["simulation.log"]["hash"]).decode().splitlines()
                    assert [line for line in log if line.startswith("EH_")] == [
                        f"EH_SAMPLE {i} {y}" for i, y in enumerate(expected)
                    ] + [f"EH_COMPLETE {rows}"]
            print(json.dumps(result, sort_keys=True), flush=True)
        assert c.call("project_state", project=project)["head"]["sequence"] == 0
    data = inspect_store(work, "STANDARD")
    if "PHYSICAL" in suites:
        assert data["routedSignalNets"] >= 5 and data["timingPaths"] >= 2
    if traces:
        assert data["rtlVectors"] >= sum(traces.values()) and data["rtlNetlists"] >= len(traces)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    parser.add_argument("suites", nargs="*", default=["T1","T2","T3","T4","T5","T6","T7","PHYSICAL"])
    opt = parser.parse_args()
    if opt.workspace:
        run(opt.workspace.resolve(), opt.suites)
    else:
        with tempfile.TemporaryDirectory(dir=ROOT / ".work",prefix="benchmarks-") as directory:
            run(Path(directory), opt.suites)
