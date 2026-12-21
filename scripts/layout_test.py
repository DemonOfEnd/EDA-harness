#!/usr/bin/env python3
"""Round trip a native physical revision and its GDSII attachment using only MCP."""
from __future__ import annotations

import argparse
import hashlib
from pathlib import Path
import tempfile

from protocol_test import Client, ROOT
from tasks_test import wait
from verify_store import inspect_store


def run(work):
    with Client(work) as c:
        p = "mocmos"
        c.call("project_open", project=p)
        first = c.call("design_create", project=p, gate="INV", name="inv", idempotencyKey="sch")
        initial = first["publication"]["revision"]
        c.call("design_patch", project=p, base=initial, layout=True, pWidth=11,
               idempotencyKey="wide", error="UNSUPPORTED")
        layout = c.call("design_patch", project=p, base=initial, layout=True, idempotencyKey="lay")
        rev = layout["publication"]["revision"]
        assert rev != initial and layout["verification"]["accepted"]
        for name in ("layout-drc", "ncc", "gds-roundtrip"):
            assert layout["verification"]["checks"][name]["status"] == "PASS"
            assert name in layout["verification"]["required"]
        record = c.call("design_inspect", project=p)["layout"]
        assert record["rectangles"] == 100
        assert layout["verification"]["checks"]["layout-drc"]["measurements"]["gdsBoundingBox"]["value"] > 0
        c.call("design_patch", project=p, base=rev, idempotencyKey="discard", layout=False, error="POLICY")
        c.call("design_patch", project=p, base=rev, mode="SIGN_OFF", nWidth=4, idempotencyKey="alter", error="POLICY")
        hashes = {}
        for file in ("design.jelib", "layout.jelib", "layout.gds"):
            item = c.call("design_export", project=p, artifact=file, file=file)
            data = (work / "exports" / file).read_bytes()
            hashes[file] = hashlib.sha256(data).hexdigest()
            assert hashes[file] == item["artifact"]["blob"]["hash"]
            (work / "imports" / file).write_bytes(data)
        mirror = "gds_import"
        c.call("project_open", project=mirror)
        request = dict(project=mirror, gate="INV", file="design.jelib", sha256=hashes["design.jelib"],
                       gdsFile="layout.gds", gdsSha256=hashes["layout.gds"], idempotencyKey="reopen")
        c.call("design_import", **dict(request, idempotencyKey="wrong", gdsSha256="0"*64), error="INTEGRITY")
        result = c.call("design_import", **request)
        assert result["verification"]["accepted"]
        assert c.call("design_inspect", project=mirror)["layout"]["geometryHash"] == record["geometryHash"]
        print("Physical MCP round trip", record, flush=True)
        task = c.call("task_submit", project=p, operation="verify", idempotencyKey="signoff",
                      arguments=dict(revision=rev, mode="SIGN_OFF"))
        final = wait(c, p, task["id"], timeout=360)["result"]
        assert final["revision"] == rev and final["accepted"] and final["mode"] == "SIGN_OFF"
        assert all(final["checks"][name]["status"] == "PASS" for name in final["required"])
        assert c.call("project_state", project=p)["head"]["revision"] == rev
        print("Internal SIGN_OFF on the immutable INV", final["proof"], final["checks"]["timing"], flush=True)

        # The long-channel device is outside the layout generator profile. Timing still runs on the schematic.
        late = "late"
        c.call("project_open", project=late)
        slow = c.call("design_create", project=late, name="slow", gate="INV",
                      nWidth=1, pWidth=2, length=14, idempotencyKey="slow")
        base = slow["publication"]["revision"]
        denied = c.call("verify", project=late, revision=base, mode="SIGN_OFF")
        timing = denied["checks"]["timing"]
        assert not denied["accepted"] and timing["status"] == "FAIL", denied
        missing = {name for name, check in denied["checks"].items() if check["status"] == "NOT_RUN"}
        assert missing == {"layout-drc", "gds-roundtrip", "ncc"}
        assert all(check["status"] == "PASS" for name, check in denied["checks"].items()
                   if name not in missing | {"timing"})
        assert timing["measurements"]["maxDelay"]["value"] > 800 and timing["measurements"]["slack"]["value"] < 0
        assert "Negative setup slack" in timing["findings"][0]["message"]
        assert c.call("project_state", project=late)["head"]["revision"] == base
        print("Late inverter correctly rejected", timing["measurements"], flush=True)
    stats = inspect_store(work)
    assert stats["cmosTimingPaths"] == 2 and stats["cmosTransitions"] == 12, stats


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    opt = parser.parse_args()
    if opt.workspace:
        run(opt.workspace.resolve())
    else:
        with tempfile.TemporaryDirectory(dir=ROOT / ".work", prefix="layout-") as directory:
            run(Path(directory))
