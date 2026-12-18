#!/usr/bin/env python3
"""Measure a real, persistent SDK connection, verified replies and server RSS on macOS/Linux."""
from __future__ import annotations

import argparse
import collections
import hashlib
import json
import math
from pathlib import Path
import platform
import shutil
import statistics
import subprocess
import sys
import threading
import time

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/"scripts"))
from protocol_test import Client  # noqa: E402
from verify_store import inspect_store  # noqa: E402


class Rss:
    """One PID, in KiB. No child process, client, system or account telemetry."""
    def __init__(self,pid):
        self.pid = pid
        self.stop = threading.Event()
        self.samples = []
        self.failure = None
        self.ps = shutil.which("ps")
        if not self.ps or platform.system() not in ("Linux","Darwin"):
            raise SystemExit("This benchmark requires ps with KiB RSS on Linux or macOS")
        self.thread = threading.Thread(target=self.worker,daemon=True)

    def sample(self):
        value = int(subprocess.check_output([self.ps,"-p",str(self.pid),"-o","rss="],timeout=5).strip())
        assert value > 0
        self.samples.append(value)

    def worker(self):
        try:
            while not self.stop.wait(0.20):
                self.sample()
        except Exception as exc:
            self.failure = exc

    def __enter__(self):
        self.sample()
        self.thread.start()
        return self

    def __exit__(self,typ,value,trace):
        self.stop.set()
        self.thread.join(timeout=10)
        if typ is None:
            if self.failure:
                raise self.failure
            self.sample()
            assert not self.thread.is_alive() and self.samples


def percentile(values, p):
    return sorted(values)[math.ceil(p*len(values))-1]


def canonical(value):
    return json.dumps(value,ensure_ascii=False,sort_keys=True,separators=(",",":")).encode()


def run(area, repeats, warmup):
    start = time.perf_counter_ns()
    work = area/"state"
    limits = area/"limits.json"
    limits.write_bytes(canonical(dict(cpus=1, memoryMiB=768, diskMiB=512, processes=6, taskSeconds=180,
                                      processSeconds=90)))
    project = "performance"
    with Client(work, ["--limits",str(limits),"--minimum-publish-mode","STANDARD"]) as c:
        connected = time.perf_counter_ns()
        info = c.call("engine_capabilities")
        c.call("project_open",project=project)
        result = c.call("design_create",project=project,name="adder",gate="FULL_ADDER",hierarchical=True,
                        idempotencyKey="baseline",mode="STANDARD")
        publication = result["publication"]
        assert result["verification"]["accepted"]
        revision, proof = publication["revision"], publication["proof"]
        operations = [
            ("project_state",{},lambda data: data["head"]["revision"] == revision and data["verification"]["proof"] == proof),
            ("project_query",dict(operation="counts"),lambda data: data["cell-instance"] == 5 and data["subcell"] == 2),
            ("design_inspect",dict(limit=4),lambda data: data["revision"] == revision and len(data["instances"]) == 4),
            ("evidence_read",dict(hash=proof,format="summary"),lambda data: data["accepted"] and data["revision"] == revision),
            ("memory_query",dict(text="simulation",limit=4),lambda data: data and data[0]["provenance"] == proof),
            ("project_context",dict(budgetBytes=4096),lambda data: data["accepted"] and data["contextBytes"] <= 4096
                and data["proof"] == proof and set(data["statuses"].values()) == {"PASS"})
        ]
        fingerprints = {}
        durations = collections.defaultdict(list)
        sizes = {}
        def request(index,record):
            for i in range(len(operations)):
                name,params,valid = operations[(i+index)%len(operations)]
                before = time.perf_counter_ns()
                value = c.call(name,project=project,**params)
                elapsed = time.perf_counter_ns()-before
                assert valid(value), name
                payload = canonical(value)
                fingerprint = hashlib.sha256(payload).hexdigest()
                assert fingerprint == fingerprints.setdefault(name,fingerprint), f"nonrepeatable response from {name}"
                sizes[name] = len(payload)
                if record:
                    durations[name].append(elapsed/1e6)
        for iteration in range(warmup):
            request(iteration,False)
        with Rss(c.p.pid) as resident:
            begin = time.perf_counter_ns()
            for iteration in range(repeats):
                request(iteration,True)
            seconds = (time.perf_counter_ns()-begin)/1e9
        assert c.call("project_state",project=project)["head"]["sequence"] == 1
        assert not list((work/"runs").iterdir())
    assert c.output.get(timeout=5) is None, "additional response at EOF"
    diagnostics = (work/"client.stderr.log").read_text()
    for message in ("Failed to enqueue", "onErrorDropped", "Sinks$EmissionException","Error processing inbound"):
        assert message not in diagnostics, diagnostics[-1000:]
    audit = inspect_store(work,"STANDARD")
    assert audit["proofs"] == audit["accepted"] == audit["revisions"] == 1
    assert audit["heads"][project] == revision
    measured = {}
    for name,values in durations.items():
        assert len(values) == repeats
        measured[name] = dict(dataBytes=sizes[name],p50Ms=round(percentile(values,.50),3),
                              p95Ms=round(percentile(values,.95),3),p99Ms=round(percentile(values,.99),3),
                              maxMs=round(max(values),3),sumMs=round(sum(values),3))
    count = repeats*len(operations)
    report = dict(platform=platform.system(),machine=platform.machine(),protocol=c.info["protocolVersion"],
                  sdkServer=c.info["serverInfo"], limits=info["limits"],revision=revision,
                  heapMiB=512,serverOnlyRssKiB=dict(samples=len(resident.samples),first=resident.samples[0],
                  median=statistics.median(resident.samples),maximum=max(resident.samples),last=resident.samples[-1]),
                  warmupPerTool=warmup,observationsPerTool=repeats,tools=measured,verifiedCalls=count,
                  durationSeconds=round(seconds,6),callsPerSecond=round(count/seconds,3),
                  startAndDiscoveryMs=round((connected-start)/1e6,3),auditTip=audit["auditTip"])
    (area/"samples.json").write_bytes(canonical(dict(latencyMs=durations,serverRssKiB=resident.samples)))
    (area/"report.json").write_bytes(canonical(report))
    print(json.dumps(report,indent=2,sort_keys=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out",type=Path,required=True)
    parser.add_argument("--repeats",type=int,default=200)
    parser.add_argument("--warmup",type=int,default=20)
    options = parser.parse_args()
    target = options.out.resolve()
    if not __debug__ or not 1 <= options.warmup <= 100 or not 10 <= options.repeats <= 5000:
        parser.error("Use normal Python with 1..100 warmup cycles and 10..5000 measured cycles")
    if (ROOT/".work").is_symlink() or ROOT/".work" not in target.parents or target.exists():
        parser.error("Use a new private directory inside .work")
    target.mkdir(mode=0o700,parents=True,exist_ok=False)
    run(target,options.repeats,options.warmup)
