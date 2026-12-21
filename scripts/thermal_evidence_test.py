#!/usr/bin/env python3
"""Replay real thermal measurements and exercise inconsistent, internally hashed evidence copies."""
import argparse
import contextlib
import copy
from decimal import Decimal
import itertools
from pathlib import Path
import random
import sqlite3
import tempfile

from protocol_test import Client, ROOT
import verify_store as verifier


def create(work):
    with Client(work, ["--electric", str(work / "absent.jar")]) as c:
        c.call("project_open", project="chip")
        start = c.call("thermal_create", project="chip", name="circuit", ambientK=300, limitK=340,
                       nodes=[dict(id="die", powerW=2), dict(id="case", powerW=1, sinkKPerW=8)],
                       links=[dict(a="die", b="case", resistanceKPerW=4)], idempotencyKey="open")
        assert start["verification"]["accepted"]
        assert c.call("verify", project="chip", mode="QUICK")["accepted"]
        hot = c.call("verify", project="chip", mode="SIGN_OFF")
        assert not hot["accepted"] and hot["checks"]["hot-corner"]["status"] == "FAIL"
        assert hot["checks"]["hot-corner"]["measurements"]["peak"]["value"] == 343.72

        # Exact threshold, two components, one with zero generation.
        c.call("project_open", project="tied")
        tied = c.call("thermal_create", project="tied", name="tied", ambientK=300, limitK=310,
                      nodes=[dict(id="a", powerW=2, sinkKPerW=5), dict(id="b", powerW=0, sinkKPerW=8)],
                      links=[], idempotencyKey="limit")
        assert tied["verification"]["accepted"]
        rng = random.Random(30549)
        nodes = [dict(id=f"node{i:02}", powerW=rng.random()) for i in range(64)]
        for node in nodes[::5]:
            node["sinkKPerW"] = 1+rng.random()
        tree = [(i, i+1) for i in range(63)]
        extras = [x for x in itertools.combinations(range(64), 2) if x not in tree]
        edges = tree + rng.sample(extras, 512-len(tree))
        links = [dict(a=nodes[b]["id"], b=nodes[a]["id"], resistanceKPerW=10**rng.uniform(-2,3))
                 for a, b in edges]
        c.call("project_open", project="mesh")
        mesh = c.call("thermal_create", project="mesh", name="large", ambientK=299.5, limitK=500,
                      nodes=nodes[::-1], links=links, idempotencyKey="mesh", mode="RESEARCH")
        assert mesh["verification"]["accepted"]


def verify(work):
    before = verifier.inspect_store(work, "STANDARD")
    assert before["proofs"] == 5 and before["accepted"] == 4 and before["rejected"] == 1, before
    assert before.get("thermalBalances") == 5 and before.get("thermalReferences") == 4, before
    assert before.get("thermalCorners") == 2, before
    with contextlib.closing(sqlite3.connect((work / "harness.sqlite").as_uri()+"?mode=ro", uri=True)) as db:
        inspector = verifier.Inspector(work, db)
        evidence = inspector.read(db.execute("SELECT hash FROM proofs WHERE mode='SIGN_OFF'").fetchone()[0])
        attempts = 0

        def reject(change):
            nonlocal attempts
            ev = copy.deepcopy(evidence)
            checks = {c["name"]: c for c in ev["checks"]}
            replaces = {}

            def alter(check, update):
                artifact, = checks[check]["artifacts"]
                obj = inspector.read(artifact["blob"]["hash"])
                update(obj)
                h = verifier.digest(obj)
                assert h != artifact["blob"]["hash"]
                replaces[h] = verifier.encode(obj).encode()
                artifact["blob"] = dict(hash=h, bytes=len(replaces[h]))

            change(checks, alter)
            try:
                verifier.audit_thermal(ev, lambda h: replaces[h] if h in replaces else inspector.raw(h))
            except ValueError:
                attempts += 1
            else:
                raise AssertionError(f"Undetected alteration {attempts + 1}")

        reject(lambda cs, _: cs["temperature-limit"]["measurements"]["peak"].update(unit="C"))
        reject(lambda cs, _: cs["power-balance"]["configuration"].update(absoluteBalanceW=1))
        reject(lambda cs, _: cs["model"].update(engine="other"))
        reject(lambda cs, _: cs["reference-solve"]["measurements"]["maxDifference"].update(value=1))
        reject(lambda cs, _: cs["hot-corner"].update(status="PASS", findings=[]))
        reject(lambda cs, _: cs["temperature-limit"]["measurements"]["margin"].update(value=False))
        reject(lambda _, edit: edit("reference-solve", lambda v: v["temperatureK"].update(die=330)))
        reject(lambda _, edit: edit("hot-corner", lambda v: v["temperatureK"].update(case=300)))
        reject(lambda _, edit: edit("temperature-limit", lambda v: v["temperatureK"].update(case=323)))
        reject(lambda _, edit: edit("power-balance", lambda v: v.update(inputW=99)))
        reject(lambda _, edit: edit("model", lambda v: v.update(limitK=999)))

        def forged_corner(cs, edit):
            edit("hot-corner", lambda v: v["temperatureK"].update(die=333, case=322))
            corner = cs["hot-corner"]
            corner.update(status="PASS", findings=[], observation="Peak 333.0 K at die, limit 340.0 K")
            corner["measurements"]["peak"]["value"] = 333
            corner["measurements"]["margin"]["value"] = 7

        def forged_balance(cs, edit):
            edit("power-balance", lambda v: v.update(netResidualW=Decimal("1e-10")))
            cs["power-balance"]["measurements"]["netResidualW"]["value"] = Decimal("1e-10")

        reject(forged_corner)
        reject(forged_balance)
        reject(lambda cs, _: cs["reference-solve"].update(observation="No reference result"))
        reject(lambda cs, _: cs["power-balance"].update(observation="All residuals up to 1 W are acceptable"))
        reject(lambda cs, _: cs["model"].update(observation="Room temperature is 50 C"))
        reject(lambda cs, _: cs["temperature-limit"].update(observation="Peak 332.0 K at case, limit 340.0 K"))

        def forged_reference(cs, edit):
            victim = Decimal("323.9999995")
            delta = 324 - float(victim)
            edit("reference-solve", lambda v: v["temperatureK"].update(case=victim))
            check = cs["reference-solve"]
            check["measurements"]["maxDifference"]["value"] = Decimal(str(delta))
            check["observation"] = f"DECIMAL128 reference maximum difference {delta} K, reference peak 332.0 K"

        reject(forged_reference)
        assert attempts == 18
    assert verifier.inspect_store(work, "STANDARD") == before
    print(f"Thermal replay verified 5 balances, 4 references, 2 corners and rejected {attempts} alterations.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work", type=Path)
    args = parser.parse_args()
    if args.work:
        work = args.work.resolve()
        if not (work / "harness.sqlite").exists():
            create(work)
        verify(work)
    else:
        with tempfile.TemporaryDirectory(dir=ROOT/".work", prefix="heat-replay-") as directory:
            create(Path(directory))
            verify(Path(directory))
