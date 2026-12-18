#!/usr/bin/env python3
"""Exercise concurrent real SDK responses and unique IDs on one STDIO pipe."""
import argparse
from collections import Counter
import json
import math
from pathlib import Path
import tempfile
import time

from protocol_test import Client, ROOT
from verify_store import inspect_store


def run(root, rounds):
    project = "pipelined"
    observed = Counter()
    with Client(root) as c:
        limit = c.call("engine_capabilities")["maxInFlight"]
        assert 4 <= limit <= 64
        c.call("project_open",project=project)
        result = c.call("thermal_create",project=project,idempotencyKey="unit",name="unit",
                        ambientK=300,limitK=330,nodes=[dict(id="die",sinkKPerW=2,powerW=3)],links=[])
        pub = result["publication"]
        rev, proof = pub["revision"], pub["proof"]
        calls = [
            ("project_state",{},lambda data: data["head"]["revision"] == rev),
            ("design_inspect",{},lambda data: math.isclose(data["temperatureK"]["die"],306.0,abs_tol=1e-8,rel_tol=0)),
            ("project_context",dict(budgetBytes=4096),lambda data: data["proof"] == proof and data["accepted"]),
            ("project_query",dict(operation="history"),lambda data: len(data) == 1 and data[0] == pub),
            ("evidence_read",dict(hash=proof,format="summary"),lambda data: data["revision"] == rev and data["accepted"]),
            ("task_status",{},lambda data: data == []),
            ("project_state",{"extra":False},None),
            ("project_query",dict(operation="counts"),lambda data: data["thermal-node"] == 1)
        ]
        def batch(index,size,overload=False):
            expected = {}
            rows = []
            for n in range(size):
                ident = 100000+index*1000+n//2
                if n%2:
                    ident = str(ident)
                name,params,validate = calls[2 if overload else (n+index)%len(calls)]
                expected[ident] = (name,validate)
                row = dict(jsonrpc="2.0",id=ident,method="tools/call",
                           params=dict(name=name,arguments=dict(project=project,**params)))
                rows.append(json.dumps(row,separators=(",",":"))+"\n")
            c.p.stdin.write("".join(rows))
            c.p.stdin.flush()
            received = set()
            until = time.monotonic()+120
            while expected:
                line = c.output.get(timeout=max(0.01,until-time.monotonic()))
                assert line is not None, "STDIO closed while responses were still pending"
                response = json.loads(line)
                assert response["jsonrpc"] == "2.0" and response["id"] in expected, response
                ident = response["id"]
                assert ident not in received
                received.add(ident)
                name,validate = expected.pop(ident)
                if "error" in response:
                    assert overload and response["error"]["code"] == -32000, response
                    observed["busy"] += 1
                    continue
                reply = response["result"]
                content = reply["structuredContent"]
                assert json.loads(reply["content"][0]["text"]) == content
                if validate is None:
                    assert reply["isError"] and not content["ok"] and content["error"]["code"] == "INVALID_INPUT"
                    observed["validation"] += 1
                else:
                    assert not reply["isError"] and content["ok"] and validate(content["data"]), (name,reply)
                    observed["data"] += 1
            assert len(received) == size
        for index in range(rounds):
            batch(index,min(16,limit))
        batch(rounds,limit*4,overload=True)
        batch(rounds+1,limit)
        assert sum(observed.values()) == rounds*min(16,limit)+5*limit
        assert c.rpc("ping",{}) == {}
        assert c.call("project_state",project=project)["head"]["sequence"] == 1
    assert c.output.get(timeout=5) is None, "unrequested or duplicate response after final RPC"
    log = (root/"client.stderr.log").read_text()
    for failure in ("Failed to enqueue", "onErrorDropped", "Sinks$EmissionException","Error processing inbound"):
        assert failure not in log, log[-1000:]
    audit = inspect_store(root,"STANDARD")
    assert audit["proofs"] == audit["revisions"] == 1
    print(json.dumps(dict(window=limit,requests=sum(observed.values()),responses=observed,
                          auditTip=audit["auditTip"]),sort_keys=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace",type=Path)
    parser.add_argument("--rounds",type=int,default=64)
    args = parser.parse_args()
    if not 1 <= args.rounds <= 1000 or not __debug__:
        parser.error("Use normal Python with 1..1000 rounds")
    if args.workspace:
        run(args.workspace.resolve(),args.rounds)
    else:
        with tempfile.TemporaryDirectory(dir=ROOT/".work",prefix="pipeline-") as directory:
            run(Path(directory),args.rounds)
