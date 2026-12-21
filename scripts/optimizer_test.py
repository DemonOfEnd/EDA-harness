#!/usr/bin/env python3
"""Exercise checkpoint/resume, constraints, a real PVT sweep, cache reuse and independent revalidation."""
from __future__ import annotations

import argparse
import contextlib
import copy
import json
import sqlite3
from pathlib import Path
import tempfile
import time

from protocol_test import Client, ROOT
from tasks_test import wait
from verify_store import Inspector, inspect_store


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
        for objective in ("POWER", "AREA", "BALANCED"):
            sweep = c.call("experiment_run", project=p, revision=rev, points=variants, objective=objective,
                           idempotencyKey="compare-" + objective, maxPowerUw=14, maxGateArea=19)
            reranked = wait(c, p, sweep["id"])["result"]
            assert reranked["cacheHits"] == reranked["trials"] == 3 and reranked["feasible"], reranked
        early = c.call("optimize", **dict(request, idempotencyKey="early", patience=1))
        stopped = wait(c, p, early["id"])["result"]
        assert stopped["stop"] == "early-stop" and stopped["cacheHits"] == stopped["trials"] < 5
        assert c.call("project_state", project=p)["head"]["revision"] == rev
        assert c.call("memory_query", project=p, kind="OPTIMIZATION")
        print("PVT sweep, constraint rejection, restart and cache passed", flush=True)
        print(json.dumps(report, sort_keys=True), flush=True)

        # A much smaller long-channel inverter passes the digital checks but cannot settle at two corners.
        defect = "reject_smaller"
        c.call("project_open", project=defect)
        original = c.call("design_create", project=defect, name="long", gate="INV",
                          length=30, idempotencyKey="base")["publication"]["revision"]
        params = dict(project=defect, revision=original, objective="AREA",
                      points=[dict(nWidth=1, pWidth=1), dict(nWidth=4, pWidth=8)])
        job = c.call("experiment_run", **params, idempotencyKey="measure")
        measured = wait(c, defect, job["id"])["result"]
        trials = json.loads(c.artifact(defect, measured["report"]))
        assert trials["pareto"] == [0,2] and trials["selected"] == 0
        invalid = trials["trials"][1]
        assert invalid["excludedBy"] == ["verification"] and invalid.get("score") is None
        assert invalid["measurement"].get("metrics") is None and not invalid["improvementPercent"]
        proof = json.loads(c.artifact(defect, invalid["measurement"]["proof"]))
        checks = {x["name"]: x for x in proof["checks"]}
        assert checks["area"]["measurements"]["gateArea"]["value"] == 60
        assert all(item["status"] == ("FAIL" if name in ("pvt","transient") else "PASS")
                   for name, item in checks.items())
        assert {k.split(".")[0] for k in checks["pvt"]["measurements"]} == {"fast"}
        repeated = c.call("experiment_run", **params, idempotencyKey="repeat")
        reuse = wait(c, defect, repeated["id"])["result"]
        assert reuse["cacheHits"] == 3 and measured["report"] == reuse["report"]
        assert c.call("project_state", project=defect)["head"]["revision"] == original
        print("Rejected the smaller analog failure before and after cache reuse", flush=True)


def verify(work, existing=False):
    before = inspect_store(work)
    totals = (before["measurements"], before["experimentReports"], before["experimentTrials"])
    assert totals == (8,7,22) or (existing and totals in {(5,2,8), (5,6,19)}), before
    with contextlib.closing(sqlite3.connect((work / "harness.sqlite").as_uri()+"?mode=ro", uri=True)) as db:
        inspector = Inspector(work, db)
        reports = [inspector.read(k) for k, in db.execute("SELECT hash FROM refs WHERE name='experiment' AND project='sizing'")]
        main, = [r for r in reports if not r["plan"]["sweep"] and r["stop"] == "budget"]
        sweep, = [r for r in reports if r["plan"]["sweep"] and not r["pareto"]]
        mutated = 0

        def reject(source, keys, replacement, project="sizing"):
            nonlocal mutated
            altered = copy.deepcopy(source)
            target = altered
            for key in keys[:-1]:
                target = target[key]
            target[keys[-1]] = replacement
            assert altered != source, keys
            try:
                inspector.review_experiment(project, altered)
            except ValueError:
                mutated += 1
            else:
                raise AssertionError(f"Undetected experiment change at {keys}")

        inspector.review_experiment("sizing", main)
        reject(main, ["selected"], next(i for i in range(5) if i not in main["pareto"]))
        reject(main, ["pareto"], [])
        reject(main, ["sensitivity"], {})
        reject(main, ["stop"], "early-stop")
        reject(main, ["environment", "measurement"], "unverified")
        reject(main, ["plan", "objective"], "POWER")
        reject(main, ["plan", "bounds", "maxGateArea"], 1)
        reject(main, ["plan", "budget"], 4)
        reject(main, ["plan", "baseline"], main["trials"][1]["measurement"]["revision"])
        reject(main, ["trials", 1, "improvementPercent", "delay"], 100)
        reject(main, ["trials", 1, "excludedBy"], ["verification"])
        reject(main, ["trials", 1, "score"], 0)
        reject(main, ["trials", 1, "measurement", "proof"], main["trials"][0]["measurement"]["proof"])
        reject(main, ["trials", 1, "measurement", "intent", "nWidth"], 30)
        for key in ("delayPs", "powerUw", "gateAreaLambda2"):
            reject(main, ["trials", 2, "measurement", "metrics", key], 1)
        reject(main, ["trials"], [main["trials"][0], *reversed(main["trials"][1:])])
        reject(sweep, ["plan", "sweep"], list(reversed(sweep["plan"]["sweep"])))
        reject(sweep, ["selected"], 0)
        assert mutated == 20
        if before["experimentReports"] == 7:
            key, = db.execute("SELECT hash FROM refs WHERE name='experiment' AND project='reject_smaller'").fetchone()
            failure = inspector.read(key)
            reject(failure, ["trials",1,"excludedBy"], [], "reject_smaller")
            reject(failure, ["trials",1,"score"], 0, "reject_smaller")
            reject(failure, ["selected"], 1, "reject_smaller")
            assert mutated == 23
    assert inspect_store(work) == before
    print("Independently replayed", before["experimentReports"], "reports and rejected", mutated, "alterations", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    parser.add_argument("--verify-existing", action="store_true")
    opt = parser.parse_args()
    if opt.workspace:
        if not opt.verify_existing:
            run(opt.workspace.resolve())
        verify(opt.workspace.resolve(), opt.verify_existing)
    else:
        if opt.verify_existing:
            parser.error("--verify-existing requires a workspace")
        with tempfile.TemporaryDirectory(dir=ROOT / ".work", prefix="optimizer-") as directory:
            run(Path(directory))
            verify(Path(directory))
