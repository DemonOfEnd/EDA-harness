#!/usr/bin/env python3
"""Paced, single-client, resumable MCP endurance workload in an isolated workspace."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import sqlite3
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
from protocol_test import APP, Client  # noqa: E402


def persist(path, value):
    temp = path.with_suffix(".tmp")
    with temp.open("w") as f:
        json.dump(value, f, sort_keys=True)
        f.flush()
        os.fsync(f.fileno())
    os.replace(temp, path)


def verify_disk(work, expected):
    with sqlite3.connect((work / "harness.sqlite").as_uri() + "?mode=ro", uri=True) as db:
        assert db.execute("pragma quick_check").fetchone()[0] == "ok"
        assert not db.execute("pragma foreign_key_check").fetchall()
        db_head = db.execute("select seq,head from projects where id='soak'").fetchone()
        assert tuple(expected) == db_head, (db_head, expected)
        count = 0
        for digest, size in db.execute("select hash,bytes from objects"):
            path = work / "objects" / digest[:2] / digest
            assert path.stat().st_size == size and hashlib.sha256(path.read_bytes()).hexdigest() == digest
            count += 1
        return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seconds", type=int, default=36000)
    parser.add_argument("--interval", type=int, default=45)
    parser.add_argument("--dir", type=Path, required=True)
    parser.add_argument("--executable", type=Path, default=APP)
    parser.add_argument("--reserve-gib", type=int, default=4)
    args = parser.parse_args()
    base = args.dir.resolve()
    if not base.is_relative_to(ROOT / ".work") or args.interval < 2 or args.seconds < 1:
        parser.error("Use a new private directory under .work and positive budgets")
    base.mkdir(exist_ok=True, parents=True)
    status = base / "progress.json"
    work = base / "state"
    progress = json.loads(status.read_text()) if status.exists() else {
        "start": time.time(), "active": 0.0, "n": 0, "head": None, "restarts": 0, "vectors": 0,
        "max_transaction_seconds": 0.0, "paused_seconds": 0.0, "state": "running",
    }
    limits = base / "limits.json"
    persist(limits, dict(cpus=1, memoryMiB=768, diskMiB=1024, processes=6, taskSeconds=240, processSeconds=90))
    cases = [("INV", 2), ("NAND2", 4), ("NOR2", 4), ("XOR2", 4), ("MUX2", 8), ("HALF_ADDER", 4)]
    options = ["--limits", str(limits)]
    try:
        while progress["active"] < args.seconds:
            with Client(work, options, args.executable.resolve()) as c:
                c.call("project_open", project="soak")
                progress["restarts"] += 1
                for _ in range(20):
                    if progress["active"] >= args.seconds:
                        break
                    start = time.monotonic()
                    if shutil.disk_usage(work).free < args.reserve_gib * (1 << 30):
                        raise RuntimeError("disk reserve exhausted")
                    n = progress["n"]
                    gate, rows = cases[n % len(cases)]
                    request = dict(project="soak", idempotencyKey=f"iteration{n}", name="cell", gate=gate,
                                   nWidth=3 + (n % 3), pWidth=6 + (n % 5), mode="STANDARD")
                    if progress["head"]:
                        request["base"] = progress["head"]
                    result = c.call("design_create", **request)
                    pub = result["publication"]
                    assert result["verification"]["accepted"] and pub["sequence"] == n + 1
                    assert c.call("design_create", **request) == result
                    proof = json.loads(c.artifact("soak", pub["proof"]))
                    assert proof["revision"] == pub["revision"]
                    assert {ch["name"]: ch["status"] for ch in proof["checks"]}["simulation"] == "PASS"
                    assert len(c.call("project_query", project="soak", operation="list", limit=3)) == 3
                    elapsed = time.monotonic() - start
                    progress.update(n=n + 1, head=pub["revision"], vectors=progress["vectors"] + rows,
                                    max_transaction_seconds=max(progress["max_transaction_seconds"], elapsed))
                    progress["active"] += min(elapsed, 240.0)
                    progress["paused_seconds"] += max(0, elapsed - 240)
                    persist(status, progress)
                    delay = min(args.seconds - progress["active"], max(0.0, args.interval - elapsed))
                    if delay > 0:
                        before = time.monotonic()
                        time.sleep(delay)
                        spent = time.monotonic() - before
                        progress["active"] += min(spent, delay)
                        progress["paused_seconds"] += max(0, spent - delay)
                    progress["last"] = time.time()
                    persist(status, progress)
            progress["verified_objects"] = verify_disk(work, (progress["n"], progress["head"]))
            print(json.dumps(progress), flush=True)
        with Client(work, options, args.executable.resolve()) as c:
            assert c.call("project_state", project="soak")["head"]["revision"] == progress["head"]
        progress.update(state="passed", end=time.time())
        persist(status, progress)
        print(json.dumps(progress), flush=True)
    except BaseException as ex:
        progress.update(state="failed", failure=str(ex)[:4096], end=time.time())
        persist(status, progress)
        raise


if __name__ == "__main__":
    main()
