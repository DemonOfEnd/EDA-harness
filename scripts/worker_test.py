#!/usr/bin/env python3
"""Drop an MCP controller, deliver in another process, then challenge the independent verifier."""
from __future__ import annotations

import hashlib
import hmac
import json
import math
import os
from pathlib import Path
import subprocess
import tempfile
import time

from exchange_init import create
from protocol_test import APP, Client, ROOT
from tasks_test import wait
from verify_store import inspect_store


def wire(value):
    return json.dumps(value, separators=(",", ":"), sort_keys=True)


def until(test, seconds=30):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        value = test()
        if value:
            return value
        time.sleep(0.05)
    raise TimeoutError("expected exchange state not observed")


def pending(client, task, directory):
    def poll():
        status = client.call("task_status", task=task, project="net")
        assert status["state"] in {"RUNNING", "QUEUED"}, status
        request = (status.get("checkpoint") or {}).get("request")
        if request and (directory / f"{request}.request").is_file():
            return request
    return until(poll)


def publish(directory, key, request, corrupt):
    # This fixture is deliberately wrong even when authenticated. It must not be published.
    output = wire(dict(schema=1, temperatureK=dict(die=301)))
    delivery = wire(dict(request=request, schema=1, digest=hashlib.sha256(output.encode()).hexdigest(),
                         content=output)).encode()
    file = directory / f"{request}.result"
    message = f"EH-EXCHANGE/1\n{file.name}\n".encode() + delivery
    tag = hmac.new(key.read_bytes(), message, hashlib.sha256).hexdigest()
    temp = directory / "fixture.tmp"
    temp.write_bytes((b"0" * 64 if corrupt else tag.encode()) + b"\n" + delivery)
    os.link(temp, file)
    temp.unlink()


def run(root):
    directory, key = create(root / "bridge")
    args = ["--exchange", str(directory), "--exchange-key", str(key)]
    state = root / "state"
    project = "net"
    params = dict(name="package", ambientK=300, limitK=350, nodes=[dict(id="die", powerW=2, sinkKPerW=5)],
                  links=[], delegate=True, mode="QUICK")
    first = dict(project=project, operation="thermal_create", arguments=params, idempotencyKey="remote")
    with Client(state) as c:
        c.call("project_open", project=project)
        assert not c.call("engine_capabilities")["thermalWorkerEnabled"]
        c.call("thermal_create", project=project, idempotencyKey="blocked", **params, error="POLICY")
        rejected = c.call("task_submit", **dict(first, idempotencyKey="offline"))
        assert wait(c, project, rejected["id"], "FAILED")["diagnostic"]["code"] == "POLICY"
        assert not list(directory.iterdir())

    c = Client(state, args)
    try:
        assert c.call("engine_capabilities")["thermalWorkerEnabled"]
        c.call("thermal_create", project=project, idempotencyKey="direct", **params, error="POLICY")
        task = c.call("task_submit", **first)["id"]
        request = pending(c, task, directory)
        assert c.call("task_submit", **first)["id"] == task
        assert len(list(directory.glob("*.request"))) == 1
        c.p.kill()
        assert c.p.wait(timeout=10) != 0
    finally:
        c.__exit__(RuntimeError, None, None)

    def serve():
        env = dict(os.environ, JAVA_OPTS=f"-Xmx256m -Djava.io.tmpdir={root} -Duser.home={root}")
        worker = subprocess.run([str(APP), "thermal-worker", *args, "--once"], check=True,
                                capture_output=True, timeout=60, cwd=ROOT, env=env)
        assert not worker.stdout

    serve()
    assert (directory / f"{request}.result").is_file()
    with Client(state, args) as c:
        done = wait(c, project, task)
        assert done["attempt"] == 2, done
        checks = done["result"]["verification"]["checks"]
        assert checks["reference-solve"]["status"] == checks["worker-delivery"]["status"] == "PASS"
        pub = done["result"]["publication"]
        base = pub["revision"]
        assert pub["sequence"] == 1 and c.call("task_submit", **first) == done
        inspected = c.call("design_inspect", project=project)
        assert math.isclose(inspected["temperatureK"]["die"], 310)
        artifacts = {a["name"]: a["blob"]["hash"] for a in inspected["artifacts"]}
        receipt = json.loads(c.artifact(project, artifacts["worker.json"]))
        assert receipt["request"] == request and receipt["output"] == artifacts["temperatures.json"]
        assert len(list(directory.glob("*.request"))) == 1

        def patch(label, power):
            args_patch = dict(base=base, powers=[dict(id="die", powerW=power)], delegate=True, mode="QUICK")
            tid = c.call("task_submit", project=project, operation="thermal_patch", arguments=args_patch,
                         idempotencyKey=label)["id"]
            return tid, pending(c, tid, directory)

        cancel_task, cancel_id = patch("abort", 3)
        assert c.call("task_cancel", task=cancel_task, project=project)["state"] == "CANCELLED"
        until((directory / f"{cancel_id}.cancel").is_file)
        for label, power, corrupt, code in (("badMac", 4, True, "INTEGRITY"),
                                             ("badValue", 5, False, "VERIFICATION_FAILED")):
            tid, rid = patch(label, power)
            publish(directory, key, rid, corrupt)
            err = wait(c, project, tid, "FAILED")["diagnostic"]
            assert err["code"] == code, err
            if not corrupt:
                proof = json.loads(c.artifact(project, err["details"]["proof"]))
                outcomes = {v["name"]: v["status"] for v in proof["checks"]}
                assert outcomes["worker-delivery"] == "PASS"
                assert outcomes["reference-solve"] == outcomes["power-balance"] == "FAIL", outcomes
            assert c.call("project_state", project=project)["head"]["revision"] == base
        tid, rid = patch("cooler", 1)
        serve()
        assert wait(c, project, tid)["result"]["publication"]["sequence"] == 2
        assert (directory / f"{rid}.result").is_file()
        assert not (directory / f"{cancel_id}.result").exists()
        assert math.isclose(c.call("design_inspect", project=project)["temperatureK"]["die"], 305)
    stats = inspect_store(state)
    assert stats["thermalWorkerReceipts"] == stats["thermalReferences"] == 3, stats
    assert stats["rejected"] == 1 and stats["accepted"] == 2, stats
    print("Two processes, crash recovery, idempotency, cancellation, tamper checks and three receipts verified. 310 K to 305 K.")


if __name__ == "__main__":
    (ROOT / ".work").mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=ROOT / ".work", prefix="worker-") as directory:
        run(Path(directory))
