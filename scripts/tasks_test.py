#!/usr/bin/env python3
"""Exercise durable decisions and DAG execution using real MCP clients and EDA tools."""
from pathlib import Path
import tempfile
import time
from protocol_test import Client, ROOT


def wait(client, project, task, expected="SUCCEEDED", timeout=240):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        status = client.call("task_status", project=project, task=task)
        if status["state"] == expected:
            return status
        assert status["state"] in {"RUNNING", "RETRY", "QUEUED"}, status
        time.sleep(0.25)
    raise TimeoutError(task)


def run(work):
    p = "orchestrator"
    first = dict(project=p, operation="design_create", idempotencyKey="first",
                 arguments={"name": "mux"}, chooseGate=["MUX2", "INV"])
    with Client(work) as c:
        c.call("project_open", project=p)
        assert not c.call("engine_capabilities")["samplingAdvertised"]
        c.call("task_submit", project=p, operation="verify", idempotencyKey="unbound",
               arguments={}, error="INVALID_INPUT")
        pending = c.call("task_submit", **first)
        task = pending["id"]
        assert pending["state"] == "WAITING" and pending["decision"]["options"] == first["chooseGate"]
        assert c.call("task_submit", **first) == pending
        c.call("task_submit", **dict(first, arguments={"name": "other"}), error="CONFLICT")
    with Client(work) as c:
        assert c.call("task_status", project=p, task=task) == pending
        c.call("task_resume", project=p, task=task, choice="NOR2", error="INVALID_INPUT")
        c.call("task_resume", project=p, task=task, choice="MUX2")
        done = wait(c, p, task)
        assert done["progress"] == 100 and done["resources"]["wallMs"] > 0
        assert done["result"]["verification"]["accepted"]
        metrics = done["resources"]
        assert metrics["workerCommands"] >= 6 and metrics["reservations"] >= metrics["workerCommands"]
        assert metrics["observedPeakProcessTree"] >= 1 and metrics["observedPeakWorkerBytes"] > 0
        assert metrics["capturedOutputBytes"] > 0 and metrics["reservedCoreMs"] >= metrics["workerWallMs"] - metrics["workerCommands"]
        print("Observed worker metrics", metrics, flush=True)
        revision = done["result"]["publication"]["revision"]
        assert c.call("design_inspect", project=p)["intent"]["gate"] == "MUX2"
        check = dict(project=p, operation="verify", idempotencyKey="proof",
                     arguments={"revision": revision}, dependencies=[task])
        verification = c.call("task_submit", **check)
        a = c.call("task_submit", **dict(first, idempotencyKey="later"))["id"]
        b = c.call("task_submit", **dict(check, idempotencyKey="blocked", dependencies=[a]))["id"]
        c.call("task_resume", project=p, task=a, addDependencies=[b], error="CONFLICT")
        c.call("task_resume", project=p, task=a, addDependencies=[verification["id"]])
        assert c.call("task_cancel", project=p, task=a)["state"] == "CANCELLED"
        assert wait(c, p, b, "BLOCKED")["diagnostic"]["code"] == "PRECONDITION"
        verified = wait(c, p, verification["id"])
        assert verified["result"]["accepted"] and verified["result"]["revision"] == revision
    with Client(work, ["--read-only"]) as c:
        assert not {"task_submit", "task_cancel", "task_resume"} & c.tools.keys()
        assert c.call("task_status", project=p, task=task) == done
        assert len(c.call("task_status", project=p)) == 4
    print("MCP decision recovery, idempotency, cancellation, cycle check and DAG verification passed")


if __name__ == "__main__":
    (ROOT / ".work").mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=ROOT / ".work", prefix="tasks-") as directory:
        run(Path(directory))
