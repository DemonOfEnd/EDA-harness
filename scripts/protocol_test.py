#!/usr/bin/env python3
"""Exercise only public JSON-RPC/STDIO operations. No model or account needed."""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import queue
import shutil
import subprocess
import tempfile
import threading
import time

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "harness/build/install/engineering-harness/bin/engineering-harness"
ELECTRIC = ROOT / "vendor/electric/electric-9.08.1.jar"


class Client:
    def __init__(self, work: Path, args=(), executable=APP):
        work.mkdir(parents=True, exist_ok=True)
        self.work = work
        self.sequence = 0
        self.output = queue.Queue()
        self.stderr = (work / "client.stderr.log").open("ab")
        extra = os.environ.get("EH_TEST_TOOL_DIRS", str(ROOT / ".work/bin"))
        tool_args = [arg for folder in extra.split(os.pathsep) if folder for arg in ("--tool-dir", folder)]
        self.p = subprocess.Popen(
            [str(executable), "--workspace", str(work), "--electric", str(ELECTRIC), *tool_args, *args], cwd=ROOT, stdin=subprocess.PIPE,
            stdout=subprocess.PIPE, stderr=self.stderr, text=True, encoding="utf-8", bufsize=1,
            env={**os.environ, "JAVA_OPTS": f"-Xmx512m -Djava.io.tmpdir={work} -Duser.home={work}"},
        )
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()
        self.info = self.rpc("initialize", {
            "protocolVersion": "2025-11-25",
            "capabilities": {}, "clientInfo": {"name": "engineering-harness-contract", "version": "1.0"}
        })
        if self.info["protocolVersion"] != "2025-11-25":
            raise AssertionError(self.info)
        self.send({"method": "notifications/initialized"})
        self.tools = {v["name"]: v for v in self.rpc("tools/list", {})["tools"]}
        assert all(t["inputSchema"]["additionalProperties"] is False for t in self.tools.values())

    def _read(self):
        try:
            for line in self.p.stdout:
                self.output.put(line)
        finally:
            self.output.put(None)

    def send(self, body):
        self.p.stdin.write(json.dumps({"jsonrpc": "2.0", **body}, separators=(",", ":")) + "\n")
        self.p.stdin.flush()

    def rpc(self, method, params, timeout=180):
        self.sequence += 1
        self.send({"id": self.sequence, "method": method, "params": params})
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            try:
                line = self.output.get(timeout=max(0.01, end - time.monotonic()))
            except queue.Empty:
                break
            if line is None:
                raise RuntimeError(f"server exited during {method}, inspect {self.work / 'client.stderr.log'}")
            obj = json.loads(line)
            assert obj.get("jsonrpc") == "2.0", obj
            if "id" not in obj and obj.get("method", "").startswith("notifications/"):
                continue
            assert obj["id"] == self.sequence and "error" not in obj, obj
            return obj["result"]
        raise TimeoutError(method)

    def call(self, operation, /, *, error=None, **args):
        reply = self.rpc("tools/call", {"name": operation, "arguments": args})
        content = reply["structuredContent"]
        assert json.loads(reply["content"][0]["text"]) == content
        if error is not None:
            assert reply["isError"] and not content["ok"] and content["error"]["code"] == error, content
            return content["error"]
        if reply.get("isError") or not content["ok"]:
            raise AssertionError((operation, content))
        return content["data"]

    def artifact(self, project: str, digest: str) -> bytes:
        buf = bytearray()
        while True:
            result = self.call("evidence_read", project=project, hash=digest, format="base64",
                               offset=len(buf), length=8192)
            buf.extend(base64.b64decode(result["content"], validate=True))
            assert len(buf) == result["nextOffset"]
            if result["eof"]:
                assert len(buf) == result["bytes"] and hashlib.sha256(buf).hexdigest() == digest
                return bytes(buf)

    def __enter__(self):
        return self

    def __exit__(self, typ, value, tb):
        try:
            self.p.stdin.close()
            try:
                code = self.p.wait(timeout=20)
            except subprocess.TimeoutExpired:
                self.p.kill()
                self.p.wait()
                raise
            if typ is None:
                assert code == 0, code
        finally:
            self.stderr.close()
            self.p.stdout.close()


def run(work: Path):
    project = "inverter"
    request = dict(project=project, name="inv", gate="INV", idempotencyKey="first")
    with Client(work) as c:
        print("MCP", c.info["protocolVersion"], "tools", len(c.tools), flush=True)
        caps = c.call("engine_capabilities")
        assert caps["electric"]["available"]
        assert not caps["strictOsIsolation"]
        c.call("project_open", project=project)
        c.call("design_create", **request, extra="unrecognized", error="INVALID_INPUT")
        first = c.call("design_create", **request)
        print("published", first["publication"], flush=True)
        pub = first["publication"]
        assert first["verification"]["accepted"]
        assert c.call("design_create", **request) == first
        c.call("design_create", **{**request, "gate": "NOR2"}, error="CONFLICT")
        info = c.call("design_inspect", project=project)
        assert info["nets"] == 4 and info["devices"] == 2
        manifest = json.loads(c.artifact(project, pub["manifest"]))
        assert manifest["revision"]["hash"] == pub["revision"]
        assert manifest["evidence"]["hash"] == pub["proof"]
        proof = json.loads(c.artifact(project, pub["proof"]))
        assert proof["revision"] == pub["revision"]
        checks = {ch["name"]: ch for ch in proof["checks"]}
        for check in proof["policy"]["required"]:
            assert checks[check]["status"] == "PASS", checks
        for item in ("reopen", "simulation", "equivalence", "schematic-drc", "erc"):
            assert checks[item]["status"] == "PASS"
        for artifact in checks["simulation"]["artifacts"]:
            body = c.artifact(project, artifact["blob"]["hash"])
            if artifact["name"] == "simulation.log":
                assert b"EH_ROW 0 1" in body and b"EH_ROW 1 0" in body and b"EH_DONE" in body
        for artifact in ("design.jelib", "design.spi", "switches.v"):
            out = c.call("design_export", project=project, artifact=artifact, file=artifact)
            file = work / out["file"]
            assert file.read_bytes() == c.artifact(project, out["artifact"]["blob"]["hash"])
        c.call("design_export", project=project, artifact="design.jelib", file="design.jelib", error="CONFLICT")
        c.call("revision_checkpoint", project=project, checkpoint="known", revision=pub["revision"])
        path = c.call("project_query", project=project, operation="path", relation="signal",
                      start="port/A", destination="port/Y")
        assert path["path"][0] == "port/A" and path["path"][-1] == "port/Y"
        assert c.call("memory_query", project=project, text="simulation")
    with Client(work) as c:
        assert c.call("project_state", project=project)["head"]["revision"] == pub["revision"]
        patch = c.call("design_patch", project=project, base=pub["revision"], idempotencyKey="resize", pWidth=8)
        second = patch["publication"]["revision"]
        assert second != pub["revision"]
        changes = c.call("design_compare", project=project, first=pub["revision"], second=second)
        assert "design.jelib" in changes and "logic.json" not in changes
        c.call("design_patch", project=project, base=pub["revision"], idempotencyKey="stale", nWidth=7, error="CONFLICT")
        restore = c.call("revision_restore", project=project, base=second, checkpoint="known", idempotencyKey="restore")
        assert restore["publication"]["sequence"] == 3
        replay = c.call("design_create", **request)
        assert replay == first
        source = work / "exports/design.jelib"
        shutil.copyfile(source, work / "imports/source.jelib")
        c.call("project_open", project="mirror")
        mirror = c.call("design_import", project="mirror", gate="INV", idempotencyKey="native",
                        file="source.jelib", sha256=hashlib.sha256(source.read_bytes()).hexdigest())
        assert mirror["verification"]["accepted"]
        c.call("evidence_read", project="mirror", hash=pub["proof"], error="NOT_FOUND")
    with Client(work, ["--read-only"]) as c:
        assert not {"design_patch", "design_export", "design_create"} & c.tools.keys()
        assert c.call("project_state", project=project)["head"]["sequence"] == 3
    print("MCP round trip, independent simulation, hash validation, patch, rollback and import passed", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    opt = parser.parse_args()
    if opt.workspace:
        run(opt.workspace.resolve())
    else:
        (ROOT / ".work").mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=ROOT / ".work", prefix="protocol-") as directory:
            run(Path(directory))
