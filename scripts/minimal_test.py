#!/usr/bin/env python3
"""Compare the single-tool control adapter against the pinned native extraction."""
import hashlib
import json
from pathlib import Path
import tempfile

from protocol_test import Client, ROOT


def run(root):
    project = "control"
    with Client(root / "full") as client:
        client.call("project_open", project=project)
        result = client.call("design_create", project=project, name="unit", gate="INV",
                             idempotencyKey="source", mode="STANDARD")
        proof = json.loads(client.artifact(project, result["publication"]["proof"]))
        native = client.artifact(project, proof["inputs"]["design.jelib"])
        expected = client.artifact(project, proof["inputs"]["extracted.tsv"])
    directory = root / "minimal"
    with Client(directory, ["--minimal"]) as client:
        assert set(client.tools) == {"electric_read"}
        raw = client.tools["electric_read"]["inputSchema"]
        assert set(raw["required"]) == {"file", "sha256"}
        inbox = directory / "imports"
        (inbox / "unit.jelib").write_bytes(native)
        (inbox / "alias.jelib").symlink_to(inbox / "unit.jelib")
        digest = hashlib.sha256(native).hexdigest()
        client.call("electric_read", file="unit.jelib", sha256="0"*64, error="INTEGRITY")
        client.call("electric_read", file="alias.jelib", sha256=digest, error="POLICY")
        client.call("electric_read", file="unit.jelib", sha256=digest, gate="INV", error="INVALID_INPUT")
        client.call("electric_read", file="unit.jelib", sha256=digest, artifact="proof", error="INVALID_INPUT")
        parts = []
        start = 0
        while True:
            data = client.call("electric_read", file="unit.jelib", sha256=digest, offset=start, length=64)
            assert data["untrusted"] and data["artifact"] == "extracted.tsv" and data["version"] == "9.08"
            assert data["input"] == digest and data["hash"] == proof["inputs"]["extracted.tsv"]
            assert not {"accepted", "verdict", "proof", "checks", "gate"} & data.keys()
            parts.append(data["content"])
            assert start < data["nextOffset"] <= start+64
            start = data["nextOffset"]
            if data["eof"]:
                break
        assert len(parts) > 1 and "".join(parts).encode() == expected
        assert not list((directory / "runs").iterdir())
        client.sequence += 1
        client.send({"id": client.sequence, "method": "tools/call",
                     "params": {"name": "project_open", "arguments": {"project": "forbidden"}}})
        response = json.loads(client.output.get(timeout=15))
        assert response["id"] == client.sequence
        assert "error" in response or response["result"]["isError"]
    print("Single-tool baseline isolated. Paged independent native read matches proof.", digest)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(dir=ROOT/".work", prefix="minimal-") as directory:
        run(Path(directory))
