#!/usr/bin/env python3
"""Check the real STDIO boundary and workspace on a disposable, isolated local project."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import tempfile

from protocol_test import Client, ROOT
from verify_store import inspect_store

READ = {"engine_capabilities", "project_state", "project_query", "project_context", "design_inspect",
        "design_compare", "evidence_read", "memory_query", "task_status"}
WRITE = {"project_open", "design_create", "design_patch", "design_import", "design_export", "thermal_create",
         "thermal_patch", "revision_checkpoint", "revision_restore", "verify", "simulate", "task_submit",
         "task_resume", "task_cancel", "optimize", "experiment_run", "benchmark_run"}


def send_raw(c, payload):
    raw = c.p.stdin.buffer
    raw.write(payload+b"\n")
    raw.flush()
    reply = json.loads(c.output.get(timeout=30))
    assert reply["jsonrpc"] == "2.0"
    return reply


def transport(c):
    frame = b'{"jsonrpc":"2.0","id":"r","method":"tools/call","params":{"name":"project_open","arguments":{"project":"hidden"}}}'
    malformed = [frame.replace(b'"r"', b'"r","id":9'),
                 frame.replace(b'"hidden"', b'"hidden","pr\\u006fject":"another"'),
                 frame.replace(b'hidden', b'hi\xffdden'), frame+b'{}',
                 b'['*60 + b'0' + b']'*60, b'{"incomplete":']
    for payload in malformed:
        reply = send_raw(c, payload)
        assert reply["id"] is None and reply["error"]["code"] == -32700, reply
    invalid = [frame.replace(b'"2.0"', b'"1.0"'), frame.replace(b'"r"', b'1.5'),
               frame.replace(b'hidden', b'\\udfff'), frame.replace(b'"hidden"', b'1e50000'),
               b'{}', b'[]', "я".encode()*(524288+1)]
    for payload in invalid:
        reply = send_raw(c, payload)
        assert reply["error"]["code"] == -32600, reply
    reply = send_raw(c,b'{"jsonrpc":"2.0","id":17,"method":"tools/list","params":[]}')
    assert reply["id"] == 17 and reply["error"]["code"] == -32602
    assert c.rpc("ping", {}) == {}
    for project in ("hidden", "another"):
        c.call("project_state", project=project, error="NOT_FOUND")
    print("Bad frames rejected before side effects. Same SDK connection remains usable.", flush=True)


def check_schemas(c):
    assert set(c.tools) == READ | WRITE
    for tool in c.tools.values():
        schema = tool["inputSchema"]
        assert schema["type"] == "object" and schema["additionalProperties"] is False
        assert set(schema.get("required", [])) <= set(schema["properties"])
        out = tool["outputSchema"]
        assert out["required"] == ["ok"] and out["additionalProperties"] is False and out["maxProperties"] == 2
        assert set(out["properties"]) == {"ok", "data", "error"} and len(out["oneOf"]) == 2
        assert set(out["properties"]["error"]["required"]) == {"code", "message"}
        c.call(tool["name"], unexpectedField="not-an-option", error="INVALID_INPUT")
    for args in ({"project":"a/b"}, {"project":"../x"}, {"project":"a\n"}, {"project":"a\u0000b"},
                 {"project":7}, {"project":"x"*97}, {"project":"x", "cpus":128}):
        c.call("project_open", **args, error="INVALID_INPUT")
    print("All", len(c.tools), "tool contracts reject undeclared arguments.", flush=True)


def run(root):
    work = root / "state"
    sentinel = root / "sentinel.txt"
    root.mkdir(exist_ok=True,parents=True)
    sentinel.write_text("unchanged")
    project = "security"
    with Client(work, ["--minimum-publish-mode","STANDARD"]) as c:
        transport(c)
        check_schemas(c)
        c.call("project_open", project=project)
        c.call("project_open", project="separate")
        for values in (dict(operation="path",start="port/X"),dict(operation="impact",destination="X"),
                       dict(operation="history",revision="0"*64),dict(operation="counts",depth=2),
                       dict(operation="list",relation="uses"), dict(operation="changes")):
            c.call("project_query", project=project, **values, error="INVALID_INPUT")
        c.call("task_status", project=project, task="0"*64,limit=1,error="INVALID_INPUT")
        for values in (dict(operation="design_create",arguments={"name":"invalid-name","gate":"INV"}),
                       dict(operation="verify",arguments={"revision":"0"*64,"nWidth":7}),
                       dict(operation="thermal_create",arguments={"gate":"INV"}),
                       dict(operation="verify",arguments={"mode":"STANDARD"}),
                       dict(operation="design_create",arguments={"project":"separate","name":"unit","gate":"INV"})):
            c.call("task_submit", project=project, idempotencyKey="invalid", error="INVALID_INPUT", **values)
        assert c.call("task_status",project=project) == []
        c.call("design_create",project=project,idempotencyKey="invalidname",name="A\nB",gate="INV",error="INVALID_INPUT")
        c.call("design_create",project=project,idempotencyKey="quick",name="inv",gate="INV",mode="QUICK",error="POLICY")
        first = c.call("design_create",project=project,idempotencyKey="good",name="inv",gate="INV",layout=True)
        pub = first["publication"]
        assert first["verification"]["accepted"]
        proof = json.loads(c.artifact(project,pub["proof"]))
        for key in ("design.jelib","layout.gds","design.spi"):
            c.call("evidence_read",project="separate",hash=proof["inputs"][key],error="NOT_FOUND")
        c.call("evidence_read",project=project,hash=pub["proof"],format="summary",length=20,error="INVALID_INPUT")
        gds = c.artifact(project,proof["inputs"]["layout.gds"])
        try:
            gds.decode("utf-8")
        except UnicodeDecodeError:
            c.call("evidence_read",project=project,hash=proof["inputs"]["layout.gds"],format="utf8",
                   length=len(gds),error="INVALID_INPUT")
        else:
            raise AssertionError("This GDS fixture must contain non-UTF-8 data")
        c.call("evidence_read",project=project,hash=pub["proof"],offset=2**31-1,error="INVALID_INPUT")
        native = c.artifact(project,proof["inputs"]["design.jelib"])
        imports = work/"imports"
        exports = work/"exports"
        data = dict(project="separate",gate="INV",sha256=proof["inputs"]["design.jelib"])
        for filename in ("../escape", "/absolute", "x/y", "x\\y", "x\n", "a;extra", "name\x00"):
            c.call("design_import", **data, file=filename, idempotencyKey="badpath", error="INVALID_INPUT")
            c.call("design_export", project=project, artifact="design.jelib", file=filename, error="INVALID_INPUT")
        if os.name == "posix":
            (imports/"symbolic").symlink_to(sentinel)
            (exports/"symbolic").symlink_to(sentinel)
            os.link(sentinel,imports/"hardlink")
            for name in ("symbolic","hardlink"):
                c.call("design_import", **data, file=name, idempotencyKey=name, error="POLICY")
            c.call("design_export", project=project, artifact="design.jelib", file="symbolic", error="POLICY")
        (exports/"taken").write_bytes(b"reserved")
        c.call("design_export",project=project,artifact="design.jelib",file="taken",error="CONFLICT")
        assert (exports/"taken").read_bytes() == b"reserved"
        (imports/"large").write_bytes(b"x"*(4*1024*1024+1))
        c.call("design_import", **data, file="large", idempotencyKey="oversized", error="RESOURCE_LIMIT")
        (imports/"changed").write_bytes(native+b"\n")
        c.call("design_import", **data, file="changed", idempotencyKey="changed", error="INTEGRITY")
        for index, variant in enumerate((native+b"Lother|./other.jelib\n",native+b"X\n",native+b"\xff\n",
                                         native+b"#"+b"x"*1024+b"\n",native+b"Vlayout|lay\n")):
            name = "malformed"+str(index)
            (imports/name).write_bytes(variant)
            c.call("design_import", **dict(data,sha256=hashlib.sha256(variant).hexdigest()),
                   file=name,idempotencyKey=name,error="INVALID_INPUT")
        assert c.call("project_state",project="separate")["head"]["sequence"] == 0
        assert c.call("project_state",project=project)["head"]["sequence"] == 1
        assert c.call("memory_query",project=project,text='noSuchTerm" OR simulation') == []
        c.call("memory_query",project=project,text='"""',error="INVALID_INPUT")
        assert sentinel.read_text() == "unchanged" and not list((work/"runs").iterdir())
    with Client(work, ["--read-only"]) as c:
        assert set(c.tools) == READ
        denied = send_raw(c,b'{"jsonrpc":"2.0","id":"x","method":"tools/call","params":{"name":"project_open","arguments":{"project":"blocked"}}}')
        assert denied["id"] == "x" and ("error" in denied or denied["result"]["isError"])
        c.call("project_state",project="blocked",error="NOT_FOUND")
        assert c.call("project_state",project=project)["head"]["revision"] == pub["revision"]
    audit = inspect_store(work,"STANDARD")
    assert audit["proofs"] == audit["revisions"] == audit["accepted"] == 1
    print("Scope, symlinks, no-overwrite, quotas, native grammar, schema and read-only checks passed.",
          audit["auditTip"],flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    opt = parser.parse_args()
    if opt.workspace:
        run(opt.workspace.resolve())
    else:
        with tempfile.TemporaryDirectory(dir=ROOT/".work",prefix="security-") as directory:
            run(Path(directory))
