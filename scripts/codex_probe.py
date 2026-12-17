#!/usr/bin/env python3
"""Use a private Codex app-server to discover tools and run a real design transaction.
No prompts, turn/start, model calls, permanent configuration or credential access.
"""
from __future__ import annotations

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
from codex_config import ROOT, stanza


def main():
    codex = shutil.which("codex")
    if not codex:
        raise SystemExit("Install Codex CLI to run this optional client test")
    base = ROOT / ".work"
    base.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=base, prefix="codex-probe-") as directory:
        home = Path(directory)
        env = {k: os.environ[k] for k in ("PATH", "JAVA_HOME", "SystemRoot") if k in os.environ}
        env.update(HOME=str(home), CODEX_HOME=str(home), TMPDIR=str(home), TMP=str(home), TEMP=str(home))
        name = "engineering_harness"
        command = [codex]
        if Path("/usr/bin/sandbox-exec").is_file():
            # Extra local guard for the macOS smoke test. No network is needed for these operations.
            command = ["/usr/bin/sandbox-exec", "-p",
                       '(version 1)(allow default)(deny network-outbound (remote ip "*:*"))', codex]
        if "JAVA_HOME" not in env:
            raise SystemExit("Set JAVA_HOME to the tested JDK before running this probe")
        (home / "config.toml").write_text(
            "check_for_update_on_startup = false\n[analytics]\nenabled = false\n"
            + stanza(name, home / "workspace", env["JAVA_HOME"], private_home=home)
        )
        listing = subprocess.run([*command, "mcp", "list", "--json"], env=env, cwd=home, capture_output=True,
                                 timeout=60, check=True, text=True)
        assert any(item["name"] == name for item in json.loads(listing.stdout)), listing.stdout
        print("Codex configuration recognized", flush=True)
        with (home / "stderr.log").open("w") as log:
            proc = subprocess.Popen([*command, "app-server", "--listen", "stdio://"], env=env, cwd=home,
                                    stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=log, text=True, bufsize=1)
            receiver = queue.Queue()

            def read():
                for raw in proc.stdout:
                    receiver.put(json.loads(raw))
                receiver.put(None)

            threading.Thread(target=read, daemon=True).start()

            def rpc(ident, method, params):
                body = dict(method=method, params=params)
                if ident:
                    body["id"] = ident
                proc.stdin.write(json.dumps(body) + "\n")
                proc.stdin.flush()
                if not ident:
                    return
                until = time.monotonic() + 150
                while time.monotonic() < until:
                    msg = receiver.get(timeout=max(1, until - time.monotonic()))
                    if msg is None:
                        raise AssertionError("App server closed the transport")
                    if msg.get("id") == ident:
                        if "error" in msg:
                            raise AssertionError(msg["error"])
                        return msg["result"]
                raise TimeoutError(method)
            try:
                rpc(1, "initialize", {"clientInfo": {"name": "eh_probe", "version": "1.0"},
                                      "capabilities": {"experimentalApi": True}})
                rpc(None, "initialized", {})
                context = rpc(2, "thread/start", {"cwd": str(home), "ephemeral": True, "sandbox": "read-only"})
                thread = context["thread"]["id"]
                inventory = rpc(3, "mcpServerStatus/list", {"serverName": name, "threadId": thread})
                server = next(s for s in inventory["data"] if s["name"] == name)
                assert {"design_create", "evidence_read", "project_open"}.issubset(server["tools"]), server
                print(f"Codex discovered {len(server['tools'])} tools over STDIO", flush=True)

                def call(ident, tool, **args):
                    response = rpc(ident, "mcpServer/tool/call",
                                   dict(server=name, threadId=thread, tool=tool, arguments=args))
                    content = response["structuredContent"]
                    assert not response.get("isError") and content["ok"], response
                    assert json.loads(response["content"][0]["text"]) == content
                    return content["data"]

                project = "codex_probe"
                call(4, "project_open", project=project)
                result = call(5, "design_create", project=project, name="inv", gate="INV",
                              idempotencyKey="clientTest", mode="STANDARD")
                publication = result["publication"]
                checks = result["verification"]["checks"]
                assert all(checks[it]["status"] == "PASS" for it in ("reopen", "simulation", "equivalence"))
                state = call(6, "project_state", project=project)
                assert state["head"]["revision"] == publication["revision"]
                assert state["verification"]["proof"] == publication["proof"] and state["verification"]["accepted"]
                call(7, "design_export", project=project, artifact="design.jelib", file="inv.jelib")
                raw = (home / "workspace/exports/inv.jelib").read_bytes()
                assert b"Hdesign|9.08" in raw and b"Cinv;1{sch}" in raw
                print(f"Codex MCP created, reopened and verified an inverter. JELIB SHA-256 {hashlib.sha256(raw).hexdigest()}")
                rpc(8, "thread/unsubscribe", {"threadId": thread})
            except Exception:
                log.flush()
                print((home / "stderr.log").read_text()[-1800:])
                raise
            finally:
                proc.stdin.close()
                try:
                    proc.wait(15)
                except subprocess.TimeoutExpired:
                    proc.terminate()
                    proc.wait(15)


if __name__ == "__main__":
    main()
