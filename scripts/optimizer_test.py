#!/usr/bin/env python3
"""Exercise checkpoint/resume, constraints, a real PVT sweep, cache reuse and independent revalidation."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import tempfile
import time

from protocol_test import Client, ROOT
from tasks_test import wait


def run(work):
    p = "sizing"
    with Client(work) as c:
        c.call("project_open", project=p)
        design = c.call("design_create", project=p, gate="INV", name="cell", idempotencyKey="base")
        rev = design["publication"]["revision"]
        base = dict(project=p, revision=rev, objective="DELAY")
        c.call("optimize", **base, idempotencyKey="cost", candidates=6, error="INVALID_INPUT")
        request = dict(**base, idempotencyKey="size", candidates=5, seed=10, maxGateArea=20)
        start = c.call("optimize", **request)
        task = start["id"]
        end = time.monotonic() + 180
        while time.monotonic() < end:
            saved = c.call("task_status", project=p, task=task)
            assert saved["state"] in ("RUNNING", "QUEUED"), saved
            if (saved.get("checkpoint") or {}).get("completed", 0) >= 1:
                break
            time.sleep(.2)
        else:
            raise TimeoutError("checkpoint")
    with Client(work) as c:
        outcome = wait(c, p, task, timeout=360)
        report = outcome["result"]
        assert outcome["attempt"] >= 2 and report["cacheHits"] >= 1
        assert report["trials"] == 5 and not report["published"] and report["feasible"], report
        data = json.loads(c.artifact(p, report["report"]))
        assert len(data["sensitivity"]) == 4 and len(data["pareto"]) > 0
        assert 0 <= data["selected"] < 5
        for index, trial in enumerate(data["trials"]):
            observation = trial["measurement"]
            proof = json.loads(c.artifact(p, observation["proof"]))
            assert proof["revision"] == observation["revision"]
            assert all(t["status"] == "PASS" for t in proof["checks"])
            assert (observation["metrics"]["gateAreaLambda2"] > 20) == ("maxGateArea" in trial["excludedBy"])
            if index in data["pareto"]:
                assert not trial["excludedBy"]
        assert c.call("optimize", **request)["id"] == task
        retry = c.call("optimize", **dict(request, idempotencyKey="repeat"))
        replay = wait(c, p, retry["id"])["result"]
        assert replay["report"] == report["report"] and replay["cacheHits"] == replay["trials"]
        variants = [dict(nWidth=2, pWidth=6), dict(nWidth=3, pWidth=7)]
        sweep = c.call("experiment_run", **base, idempotencyKey="sweep", points=variants, maxDelayPs=1)
        result = wait(c, p, sweep["id"])["result"]
        assert not result["feasible"] and not result["paretoIndices"] and result["cacheHits"] == 3
        assert c.call("project_state", project=p)["head"]["revision"] == rev
        assert c.call("memory_query", project=p, kind="OPTIMIZATION")
        print("PVT sweep, constraint rejection, restart and cache passed", flush=True)
        print(json.dumps(report, sort_keys=True), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    opt = parser.parse_args()
    if opt.workspace:
        run(opt.workspace.resolve())
    else:
        with tempfile.TemporaryDirectory(dir=ROOT / ".work", prefix="optimizer-") as directory:
            run(Path(directory))
