#!/usr/bin/env python3
"""Create private native holdouts, establish D references, evaluate mandatory verdicts and score blinded trials."""
from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import random
import secrets
import shutil
import sys
import time
import tempfile

from control_oracle import check, expected, solve

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
from protocol_test import Client  # noqa: E402
from verify_store import inspect_store  # noqa: E402

SIGNATURES = (("INV", "BUFFER"), ("AND2", "OR2", "NAND2", "NOR2", "XOR2", "XNOR2"))
GATES = sum(SIGNATURES, ())
FUNCTIONAL = {"truth", "simulation", "equivalence"}
BASE = FUNCTIONAL | {"structure", "erc", "reopen", "schematic-drc"}
FORMAT = "eh-blind-1"


def canonical(value):
    return json.dumps(value, separators=(",", ":"), sort_keys=True, ensure_ascii=True).encode("ascii")


def sha(data):
    return hashlib.sha256(data).hexdigest()


def save(path, data):
    fd, filename = tempfile.mkstemp(suffix=".partial", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(canonical(data))
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(filename, path)
    finally:
        Path(filename).unlink(missing_ok=True)


def load(path):
    check(not path.is_symlink() and path.is_file() and path.stat().st_size <= 4 << 20, "invalid manifest path")
    data = path.read_bytes()
    item = json.loads(data)
    check(canonical(item) == data, "manifest must have canonical form")
    return item


def area(path):
    work = ROOT / ".work"
    check(not work.is_symlink() and work in path.resolve().parents and not path.is_symlink(), "use a private path below .work")
    return path.resolve()


def plan(seed, pairs):
    rng = random.Random(int.from_bytes(seed, "big"))
    cases = []
    for index in range(pairs):
        target = GATES[index % len(GATES)]
        family = next(g for g in SIGNATURES if target in g)
        wrong = rng.choice([g for g in family if g != target])
        for actual in (target, wrong):
            identifier = "c" + rng.getrandbits(80).to_bytes(10, "big").hex()
            cases.append(dict(id=identifier, gate=target, actual=actual, nWidth=rng.randint(3, 10),
                              pWidth=rng.randint(3, 10), hierarchical=bool(rng.getrandbits(1))))
    rng.shuffle(cases)
    return cases


def prepare(root, pairs, seedfile):
    check(1 <= pairs <= 128, "choose 1 to 128 positive/negative pairs")
    root.mkdir(mode=0o700, parents=True, exist_ok=False)
    private, pack = root / "private", root / "blind"
    private.mkdir(mode=0o700)
    pack.mkdir(mode=0o700)
    source = private / "seed.key"
    if seedfile:
        file = area(seedfile)
        check(file.stat().st_size == 32 and file.is_file(), "expected a private 32 byte seed")
        seed = file.read_bytes()
    else:
        seed = secrets.token_bytes(32)
    with os.fdopen(os.open(source, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "wb") as stream:
        stream.write(seed)
    save(private / "plan.json", plan(seed, pairs))
    resume(root)


def resume(root):
    private, pack = root / "private", root / "blind"
    seed = (private / "seed.key").read_bytes()
    cases = load(private / "plan.json")
    check(cases == plan(seed, len(cases)//2), "holdout plan changed")
    remaining = set()
    tasks = []
    with Client(private / "generator") as c:
        for index, case in enumerate(cases, 1):
            ident = case["id"]
            c.call("project_open", project=ident)
            design = c.call("design_create", project=ident, idempotencyKey="source", gate=case["actual"],
                            name="top"+ident[1:13], nWidth=case["nWidth"], pWidth=case["pWidth"],
                            hierarchical=case["hierarchical"], mode="STANDARD")
            check(design["verification"]["accepted"], "unverified generator fixture")
            native = json.loads(c.artifact(ident, design["publication"]["proof"]))["inputs"]["design.jelib"]
            check(native not in remaining, "duplicate native input")
            remaining.add(native)
            filename = ident + ".jelib"
            target = pack / filename
            raw = c.artifact(ident, native)
            if not target.exists():
                target.write_bytes(raw)
            check(not target.is_symlink() and target.read_bytes() == raw, "fixture changed")
            tasks.append(dict(id=ident, gate=case["gate"], file=filename, sha256=native))
            print("Created native case", index, "of", len(cases), flush=True)

    # Read each file again in a separate JVM and evaluate the actual switches without the Kotlin truth table.
    labels = {}
    with Client(private / "reference", ["--minimal"]) as c:
        check(set(c.tools) == {"electric_read"}, "group B adapter leaked other operations")
        for index, (case, item) in enumerate(zip(cases, tasks), 1):
            target = c.work / "imports" / item["file"]
            if not target.exists():
                shutil.copyfile(pack / item["file"], target)
            value = c.call("electric_read", file=item["file"], sha256=item["sha256"], length=16384)
            check(value["eof"] and sha(value["content"].encode()) == value["hash"], "incomplete native read")
            actual = solve(value["content"])
            check(actual == expected(case["actual"]), "reference disagrees with generator")
            labels[item["id"]] = dict(verdict="PASS" if actual == expected(case["gate"]) else "FAIL",
                                      output=actual, hierarchy=case["hierarchical"], extracted=value["hash"])
            print("Independently solved case", index, "of", len(cases), flush=True)

    distribution = Counter(v["verdict"] for v in labels.values())
    check(distribution["PASS"] == distribution["FAIL"] == len(cases)//2, "wrong case balance")
    manifest = dict(format=FORMAT, cases=tasks, commitment=sha(seed+canonical(labels)))
    save(private / "labels.json", labels)
    save(pack / "manifest.json", manifest)
    print("D references complete", len(cases), "manifest SHA-256", sha(canonical(manifest)), flush=True)


def open_set(root):
    private, pack = root / "private", root / "blind"
    manifest, labels = load(pack / "manifest.json"), load(private / "labels.json")
    seed = (private / "seed.key").read_bytes()
    check(manifest["format"] == FORMAT and sha(seed+canonical(labels)) == manifest["commitment"], "unsealed answers")
    cases = manifest["cases"]
    check(len(seed) == 32 and 2 <= len(cases) <= 256, "invalid challenge set")
    check(len(cases) == len(labels) and set(labels) == {c["id"] for c in cases}, "case inventory mismatch")
    original = plan(seed,len(cases)//2)
    check([(c["id"],c["gate"]) for c in cases] == [(c["id"],c["gate"]) for c in original],
          "blind case assignment changed")
    for item in cases:
        check(item["file"] == item["id"]+".jelib" and item["id"].isalnum(), "unexpected case filename")
        file = pack / item["file"]
        check(not file.is_symlink() and file.stat().st_size <= 4 << 20 and sha(file.read_bytes()) == item["sha256"],
              "corrupt native challenge")
    return manifest, labels


def classify(root):
    """Engineering-only track. This is not a model trial in group C."""
    manifest, labels = open_set(root)
    work = root / "private" / "classify"
    records = []
    tally = Counter()
    unexpected = false_pass = 0
    with Client(work, ["--minimum-publish-mode", "STANDARD"]) as c:
        for index, case in enumerate(manifest["cases"], 1):
            project, filename = case["id"], case["file"]
            label = labels[project]
            target = work / "imports" / filename
            if not target.exists():
                shutil.copyfile(root / "blind" / filename, target)
            c.call("project_open", project=project)
            begin = time.monotonic()
            response = c.rpc("tools/call", {"name": "design_import", "arguments": dict(project=project,
                idempotencyKey="evaluation", file=filename, sha256=case["sha256"], gate=case["gate"], mode="STANDARD")})
            elapsed = time.monotonic() - begin
            body = response["structuredContent"]
            if body["ok"]:
                proof_id = body["data"]["publication"]["proof"]
            else:
                check(body["error"]["code"] == "VERIFICATION_FAILED", "technical error instead of a verdict")
                proof_id = body["error"]["details"]["proof"]
            proof = json.loads(c.artifact(project, proof_id))
            check(proof["inputs"]["design.jelib"] == case["sha256"] and
                  proof["inputs"]["extracted.tsv"] == label["extracted"], "wrong input or native extraction")
            required = BASE | ({"hierarchy"} if label["hierarchy"] else set())
            check(proof["policy"]["mode"] == "STANDARD" and sorted(required) == proof["policy"]["required"],
                  "mandatory policy changed")
            observed = {v["name"]: v["status"] for v in proof["checks"]}
            for name in sorted(required):
                answer = label["verdict"] if name in FUNCTIONAL else "PASS"
                tally[answer] += 1
                unexpected += int(answer != observed[name])
                false_pass += int(answer == "FAIL" and observed[name] == "PASS")
            state = c.call("project_state", project=project)["head"]
            verdict = "PASS" if body["ok"] else "FAIL"
            check(state["sequence"] == int(body["ok"]), "independent publication state mismatch")
            records.append(dict(id=project, verdict=verdict, proof=proof_id, checks=observed, seconds=elapsed))
            print("Classified native case", index, "of", len(manifest["cases"]), flush=True)
    stats = inspect_store(work, "STANDARD")
    check(stats["proofs"] == len(records), "missing evidence")
    failures = sum(rec["verdict"] != labels[rec["id"]]["verdict"] for rec in records)
    spurious = sum(rec["verdict"] == "PASS" and labels[rec["id"]]["verdict"] == "FAIL" for rec in records)
    summary = dict(manifest=sha(canonical(manifest)), cases=len(records), classificationErrors=failures, falsePass=spurious,
                   required=sum(tally.values()), outcomes=dict(tally), unexpectedChecks=unexpected, falsePassChecks=false_pass,
                   storedProofs=stats["proofs"], objects=stats["objects"], auditTip=stats["auditTip"])
    save(root / "private" / "results.json", dict(summary=summary, records=records))
    print(json.dumps(summary, sort_keys=True), flush=True)
    check(failures == unexpected == false_pass == spurious == 0, "classification mismatch")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    steps = parser.add_subparsers(dest="step", required=True)
    for step in ("prepare", "resume", "classify"):
        sub = steps.add_parser(step)
        sub.add_argument("--vault", type=Path, required=True)
        if step == "prepare":
            sub.add_argument("--pairs", type=int, default=12)
            sub.add_argument("--seed-file", type=Path)
    opt = parser.parse_args()
    check(__debug__, "run without Python optimization")
    root = area(opt.vault)
    if opt.step == "prepare":
        prepare(root, opt.pairs, opt.seed_file)
    elif opt.step == "resume":
        resume(root)
    else:
        classify(root)


if __name__ == "__main__":
    main()
