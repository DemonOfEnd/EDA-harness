#!/usr/bin/env python3
"""Read long histories and independent verification runs via real MCP pages."""
import json
from pathlib import Path
import tempfile

from protocol_test import Client, ROOT
from verify_store import inspect_store


def run(work):
    project = "longrun"
    publications = []
    with Client(work) as c:
        for name in (project, "other"):
            c.call("project_open", project=name)
        first = c.call("thermal_create", project=project, idempotencyKey="start", name="demo",
                       ambientK=300, limitK=350, nodes=[dict(id="die", powerW=1, sinkKPerW=8)],
                       links=[])["publication"]
        publications.append(first)
        proofs = {first["proof"]}
        for mode in ("QUICK", "RESEARCH", "SIGN_OFF"):
            proof = c.call("verify", project=project, mode=mode)
            assert proof["accepted"]
            proofs.add(proof["proof"])
        assert len(proofs) == 4
        selected = c.call("project_query", project=project, operation="proofs", limit=1)
        assert selected["revision"] == first["revision"] and selected["publicationProof"] == first["proof"]
        assert selected["nextBefore"] == selected["entries"][0]["proof"]
        error = c.call("thermal_patch", project=project, base=first["revision"], powers=[dict(id="die", powerW=10)],
                       idempotencyKey="hot", error="VERIFICATION_FAILED")
        rejected = error["details"]["proof"]
        detail = c.call("project_context", project=project, proof=rejected, budgetBytes=512, error="RESOURCE_LIMIT")["details"]
        assert not detail["accepted"] and detail["proof"] == rejected
        assert detail["statuses"]["temperature-limit"] == "FAIL" and detail["budgetBytes"] == 512
        detached = c.call("project_query", **detail["review"])
        assert detached["revision"] == detail["revision"] and "publicationProof" not in detached
        assert detached["entries"][0]["proof"] == rejected and not detached["entries"][0]["accepted"]
        assert detached["entries"][0]["statuses"] == detail["statuses"]
        assert detached["entries"][0]["findings"] > 0
        for seq in range(2, 106):
            pub = c.call("thermal_patch", project=project, base=publications[-1]["revision"],
                         idempotencyKey=f"edit-{seq}", powers=[dict(id="die", powerW=1+seq/100)])["publication"]
            assert pub["sequence"] == seq
            publications.append(pub)
    with Client(work, ["--read-only"]) as c:
        def query(operation, **args):
            return c.call("project_query", project=project, operation=operation, **args)

        page = selected
        entries = list(selected["entries"])
        while "nextBefore" in page:
            page = query("proofs", before=page["nextBefore"], limit=2)
            assert page["revision"] == first["revision"] and 1 <= len(page["entries"]) <= 2
            entries.extend(page["entries"])
            assert len(entries) <= len(proofs)
        assert len(entries) == len(proofs) and {e["proof"] for e in entries} == proofs
        assert entries == sorted(entries, key=lambda e: (-e["createdAtMs"], e["proof"]))
        for entry in entries:
            ev = json.loads(c.artifact(project, entry["proof"]))
            assert entry["statuses"] == {check["name"]: check["status"] for check in ev["checks"]}
            assert entry["accepted"] and entry["mode"] == ev["policy"]["mode"]
            assert entry["policyHash"] == ev["policyHash"] and entry["createdAtMs"] > 0
            assert entry["findings"] == sum(len(check["findings"]) for check in ev["checks"])
        assert query("proofs", rejectedOnly=True, revision=first["revision"])["entries"] == []
        assert query("proofs")["revision"] == publications[-1]["revision"]
        assert query("history", limit=100) == publications[::-1][:100]
        history = []
        args = {}
        while True:
            batch = query("history", limit=23, **args)
            if not batch:
                break
            history.extend(batch)
            assert len(history) <= len(publications)
            args = dict(before=batch[-1]["revision"])
        assert history == publications[::-1]
        for op, digest in (("history", first["revision"]), ("proofs", first["proof"])):
            c.call("project_query", project="other", operation=op, before=digest, error="NOT_FOUND")
            query(op, before="0"*64, error="NOT_FOUND")
            query(op, before="bad", error="INVALID_INPUT")
            query(op, limit=101, error="INVALID_INPUT")
        query("proofs", before=first["proof"], revision=publications[-1]["revision"], error="NOT_FOUND")
        query("proofs", before=first["proof"], rejectedOnly=True, error="NOT_FOUND")
        query("proofs", rejectedOnly="yes", error="INVALID_INPUT")
        query("history", revision=first["revision"], error="INVALID_INPUT")
        query("history", rejectedOnly=True, error="INVALID_INPUT")
        query("history", before=detail["revision"], error="NOT_FOUND")
        query("counts", before=first["revision"], error="INVALID_INPUT")
    data = inspect_store(work, "STANDARD")
    assert data["revisions"] == 105 and data["proofs"] == 109 and data["rejected"] == 1
    print("MCP pages verified across a restart and HEAD change. 105 publications, 109 proofs, 1 detached rejection.")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(dir=ROOT / ".work", prefix="history-") as directory:
        run(Path(directory))
