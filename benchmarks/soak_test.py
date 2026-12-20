#!/usr/bin/env python3
"""Real MCP smoke test for the mixed endurance profile, input binding, independent log and store audit."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class EnduranceTest(unittest.TestCase):
    def run_job(self, script, *args, success=True):
        cmd = [sys.executable, "-B", str(ROOT / "benchmarks" / script), "--dir", str(self.directory),
               "--seconds", "125", *args]
        result = subprocess.run(cmd, cwd=ROOT, text=True, capture_output=True, timeout=600)
        self.assertEqual(success, result.returncode == 0, (cmd, result.stderr[-900:]))
        return result

    def test_complete_real_cycle_and_refuse_changed_budgets(self):
        (ROOT / ".work").mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=ROOT/".work", prefix="soak-check-") as folder:
            self.directory = Path(folder)
            self.run_job("soak.py", "--profile", "mixed", "--interval", "10")
            progress = self.directory / "progress.json"
            original = progress.read_bytes()
            audit = json.loads(self.run_job("soak_audit.py").stdout)
            self.assertEqual(set(audit["gates"]), {"MAJORITY", "CMP", "INV", "NAND2", "NOR2", "XOR2", "MUX2", "HALF_ADDER"})
            self.assertGreaterEqual(audit["vectors"], 50)
            self.assertEqual(audit["accepted"], audit["revisions"])
            self.assertEqual(audit["proofs"], audit["accepted"])
            self.assertEqual(audit["outcomes"], {"PASS": audit["revisions"] * 8 + audit["gates"]["CMP"]})
            for args in (("--profile", "mixed", "--interval", "9"), ("--interval", "10")):
                self.run_job("soak.py", *args, success=False)
                self.assertEqual(progress.read_bytes(), original)
            changed = json.loads(original)
            changed["vectors"] -= 1
            progress.write_text(json.dumps(changed))
            self.run_job("soak_audit.py", success=False)
            progress.write_bytes(original)
            self.assertEqual(json.loads(self.run_job("soak_audit.py").stdout), audit)


if __name__ == "__main__":
    unittest.main()
