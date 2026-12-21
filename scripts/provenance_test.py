#!/usr/bin/env python3
"""Traverse every evidence and experiment dependency through paged, project-bound MCP reads."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import tempfile

from protocol_test import Client, ROOT
from tasks_test import wait
from verify_store import inspect_store


def page(c, project, **selector):
    nodes, edges = {}, set()
    offset = 0
    while True:
        response = c.call("project_query", project=project, operation="provenance", limit=11, offset=offset, **selector)
        available = {v["id"] for v in response["vertices"]}
        assert response["root"] in available
        for record in response["vertices"]:
            assert record == nodes.setdefault(record["id"], record)
        for link in response["edges"]:
            key = (link["source"], link["relation"], link["target"])
            assert key not in edges and link["source"] in available and link["target"] in available
            edges.add(key)
        assert response["nextOffset"] == len(edges) > offset
        offset = len(edges)
        if not response["truncated"]:
            assert response["totalEdges"] == offset
            break
    return nodes, edges


def verify(c, project, report):
    data = json.loads(c.artifact(project, report))
    baseline = data["plan"]["baseline"]
    nodes, edges = page(c, project, report=report)
    assert (f"experiment/{report}", "baseline", f"revision/{baseline}") in edges
    assert len([n for n in nodes.values() if n["kind"] == "trial"]) == len(data["trials"])
    for index, trial in enumerate(data["trials"]):
        ref = trial["measurement"]
        proof = ref["proof"]
        tid = f"trial/{report}/{index}"
        assert nodes[tid]["attributes"]["pareto"] == (index in data["pareto"])
        assert nodes[tid]["attributes"]["selected"] == (index == data.get("selected"))
        assert (tid, "supportedBy", f"proof/{proof}") in edges
        assert (f"proof/{proof}", "verifies", "revision/" + ref["revision"]) in edges
        if index == 1:
            source, dependencies = page(c, project, proof=proof)
            evidence = json.loads(c.artifact(project, proof))
            assert (f"proof/{proof}", "applies", "policy/" + evidence["policyHash"]) in dependencies
            assert {v["label"] for v in source.values() if v["kind"] == "check"} == set(evidence["policy"]["required"])
            assert (f"revision/{ref['revision']}", "parent", f"revision/{baseline}") in dependencies
            for check in evidence["checks"]:
                for artifact in check["artifacts"]:
                    assert (f"check/{proof}/{check['name']}", "supportedBy", "blob/" + artifact["blob"]["hash"]) in dependencies
            assert "transformation" in {node["kind"] for node in source.values()}
    _, published = page(c, project, revision=baseline)
    assert any(edge[1] == "publishes" for edge in published)
    c.call("project_query", project=project, operation="provenance", revision=baseline,
           report=report, error="INVALID_INPUT")
    c.call("project_query", project=project, operation="provenance", report=baseline, error="NOT_FOUND")
    c.call("project_query", project="no_access", operation="provenance", report=report, error="NOT_FOUND")
    print(project, report, "verified", len(data["trials"]), "trials", flush=True)


def run(work):
    p = "graph"
    with Client(work) as c:
        c.call("project_open", project=p)
        design = c.call("design_create", project=p, gate="INV", name="cell", idempotencyKey="base")
        rev = design["publication"]["revision"]
        started = c.call("optimize", project=p, revision=rev, candidates=2, seed=10, idempotencyKey="experiment")
        result = wait(c, p, started["id"])["result"]
    with Client(work, ["--read-only"]) as c:
        verify(c, p, result["report"])
        assert c.call("project_state", project=p)["head"]["revision"] == rev
    stats = inspect_store(work)
    assert stats["experimentReports"] == 1 and stats["experimentTrials"] == 2, stats


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path)
    parser.add_argument("--project", action="append")
    opt = parser.parse_args()
    if opt.workspace:
        assert opt.project
        with Client(opt.workspace.resolve(), ["--read-only"]) as client:
            for project in opt.project:
                reports = {t["result"]["report"] for t in client.call("task_status", project=project, limit=20)
                           if t["operation"] in ("experiment_run", "optimize") and t["state"] == "SUCCEEDED"}
                assert reports
                for report in sorted(reports):
                    verify(client, project, report)
    else:
        with tempfile.TemporaryDirectory(dir=ROOT / ".work", prefix="lineage-") as directory:
            run(Path(directory))
