#!/usr/bin/env python3
"""Real hierarchical JELIB, parameter editing, graph queries, SPICE, layout and safe import."""
from __future__ import annotations

import argparse
import contextlib
import copy
import hashlib
import json
from pathlib import Path
import sqlite3
import tempfile

from protocol_test import Client, ROOT
from verify_store import Inspector, audit_cmos, inspect_store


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


def replay(work):
    """Apply edits with matching sizes and digests only to in-memory copies."""
    before = inspect_store(work, "STANDARD")
    with contextlib.closing(sqlite3.connect((work / "harness.sqlite").as_uri()+"?mode=ro", uri=True)) as db:
        inspector = Inspector(work, db)
        records = db.execute("SELECT hash FROM proofs WHERE project='buf' AND accepted=1 AND mode='STANDARD'")
        source = next(doc for doc in (inspector.read(h) for h, in records) if "layout.jelib" not in doc["inputs"])

        def reject(files, old, new):
            doc = copy.deepcopy(source)
            changed = {}
            for file in files:
                references = [a for c in doc["checks"] for a in c["artifacts"] if a["name"] == file]
                key = doc["inputs"][file] if file in doc["inputs"] else references[0]["blob"]["hash"]
                body = inspector.raw(key)
                edited = body.replace(old, new, 1)
                assert edited != body, (file, old)
                updated = hashlib.sha256(edited).hexdigest()
                changed[updated] = edited
                if file in doc["inputs"]:
                    doc["inputs"][file] = updated
                for item in references:
                    item["blob"] = dict(hash=updated, bytes=len(edited))
            try:
                audit_cmos(doc, lambda h: changed[h] if h in changed else inspector.raw(h))
            except ValueError:
                return
            raise AssertionError(f"Undetected schematic change in {files!r} to {old!r}")

        edits = [
            ("design.jelib", b"|U0|A|", b"|U0|Y|"),
            ("design.jelib", b"|MN0|g|", b"|MN0|d|"),
            ("design.jelib", b"ATTR_width(D5G1;)D3.0", b"ATTR_width(D5G1;)D4.0"),
            ("design.jelib", b"|||2|ATTR_length", b"||||ATTR_length"),
            ("design.jelib", b"IEH_INV;", b"Ibuf;"),
            ("design.jelib", b"|U1|D5G1;", b"|U0|D5G1;"),
            ("design.jelib", b"Awire|T0|", b"Awire|T1|"),
            ("design.jelib", b"||I\n", b"||O\n"),
            ("design.jelib", b"Hdesign|9.08", b"Hdesign|9.08\nLunregistered"),
            ("design.jelib", b"pin@0||", b"pin@8000||"),
            ("design.jelib", b"pin@2||I", b"pin@5||I"),
            ("design.jelib", b"||0|0||||AV", b"||0|0||||ZZ"),
            ("design.jelib", b"Vschematic|sch", b"Vschematic|sch\n#" + 1024 * b"a"),
            ("design.jelib", b"|MP0|s|", b"|MP0|q|"),
            ("design.spi", b" W=3", b" W=4"),
            ("design.spi", b" L=2", b" L=1"),
            ("design.spi", b"MMN0 Y A", b"MMN0 Y Y"),
            ("design.spi", b"MMP0 Y A vdd vdd", b"MMP0 Y A vdd gnd"),
            ("design.spi", b"XU1 T0 gnd", b"XU1 A gnd"),
            ("design.spi", b".SUBCKT buf A gnd", b".SUBCKT buf gnd A"),
            ("design.spi", b".ENDS buf", b".ENDS buf\n.include unrelated.spi"),
            ("design.spi", b".opt scale=0.2U", b".opt scale=1U"),
            ("hierarchy.tsv", b"bind\tU0\tA\tA", b"bind\tU0\tA\tY"),
            ("plan.tsv", b"bind\tU1\tA\tT0", b"bind\tU1\tA\tA"),
            ("hierarchy.tsv plan.tsv", b"bind\tU0\tY\tT0", b"bind\tU0\tY\tA"),
            ("hierarchy.tsv plan.tsv", b"mos\tMN0\tN", b"mos\tMN0\tP"),
            ("circuit.tsv", b"U0_MN0\tN", b"U0_MN0\tP"),
            ("circuit.tsv extracted.tsv", b"U0_MP0\tP\tA", b"U0_MP0\tP\tY"),
            ("electric-read.log", b"Library Read found 0", b"Library Read found 1"),
            ("electric-read.log", b"design:buf", b"design:other"),
            ("electric-read.log", b"   No errors found", b"   1 error found"),
            ("electric-read.log", b"design.spi written", b"design.spi missing"),
            ("design.spi", b".END\n", b".END\n.shell disallowed\n"),
            ("technology.json", b'"value":200', b'"value":250'),
            ("stats.tsv", b"stats\t5", b"stats\t6"),
            ("stats.tsv", b"\t23", b"\t24"),
            ("stats.tsv", b"\t4\t4\n", b"\t4\t3\n"),
            ("architecture.json", b'"truth":["0","1"]', b'"truth":["1","0"]'),
            ("intent.json", b'"hierarchical":true', b'"hierarchical":false'),
            ("intent.json", b'"nWidth":3', b'"nWidth":4'),
            ("tb.v", b"i = 1'd0", b"i = 1'd1"),
            ("tb.v", b"#10;", b"#11;"),
            ("switches.v", b"nmos t0", b"pmos t0"),
            ("switches.v", b"w2, gnd, i[0]", b"w2, gnd, vdd"),
        ]
        if "rtl.json" in source["inputs"]:
            edits += [("rtl.json", b'"bits":"0"', b'"bits":"1"'),
                      ("reference.v", b"o = 1'b0", b"o = 1'b1")]
        for files, old, new in edits:
            reject(files.split(), old, new)
        assert before["nativeSchematics"] == before["proofs"] == 7
        assert before["hierarchyInstances"] == 19 and before["spiceExports"] == 7
    assert inspect_store(work, "STANDARD") == before
    print(f"Native replay verified 7 schematics and rejected {len(edits)} alterations.", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    parser.add_argument("--verify-existing", action="store_true", help="read a previously completed test workspace")
    opt = parser.parse_args()
    if opt.workspace:
        work = opt.workspace.resolve()
        if not opt.verify_existing:
            run(work)
        replay(work)
    elif opt.verify_existing:
        parser.error("--verify-existing needs --workspace")
    else:
        with tempfile.TemporaryDirectory(dir=ROOT / ".work", prefix="hierarchy-") as directory:
            run(Path(directory))
            replay(Path(directory))
