#!/usr/bin/env python3
"""Unit-only control protocol fixtures. No outputs from these fixtures are engineering measurements."""
import copy
import unittest

from control_oracle import solve
from controls import plan, canonical, sha
from groups import BRIEF, GROUPS, SCHEMA, grade, probability


class ContractTest(unittest.TestCase):
    def setUp(self):
        manifest = {"cases": [{"id": name} for name in ("one", "two")]}
        key = {"one": {"verdict": "PASS"}, "two": {"verdict": "FAIL"}}
        protocol = dict(schema=SCHEMA, groups=GROUPS, manifest=sha(canonical(manifest)), prompt=sha(BRIEF.encode()),
                        model="unit-test", limits={"wallMs": 100, "toolCalls": 4, "contextBytes": 1024})
        self.args = (protocol, manifest, key)
        self.ledgers = {g: dict(group=g, profile=profile, plan=copy.deepcopy(protocol), records=[
            dict(id=name, session=g+"-"+name, verdict="PASS", toolCalls=1, wallMs=10, contextBytes=120, tokens=None)
            for name in key]) for g, profile in GROUPS.items()}

    def test_paired_statistics_and_missing_usage(self):
        self.ledgers["C"]["records"][1]["verdict"] = "FAIL"
        data = grade(*self.args, self.ledgers)
        self.assertEqual(1, data["paired"]["C_vs_B"]["wins"])
        self.assertFalse(data["tokensAvailable"])
        self.assertNotIn("observedTokenReductionPct", data["paired"]["C_vs_A"])
        self.assertEqual(1, data["groups"]["A"]["falsePass"])
        self.assertEqual(0.03125, probability(6,0))
        for ledger in self.ledgers.values():
            for record in ledger["records"]:
                record["tokens"] = 20
        self.ledgers["C"]["records"][0]["tokens"] = 10
        self.assertEqual(25.0, grade(*self.args, self.ledgers)["paired"]["C_vs_A"]["observedTokenReductionPct"])
        self.ledgers["A"]["records"][0]["tokens"] = None
        self.assertFalse(grade(*self.args,self.ledgers)["tokensAvailable"])

    def test_different_model_reused_session_missing_case_and_overrun(self):
        for mutate in (lambda x: x["A"]["plan"].update(model="other"),
                       lambda x: x["C"]["records"][0].update(session="B-two"),
                       lambda x: x["C"]["records"].pop(),
                       lambda x: x["B"]["plan"]["limits"].update(wallMs=101),
                       lambda x: x["C"]["records"][1].update(tokens=0)):
            values = copy.deepcopy(self.ledgers)
            mutate(values)
            with self.assertRaises(ValueError):
                grade(*self.args,values)
        self.ledgers["A"]["records"][0]["wallMs"] = 101
        self.assertEqual(0,grade(*self.args,self.ledgers)["groups"]["A"]["correct"])

    def test_oracle_and_contended_rails(self):
        inverter = "cell\tt\nmos\tm1\tP\tA\tVDD\tY\t6\t2\nmos\tm2\tN\tA\tGND\tY\t3\t2\n"
        inverter += "port\tA\tIN\nport\tY\tOUT\nport\tVDD\tPWR\nport\tGND\tGND\n"
        self.assertEqual(["1","0"], solve(inverter))
        with self.assertRaises(ValueError):
            solve(inverter.replace("N\tA","N\tVDD"))
        with self.assertRaises(ValueError):
            solve(inverter.replace("N\tA","N\tGND"))

    def test_deterministic_separation(self):
        sample = plan(bytes(32),16)
        self.assertEqual(sample,plan(bytes(32),16))
        self.assertNotEqual(sample,plan(bytes([1])*32,16))
        self.assertEqual(len(sample),len({c["id"] for c in sample}))
        self.assertEqual(16,sum(c["actual"] == c["gate"] for c in sample))


if __name__ == "__main__":
    unittest.main()
