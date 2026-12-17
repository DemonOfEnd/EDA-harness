#!/usr/bin/env python3
"""Real hierarchical JELIB, parameter editing, graph queries, SPICE, layout and safe import."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import tempfile
from protocol_test import Client, ROOT


def run(work):
    with Client(work) as c:
        for project, gate, number, leaves in [("buf", "BUFFER", 2, 1), ("mux", "MUX2", 4, 2),
                                               ("adder", "FULL_ADDER", 5, 2)]:
            c.call("project_open", project=project)
            args = dict(project=project, name=project, gate=gate, idempotencyKey="structure", hierarchical=True)
            result = c.call("design_create", **args)
            pub = result["publication"]
            value = result["verification"]
            assert value["accepted"] and "hierarchy" in value["required"]
            assert value["checks"]["hierarchy"]["status"] == "PASS"
            doc = json.loads(c.artifact(project, pub["revision"]))
            files = {f["name"]: f["blob"]["hash"] for f in doc["artifacts"]}
            assert files["plan.tsv"] == files["hierarchy.tsv"]
            native = c.artifact(project, files["design.jelib"])
            spice = c.artifact(project, files["design.spi"]).decode()
            assert native.count(b"\nIEH_") == number and spice.count("\nXU") == number
            assert spice.count("\n.SUBCKT ") == leaves+1
            shape = c.call("design_inspect", project=project)
            assert len(shape["subcells"]) == leaves and len(shape["cellInstances"]) == number
            for inst in shape["cellInstances"]:
                path = c.call("project_query", project=project, operation="path", relation="instanceOf",
                              start="instance/"+inst["id"], destination="cell/"+inst["prototype"])
                assert len(path["path"]) == 2
            detail = c.call("project_context", project=project, focus="instance/U0", limit=12, budgetBytes=16384)
            assert detail["counts"]["cell-instance"] == number and detail["counts"]["subcell"] == leaves
            print(f"{gate} native {files['design.jelib']} instances {number} leaves {leaves}", flush=True)
            if project == "buf":
                first, buf_native, buf_files = pub, native, files
        p = "buf"
        original = first["revision"]
        c.call("revision_checkpoint", project=p, revision=original, checkpoint="hierarchical")
        c.call("design_patch", project=p, base=original, idempotencyKey="single",
               edits=[{"id": "U0_MN0", "width": 4}], error="POLICY")
        assert c.call("project_state", project=p)["head"]["revision"] == original
        resized = c.call("design_patch", project=p, base=original, idempotencyKey="all", nWidth=4, layout=True)
        for key in ["hierarchy", "layout-drc", "ncc", "gds-roundtrip"]:
            assert resized["verification"]["checks"][key]["status"] == "PASS"
        now = c.call("design_inspect", project=p)
        assert [node["width"] for node in now["instances"] if node["type"] == "N"] == [4, 4]
        assert c.call("project_query", project=p, operation="counts")["cell-instance"] == 2
        report = c.call("verify", project=p, revision=now["revision"], mode="SIGN_OFF")
        assert report["accepted"] and report["checks"]["hierarchy"]["status"] == "PASS", report
        print("Hierarchical buffer SIGN_OFF", report["proof"], flush=True)
        c.call("project_open", project="copy")
        request = dict(project="copy", gate="BUFFER", file="copy.jelib")
        body = work / "imports/copy.jelib"
        for i, bad in enumerate([
            buf_native.replace(b"IEH_INV;", b"Ibuf;", 1),
            buf_native.replace(b"IEH_INV;", b"Iabsent;", 1),
            buf_native.replace(b"|U0|A|", b"|U0|UNKNOWN|", 1),
            buf_native.replace(b"IEH_INV;", b"Iexternal:EH_INV;", 1),
            buf_native.replace(b"|U1|D5G1;", b"|U0|D5G1;", 1),
            buf_native.replace(b"Hdesign|9.08", b"Hdesign|9.08\nLunsafe|file:/forbidden"),
            buf_native.rstrip()[:-1]
        ]):
            assert bad != buf_native
            body.write_bytes(bad)
            c.call("design_import", **request, idempotencyKey=f"bad{i}", sha256=hashlib.sha256(bad).hexdigest(),
                   error="INVALID_INPUT")
            assert c.call("project_state", project="copy")["head"]["sequence"] == 0
        body.write_bytes(buf_native)
        imported = c.call("design_import", **request, idempotencyKey="imported", sha256=buf_files["design.jelib"])
        doc = json.loads(c.artifact("copy", imported["publication"]["revision"]))
        files = {f["name"]: f["blob"]["hash"] for f in doc["artifacts"]}
        for key in ("design.jelib", "hierarchy.tsv", "extracted.tsv", "design.spi"):
            assert files[key] == buf_files[key]
        restored = c.call("revision_restore", project=p, base=now["revision"], checkpoint="hierarchical",
                          idempotencyKey="restore")
        assert not c.call("design_compare", project=p, first=original, second=restored["publication"]["revision"])
        print("Shared edits, layer checks, import, seven invalid libraries and checkpoint verified", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    opt = parser.parse_args()
    if opt.workspace:
        run(opt.workspace.resolve())
    else:
        with tempfile.TemporaryDirectory(dir=ROOT / ".work",prefix="hierarchy-") as directory:
            run(Path(directory))
