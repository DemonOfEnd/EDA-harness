#!/usr/bin/env python3
"""Run the requested trusted VLSI-Bench fixtures through a real MCP server."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import tempfile
from protocol_test import Client, ROOT
from tasks_test import wait


def run(work, suites):
    project = "benchmark"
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
            print(json.dumps(result, sort_keys=True), flush=True)
        assert c.call("project_state", project=project)["head"]["sequence"] == 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    parser.add_argument("suites", nargs="*", default=["PHYSICAL"])
    opt = parser.parse_args()
    if opt.workspace:
        run(opt.workspace.resolve(), opt.suites)
    else:
        with tempfile.TemporaryDirectory(dir=ROOT / ".work",prefix="benchmarks-") as directory:
            run(Path(directory), opt.suites)
