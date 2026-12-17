#!/usr/bin/env python3
"""Compare the independent verifier and JVM maintenance CLI in a disposable local workspace."""
from __future__ import annotations

import contextlib
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile

from protocol_test import APP, Client, ROOT
from tasks_test import wait
from verify_store import inspect_store


def cli(work, operation, *extra, error=None):
    cmd = [str(APP), "maintain", operation, "--workspace", str(work), *extra]
    env = dict(os.environ, JAVA_OPTS=f"-Xmx384m -Duser.home={work.parent} -Djava.io.tmpdir={work.parent}")
    p = subprocess.run(cmd, capture_output=True, timeout=90, env=env, cwd=ROOT, text=True)
    if error is not None:
        assert p.returncode != 0 and not p.stdout and json.loads(p.stderr)["code"] == error, p
        return None
    assert p.returncode == 0, (p.returncode, p.stdout, p.stderr)
    return json.loads(p.stdout)


def rejected(work, reason, minimum="QUICK"):
    try:
        inspect_store(work, minimum)
    except ValueError as exc:
        assert reason in str(exc), exc
    else:
        raise AssertionError(f"accepted damage: {reason}")


def change(work, sql, *params):
    with contextlib.closing(sqlite3.connect(work / "harness.sqlite")) as db, db:
        assert db.execute(sql, params).rowcount > 0


def run(root):
    work = root / "state"
    cli(work, "integrity", error="NOT_FOUND")
    assert not work.exists()
    p = "package"
    args = dict(name="package", ambientK=300, limitK=325, nodes=[dict(id="die", powerW=2, sinkKPerW=8)], links=[])
    with Client(work, ["--minimum-publish-mode", "STANDARD"]) as c:
        c.call("project_open", project=p)
        assert c.call("engine_capabilities")["minimumPublishMode"] == "STANDARD"
        assert not any(name.startswith("maintain") for name in c.tools)
        c.call("thermal_create", project=p, idempotencyKey="weak", **args, mode="QUICK", error="POLICY")
        c.call("thermal_create", project=p, idempotencyKey="immutable", **args, mode="SIGN_OFF", error="POLICY")
        attempt = c.call("task_submit", project=p, operation="thermal_create", idempotencyKey="queued",
                         arguments=dict(args, mode="QUICK"))
        assert wait(c, p, attempt["id"], "FAILED")["diagnostic"]["code"] == "POLICY"
        base = c.call("thermal_create", project=p, idempotencyKey="original", **args)["publication"]
        c.call("revision_checkpoint", project=p, checkpoint="first", revision=base["revision"])
        failure = c.call("thermal_patch", project=p, base=base["revision"], powers=[dict(id="die", powerW=4)],
                         idempotencyKey="over", error="VERIFICATION_FAILED")
        detached = failure["details"]["proof"]
        second = c.call("thermal_patch", project=p, base=base["revision"], powers=[dict(id="die", powerW=1)],
                        idempotencyKey="cooler")["publication"]
        c.call("revision_restore", project=p, checkpoint="first", base=second["revision"], mode="QUICK",
               idempotencyKey="restoreweak", error="POLICY")
        last = c.call("revision_restore", project=p, checkpoint="first", base=second["revision"],
                      idempotencyKey="restore")["publication"]
        assert c.call("verify", project=p, mode="QUICK")["accepted"]
        assert c.call("project_state", project=p)["head"]["revision"] == last["revision"]
    independent = inspect_store(work, "STANDARD")
    assert independent["proofs"] == 5 and independent["accepted"] == 4 and independent["rejected"] == 1
    assert independent["revisions"] == 3 and independent["heads"][p] == last["revision"]
    rejected(work, "unapproved publication", "RESEARCH")
    result = cli(work, "integrity")
    assert result["auditTip"] == independent["auditTip"]
    for field in ("objects", "bytes", "proofs", "revisions", "events"):
        assert result["verified"][field] == independent[field], (field, result, independent)

    change(work, "UPDATE vertices SET label=? WHERE kind=? AND label<>?", "broken", "thermal-node", "broken")
    rejected(work, "graph differs")
    assert cli(work, "rebuild", "--project", p)["indexed"] == 3
    assert inspect_store(work)["heads"] == independent["heads"]

    extra = b"unpublished test record"
    h = hashlib.sha256(extra).hexdigest()
    loose = work / "objects" / h[:2] / h
    loose.parent.mkdir(exist_ok=True)
    loose.write_bytes(extra)
    preview = cli(work, "collect")
    assert preview["dryRun"] and preview["unreferenced"] >= 1 and loose.exists()
    actual = cli(work, "collect", "--apply")
    assert not actual["dryRun"] and actual["bytes"] == preview["bytes"] and not loose.exists()
    assert inspect_store(work)["objects"] == independent["objects"]

    change(work, "UPDATE proofs SET mode='QUICK' WHERE hash=?", detached)
    rejected(work, "policy mismatch")
    cli(work, "integrity", error="INTEGRITY")
    change(work, "UPDATE proofs SET mode='STANDARD' WHERE hash=?", detached)
    change(work, "UPDATE refs SET name='hidden' WHERE owner=? AND name='input/technology.json'", detached)
    rejected(work, "proof owner")
    cli(work, "integrity", error="INTEGRITY")
    change(work, "UPDATE refs SET name='input/technology.json' WHERE owner=? AND name='hidden'", detached)
    target = work / "objects" / detached[:2] / detached
    original = target.read_bytes()
    target.write_bytes(original[:-1] + b"!")
    rejected(work, "corrupt object")
    cli(work, "integrity", error="INTEGRITY")
    target.write_bytes(original)
    assert inspect_store(work)["heads"] == independent["heads"]
    assert cli(work, "integrity")["verified"]["proofs"] == 5
    print("Independent and JVM checks agree on five proofs. Policy, graph rebuild, GC preview, CAS and reference tests passed.")


if __name__ == "__main__":
    (ROOT / ".work").mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=ROOT / ".work", prefix="store-") as directory:
        run(Path(directory))
