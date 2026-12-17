#!/usr/bin/env python3
"""Read-only, independent verifier for EH-JSON/1, the local CAS, evidence and publication history.

No JVM or integration classes are imported. Run on a stopped workspace or a coherent copy.
This verifies provenance, policy and the existence of positive witnesses. It does not rerun EDA.
"""
from __future__ import annotations

import argparse
import collections
import contextlib
from decimal import Decimal
import hashlib
import json
from pathlib import Path
import re
import sqlite3

HASH = re.compile(r"[a-f0-9]{64}")
MODES = ("QUICK", "STANDARD", "RESEARCH", "SIGN_OFF")
OUTCOMES = {"PASS", "FAIL", "ERROR", "TIMEOUT", "UNSUPPORTED", "NOT_RUN"}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def encode(value, depth=0):
    require(depth <= 64, "excessive JSON depth")
    if isinstance(value, dict):
        order = sorted(value, key=lambda x: x.encode("utf-16-be"))
        return "{" + ",".join(encode(k, depth+1) + ":" + encode(value[k], depth+1) for k in order) + "}"
    if isinstance(value, list):
        return "[" + ",".join(encode(x, depth+1) for x in value) + "]"
    if isinstance(value, Decimal):
        require(value.is_finite() and abs(value.as_tuple().exponent) <= 1024, "invalid decimal")
        if value == 0:
            return "0"
        number = format(value, "f")
        return number.rstrip("0").rstrip(".") if "." in number else number
    return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":"))


def digest(value):
    return hashlib.sha256(encode(value).encode("utf-8")).hexdigest()


def decode(raw):
    obj = json.loads(raw, parse_float=Decimal)
    require(encode(obj).encode() == raw, "noncanonical bytes, duplicate keys or invalid encoding")
    return obj


def policy_for(rev, mode):
    """Deliberately independent of the JVM registry. Unknown contracts fail closed."""
    require(mode in MODES, "mode not registered")
    domain = rev["domain"]
    forms = {v["representation"] for v in rev["artifacts"]}
    names = {v["name"] for v in rev["artifacts"]}
    if domain == "vlsi":
        required = {"structure", "erc", "reopen", "schematic-drc", "truth"}
        rules = dict(allowUnknownLogic=False, contract="eh-cmos-1", manufacturingCertification=False, requireNativeRead=True)
        if mode != "QUICK":
            required.update(("simulation", "equivalence"))
        if mode in ("RESEARCH", "SIGN_OFF"):
            required.update(("area", "transient", "pvt"))
        if mode == "SIGN_OFF":
            required.update(("timing", "properties", "partition-equivalence"))
        if "layout" in forms or "layout.jelib" in names or mode == "SIGN_OFF":
            required.update(("gds-roundtrip", "layout-drc", "ncc"))
        if "hierarchy" in forms or "hierarchy.tsv" in names:
            required.add("hierarchy")
    elif domain == "thermal":
        required = {"model", "power-balance", "temperature-limit"}
        rules = dict(version="thermal-1", steadyStateOnly=True, maxAbsoluteDeltaK=Decimal("1e-6"),
                     absoluteBalanceW=Decimal("1e-8"), relativeBalance=Decimal("1e-10"))
        if mode != "QUICK" or "worker.json" in names:
            required.add("reference-solve")
        if "worker.json" in names:
            required.add("worker-delivery")
        if mode in ("RESEARCH", "SIGN_OFF"):
            required.add("hot-corner")
            rules.update(extraAmbientK=5, powerScale=Decimal("1.1"), resistanceScale=Decimal("1.1"))
    else:
        require(domain in {"bench-physical", "bench-rtl"} and mode == "STANDARD", "unregistered domain or mode")
        required = {"routing", "timing"} if domain == "bench-physical" else {"rtl-sim", "mapped-sim", "synthesis"}
        rules = dict(version="vlsi-bench-1", trustedInputs="bundled-only")
    return dict(schema=1, mode=mode, required=sorted(required), rules=rules)


class Inspector:
    def __init__(self, base: Path, db: sqlite3.Connection):
        self.base = base
        self.db = db
        self.outcomes = collections.Counter()
        self.stats = collections.Counter()
        self.heads = {}

    def path(self, h):
        require(isinstance(h, str) and HASH.fullmatch(h), "invalid object key")
        folder = self.base / "objects" / h[:2]
        path = folder / h
        require(not folder.is_symlink() and not path.is_symlink() and path.is_file(), f"missing or linked object {h}")
        return path

    def read(self, h):
        path = self.path(h)
        require(path.stat().st_size <= 16 * 1024**2, f"oversized metadata at {h}")
        raw = path.read_bytes()
        require(hashlib.sha256(raw).hexdigest() == h, f"metadata hash mismatch at {h}")
        return decode(raw)

    def objects(self):
        for h, length in self.db.execute("SELECT hash,bytes FROM objects"):
            path = self.path(h)
            require(path.stat().st_size == length, f"size mismatch at {h}")
            md = hashlib.sha256()
            with path.open("rb") as stream:
                for block in iter(lambda: stream.read(1024 * 1024), b""):
                    md.update(block)
            require(h == md.hexdigest(), f"corrupt object {h}")
            self.stats["objects"] += 1
            self.stats["bytes"] += length
        require(not self.db.execute("SELECT 1 FROM objects o WHERE NOT EXISTS "
                                    "(SELECT 1 FROM refs r WHERE r.hash=o.hash) LIMIT 1").fetchone(),
                "registered CAS object has no owner")

    def blob(self, h):
        row = self.db.execute("SELECT bytes FROM objects WHERE hash=?", (h,)).fetchone()
        require(row is not None, f"unknown object {h}")
        return dict(hash=h, bytes=row[0])

    def proof(self, project, h, revision, policy, accepted, mode):
        rev, ev = self.read(revision), self.read(h)
        require(rev["project"] == project and ev["revision"] == revision and rev["schema"] == ev["schema"] == 1,
                f"proof input mismatch at {h}")
        require(rev["technology"] == ev["technology"], f"technology mismatch at {h}")
        expected = policy_for(rev, mode)
        require(encode(ev["policy"]) == encode(expected) and ev["policyHash"] == digest(expected) == policy,
                f"policy mismatch at {h}")
        files = rev["artifacts"]
        names = [a["name"] for a in files]
        require(names == sorted(set(names)) and any(a["native"] for a in files), f"invalid source list at {h}")
        require(any(a["representation"] == "technology" and a["blob"]["hash"] == rev["technology"]["manifest"]
                    for a in files), f"missing technology file at {h}")
        require(ev["inputs"] == {a["name"]: a["blob"]["hash"] for a in files}, f"input hashes differ at {h}")
        derived = [m["output"] for m in rev["transforms"]]
        known = set(names) - set(derived)
        require(len(derived) == len(set(derived)) and all(a["native"] or a["name"] in derived for a in files),
                f"invalid derivation at {h}")
        for step in rev["transforms"]:
            require(step["output"] in names and step["inputs"] and set(step["inputs"]) <= known and
                    step["preconditions"] and step["version"] and step["fidelity"] in {"LOSSLESS", "SYNTHESIS", "PROJECTION"}
                    and (step["fidelity"] == "LOSSLESS") == (not step["omissions"]), f"invalid transform at {h}")
            known.add(step["output"])
        revision_ref, proof_ref = self.blob(revision), self.blob(h)
        manifest = dict(schema=1, revision=revision_ref, evidence=proof_ref)
        mid = digest(manifest)
        require(self.read(mid) == manifest, f"manifest mismatch at {h}")
        refs = dict(revision=revision_ref, proof=proof_ref, manifest=self.blob(mid))
        refs.update({"input/" + a["name"]: a["blob"] for a in files})
        checks = [v["name"] for v in ev["checks"]]
        require(checks == sorted(set(checks)) and set(expected["required"]) <= set(checks), f"missing check at {h}")
        ok = True
        for item in ev["checks"]:
            name, status = item["name"], item["status"]
            require(status in OUTCOMES and item["engine"] and item["version"].strip() and
                    isinstance(item["configuration"], dict), f"unclassified check {name} at {h}")
            findings = item["findings"]
            if status == "PASS":
                require(item["observation"].strip() and any(a["blob"]["bytes"] > 0 for a in item["artifacts"]) and
                        not any(v["severity"] in {"ERROR", "CRITICAL"} for v in findings), f"unsubstantiated {name} at {h}")
            else:
                require(findings and all(f["message"].strip() for f in findings), f"missing diagnostic for {name} at {h}")
                if name in expected["required"]:
                    ok = False
            for file in item["artifacts"]:
                key = name + "/" + file["name"]
                require(key not in refs, f"duplicate artifact {key} at {h}")
                refs[key] = file["blob"]
            self.outcomes[status] += 1
        require(accepted == int(ok), f"incorrect verdict at {h}")
        actual = {name: dict(hash=hash_id, bytes=size) for name, hash_id, size in self.db.execute(
            "SELECT name,r.hash,o.bytes FROM refs r JOIN objects o ON r.hash=o.hash WHERE project=? AND owner=?",
            (project, h))}
        require(actual == refs, f"proof owner or artifact mismatch at {h}")
        self.stats["proofs"] += 1
        self.stats["accepted" if ok else "rejected"] += 1

    def graph_hash(self, project, seq):
        md = hashlib.sha256()
        args = (project, seq, seq)
        query = " WHERE project=? AND start<=? AND (stop IS NULL OR stop>?)"
        for key, kind, label, attrs in self.db.execute(
                "SELECT id,kind,label,attributes FROM vertices" + query + " ORDER BY id", args):
            vertex = dict(id=key, kind=kind, label=label, attributes=decode(attrs.encode()))
            md.update(("V" + encode(vertex) + "\n").encode())
        for src, rel, dst in self.db.execute("SELECT src,rel,dst FROM edges" + query + " ORDER BY src,rel,dst", args):
            md.update(("E" + encode(dict(source=src, relation=rel, target=dst)) + "\n").encode())
        return md.hexdigest()

    def graph(self, project, seq, rev, prior):
        file, = [a for a in rev["artifacts"] if a["name"] == "graph.ehg"]
        blob = file["blob"]
        reason = f"graph differs from evidence for {project} at {seq}"
        if file["mediaType"] == "application/vnd.eh.graph":
            require(self.graph_hash(project, seq) == blob["hash"], reason)
        elif file["mediaType"] != "application/vnd.eh.graph-delta+json":
            raise ValueError(f"unknown graph media type at {seq}")
        elif rev.get("restoredFrom"):
            row = self.db.execute("SELECT seq FROM revisions WHERE project=? AND hash=?",
                                  (project, rev["restoredFrom"])).fetchone()
            require(row and row[0] < seq and self.graph_hash(project, seq) == self.graph_hash(project, row[0]), reason)
        else:
            change = self.read(blob["hash"])
            require(prior is not None and change["base"] == prior and change["schema"] == 1, reason)
            rows = self.db.execute("SELECT id,kind,label,attributes FROM vertices WHERE project=? AND start>1 "
                                   "AND start=? ORDER BY id", (project, seq))
            put = [dict(id=i, kind=k, label=label, attributes=decode(a.encode())) for i, k, label, a in rows]
            closed = {row[0] for row in self.db.execute("SELECT id FROM vertices WHERE project=? AND stop=?", (project, seq))}
            affected = {v["id"] for v in put}
            require(put == change["put"] and sorted(closed - affected) == change["remove"], reason)
            for column, action in (("start", "connect"), ("stop", "disconnect")):
                clause = "AND start>1" if action == "connect" else ""
                edges = [dict(source=s, relation=r, target=t) for s, r, t in self.db.execute(
                    f"SELECT src,rel,dst FROM edges WHERE project=? AND {column}=? {clause} ORDER BY src,rel,dst",
                    (project, seq))]
                require(edges == change[action], reason)
        return blob

    def publications(self, minimum):
        for project, head, length in self.db.execute("SELECT id,head,seq FROM projects ORDER BY id"):
            previous = graph = None
            expected = 0
            sql = """SELECT r.seq,r.hash,r.parent,r.proof,r.manifest,p.mode,p.accepted
                     FROM revisions r LEFT JOIN proofs p ON p.project=r.project AND p.hash=r.proof AND p.revision=r.hash
                     WHERE r.project=? ORDER BY r.seq"""
            for seq, h, parent, proof, manifest, mode, accepted in self.db.execute(sql, (project,)):
                expected += 1
                require(seq == expected and parent == previous, f"revision chain gap for {project} at {seq}")
                require(accepted == 1 and mode in MODES[:-1] and MODES.index(mode) >= MODES.index(minimum),
                        f"unapproved publication for {project} at {seq}")
                rev, record = self.read(h), self.read(manifest)
                require(rev.get("parent") == parent and rev["project"] == project and
                        record == dict(schema=1, revision=self.blob(h), evidence=self.blob(proof)), f"publication mismatch at {h}")
                if rev.get("restoredFrom"):
                    restored = self.read(rev["restoredFrom"])
                    require(dict(restored, parent=parent, restoredFrom=rev["restoredFrom"]) == rev and
                            self.db.execute("SELECT 1 FROM revisions WHERE project=? AND hash=? AND seq<?",
                                            (project, rev["restoredFrom"], seq)).fetchone(), f"incorrect restore at {h}")
                require(self.db.execute("SELECT 1 FROM audit WHERE project=? AND action='publish' AND subject=?",
                                        (project, manifest)).fetchone(), f"missing publication event at {h}")
                graph = self.graph(project, seq, rev, graph)
                previous = h
                self.stats["revisions"] += 1
            require(expected == length and previous == head, f"broken head for {project}")
            self.heads[project] = head

    def run(self, minimum):
        self.db.execute("PRAGMA query_only=ON")
        self.db.execute("PRAGMA trusted_schema=OFF")
        self.db.execute("BEGIN")
        require(self.db.execute("PRAGMA user_version").fetchone()[0] in (1, 2, 3), "unrecognized database version")
        require(self.db.execute("PRAGMA integrity_check").fetchall() == [("ok",)], "SQLite integrity check failed")
        require(not self.db.execute("PRAGMA foreign_key_check").fetchone(), "broken SQLite foreign key")
        self.objects()
        last = "0" * 64
        for seq, at, project, action, subject, prev, h in self.db.execute(
                "SELECT seq,at,project,action,subject,previous,hash FROM audit ORDER BY seq"):
            require(self.stats["events"] + 1 == seq and prev == last and
                    h == digest([last, str(at), project, action, subject]), f"broken audit sequence at {seq}")
            last = h
            self.stats["events"] += 1
        for row in self.db.execute("SELECT project,hash,revision,policy,accepted,mode FROM proofs"):
            self.proof(*row)
        self.publications(minimum)
        for table, keys in (("vertices", "id"), ("edges", "src,rel,dst")):
            invalid = self.db.execute(f"""SELECT 1 FROM {table} AS g LEFT JOIN projects AS p ON p.id=g.project
                                      WHERE p.id IS NULL OR g.start<1 OR g.start>p.seq OR g.stop>p.seq LIMIT 1""").fetchone()
            require(not invalid, f"invalid {table} lifetime")
            overlap = self.db.execute(f"""SELECT 1 FROM (SELECT stop,lead(start) OVER (
                PARTITION BY project,{keys} ORDER BY start) AS following FROM {table})
                WHERE following IS NOT NULL AND (stop IS NULL OR following<stop) LIMIT 1""").fetchone()
            require(not overlap, f"overlapping {table} lifetimes")
        bad = self.db.execute("""SELECT 1 FROM requests q LEFT JOIN proofs p ON p.project=q.project AND p.hash=q.proof
            LEFT JOIN revisions r ON r.project=q.project AND r.hash=q.result
            WHERE (q.state='PUBLISHED' AND (r.hash IS NULL OR p.accepted IS NOT 1 OR q.proof IS NOT r.proof OR
                   q.base IS NOT r.parent)) OR (q.state='REJECTED' AND p.accepted IS NOT 0) LIMIT 1""").fetchone()
        require(not bad, "invalid mutation record")
        require(not self.db.execute("""SELECT 1 FROM refs r LEFT JOIN proofs p ON p.project=r.project AND p.hash=r.owner
            WHERE p.hash IS NULL AND (r.name NOT IN ('experiment','measurement') OR r.hash<>r.owner) LIMIT 1""").fetchone(),
                "unexpected reference owner")
        for project, rev, proof, measurement in self.db.execute("SELECT project,revision,proof,result FROM experiments"):
            data = self.read(measurement)
            require(data["revision"] == rev and data["proof"] == proof and self.db.execute(
                "SELECT 1 FROM proofs WHERE project=? AND hash=? AND revision=?", (project, proof, rev)).fetchone(),
                f"experiment input mismatch at {measurement}")
            self.stats["measurements"] += 1
        return dict(self.stats, outcomes=dict(self.outcomes), heads=self.heads, auditTip=last)


def inspect_store(path: Path, minimum="QUICK"):
    require(not path.is_symlink(), "linked workspace")
    base = path.resolve(strict=True)
    file = base / "harness.sqlite"
    for entry in ("harness.sqlite", "harness.sqlite-shm", "harness.sqlite-wal", "harness.sqlite-journal", "objects"):
        require(not (base / entry).is_symlink(), "linked storage path")
    require(file.is_file() and (base / "objects").is_dir(), "missing storage paths")
    with contextlib.closing(sqlite3.connect(file.as_uri() + "?mode=ro", uri=True)) as db:
        return Inspector(base, db).run(minimum)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("workspace", type=Path)
    parser.add_argument("--minimum", choices=MODES[:-1], default="QUICK", help="minimum allowed publication mode")
    parser.add_argument("--audit-tip", help="last audit SHA-256 from an independent prior record")
    parser.add_argument("--head", action="append", default=[], metavar="PROJECT=REVISION")
    opt = parser.parse_args()
    try:
        summary = inspect_store(opt.workspace, opt.minimum)
        if opt.audit_tip is not None:
            require(summary["auditTip"] == opt.audit_tip, "audit tip changed")
        for expected in opt.head:
            project, value = expected.split("=", 1)
            require(value == summary["heads"].get(project), f"unexpected HEAD for {project}")
        print(json.dumps(summary, sort_keys=True))
    except (ValueError, KeyError, TypeError, RecursionError, sqlite3.Error, OSError) as exc:
        raise SystemExit(f"verification failed: {exc}") from exc


if __name__ == "__main__":
    main()
