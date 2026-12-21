"""Reconstruct steady-state thermal evidence without loading or calling a backend."""
from __future__ import annotations

from collections import Counter
from decimal import Decimal, localcontext
from itertools import combinations
import math
import re

from .common import HASH, decode, digest, encode, require

KEY = re.compile(r"[a-zA-Z][a-zA-Z0-9_.-]{0,95}")
MODEL = dict(physics="steady-state conduction with constant positive resistances and fixed ambient",
             powerUnit="W", resistanceUnit="K/W", temperatureUnit="K",
             limitations="No transient, geometry, radiation or temperature dependent properties", version="1")


def number(x):
    require(type(x) in (int, Decimal) and math.isfinite(float(x)), "non-numeric thermal value")
    return float(x)


def validate(net):
    require(set(net) == {"name", "schema", "limitK", "ambientK", "nodes", "links"} and KEY.fullmatch(net["name"])
            and type(net["schema"]) is int and net["schema"] == 1, "invalid network")
    ambient, limit = number(net["ambientK"]), number(net["limitK"])
    require(1 <= ambient <= 1000 and ambient <= limit <= 2000, "invalid thermal boundary conditions")
    nodes, links = net["nodes"], net["links"]
    require(isinstance(nodes, list) and 1 <= len(nodes) <= 64 and
            isinstance(links, list) and len(links) <= 512, "unsupported thermal network size")
    names = [n["id"] for n in nodes]
    require(names == sorted(set(names)), "unordered or duplicate thermal nodes")
    grounded = set()
    for n in nodes:
        require(set(n) <= {"id", "powerW", "sinkKPerW"} and KEY.fullmatch(n["id"]) and
                0 <= number(n["powerW"]) <= 10000, "invalid thermal node")
        if "sinkKPerW" in n:
            require(.01 <= number(n["sinkKPerW"]) <= 1000, "invalid ambient resistance")
            grounded.add(n["id"])
    pairs = [(edge["a"], edge["b"]) for edge in links]
    require(pairs == sorted(set(pairs)), "unordered or duplicate thermal links")
    neighbors = {name: set() for name in names}
    for (a, b), edge in zip(pairs, links):
        require(set(edge) == {"a", "b", "resistanceKPerW"} and a < b and a in neighbors and b in neighbors
                and .01 <= number(edge["resistanceKPerW"]) <= 1000, "invalid thermal link")
        neighbors[a].add(b)
        neighbors[b].add(a)
    pending = list(grounded)
    while pending:
        for name in neighbors[pending.pop()] - grounded:
            grounded.add(name)
            pending.append(name)
    require(grounded == set(names), "unanchored thermal component")


def reference(net):
    """Eliminate one star at a time, keeping source powers and positive conductances.

    Solve rises above ambient. Uniform scaling of both P and R scales the rises
    by their product, so the hot corner is independent of the stored reference.
    """
    with localcontext() as ctx:
        ctx.prec = 50
        power = {n["id"]: Decimal(n["powerW"]) for n in net["nodes"]}
        edges = {name: {} for name in power}
        edges[None] = {}  # Ambient is the last, fixed-temperature node.

        def connect(a, b, g):
            edges[a][b] = edges[b][a] = edges[a].get(b, 0) + g

        for node in net["nodes"]:
            if "sinkKPerW" in node:
                connect(node["id"], None, Decimal(1)/node["sinkKPerW"])
        for edge in net["links"]:
            connect(edge["a"], edge["b"], Decimal(1)/edge["resistanceKPerW"])
        rows = []
        while power:
            node = min(power, key=lambda x: (len(edges[x]), x))
            star = edges.pop(node)
            total = sum(star.values(), Decimal(0))
            require(total > 0, "singular thermal component")
            source = power.pop(node)
            rows.append((node, source, star, total))
            for neighbor, g in star.items():
                del edges[neighbor][node]
                if neighbor is not None:
                    power[neighbor] += source*g/total
            for (a, ga), (b, gb) in combinations(star.items(), 2):
                connect(a, b, ga*gb/total)
        rise = {None: Decimal(0)}
        for node, source, star, total in reversed(rows):
            rise[node] = (source + sum(g*rise[x] for x, g in star.items()))/total
        del rise[None]
        ambient = Decimal(net["ambientK"])
        nominal = {k: float(ambient + t) for k, t in rise.items()}
        hot = {k: float(ambient + 5 + t*Decimal("1.21")) for k, t in rise.items()}
        return nominal, hot


def balance(net, temperatures):
    # Reconstruct each flow in recorded node/edge order, including binary64 rounding.
    residual = {}
    total = rejected = 0.0
    for node in net["nodes"]:
        name, power = node["id"], number(node["powerW"])
        flow = 0.0
        if "sinkKPerW" in node:
            flow = (temperatures[name] - number(net["ambientK"]))/number(node["sinkKPerW"])
        total += power
        rejected += flow
        residual[name] = power - flow
    for edge in net["links"]:
        a, b = edge["a"], edge["b"]
        flow = (temperatures[a] - temperatures[b])/number(edge["resistanceKPerW"])
        residual[a] -= flow
        residual[b] += flow
    return dict(maxResidualW=max(map(abs, residual.values())), netResidualW=abs(total-rejected),
                inputW=total, rejectedToAmbientW=rejected)


def solution(body):
    require(set(body) == {"schema", "temperatureK"} and type(body["schema"]) is int and body["schema"] == 1
            and isinstance(body["temperatureK"], dict), "invalid solution")
    values = {k: number(t) for k, t in body["temperatureK"].items()}
    require(1 <= len(values) <= 64 and all(t > 0 for t in values.values()), "invalid temperature")
    return values


def compare_reference(actual, expected):
    require(actual.keys() == expected.keys() and
            all(abs(actual[k]-t) <= math.ulp(t) for k, t in expected.items()),
            "independent thermal solution does not match the saved values")


def audit_thermal(evidence, raw):
    counts = Counter()
    inputs = evidence["inputs"]
    policy = evidence["policy"]
    checks = {c["name"]: c for c in evidence["checks"]}
    require(set(checks) == set(policy["required"]), "unexpected thermal check set")

    def read(name):
        return decode(raw(inputs[name]))

    def record(name, filename, original=False):
        items = checks[name]["artifacts"]
        require(len(items) == 1 and items[0]["name"] == filename and items[0]["mediaType"] == "application/json",
                f"unexpected thermal artifact for {name}")
        blob = items[0]["blob"]
        if original:
            require(blob["hash"] == inputs[filename], f"{name} refers to another input")
        data = raw(blob["hash"])
        require(len(data) == blob["bytes"], f"incorrect file size for {name}")
        return decode(data)

    def verify(name, status, metrics=None, unit="K"):
        item = checks[name]
        engine = "thermal-gauss" if name in ("reference-solve", "hot-corner") and status != "NOT_RUN" else "thermal-invariants"
        require(item["engine"] == engine and item["version"] == "1" and
                encode(item["configuration"]) == encode(policy["rules"]), f"incorrect {name} configuration")
        require(item["status"] == status, f"incorrect {name} verdict")
        if status == "PASS":
            require(not item["findings"], f"unexpected {name} diagnostics")
        elif status == "FAIL":
            require(item["findings"] == [dict(code="THERMAL", message=item["observation"], severity="ERROR")],
                    f"inconsistent {name} diagnostics")
        else:
            require(not item["artifacts"] and [f["code"] for f in item["findings"]] == ["INVALID_MODEL"],
                    "incorrectly skipped thermal check")
        expected = metrics or {}
        saved = item["measurements"]
        require(saved.keys() == expected.keys() and all(saved[k]["unit"] == unit and
                number(saved[k]["value"]) == value for k, value in expected.items()), f"incorrect {name} metrics")

    net = record("model", "network.json", True)
    validate(net)
    names = {node["id"] for node in net["nodes"]}
    actual = solution(read("temperatures.json"))
    ambient, limit = number(net["ambientK"]), number(net["limitK"])
    constraints = {k: net[k] for k in ("name", "ambientK", "limitK")}
    valid = (names == actual.keys() and min(actual.values()) >= ambient - 1e-8 and
             evidence["technology"] == dict(id="thermal-lumped", version="1", manifest=digest(MODEL)) and
             read("technology.json") == MODEL and inputs["constraints.json"] == digest(constraints))
    verify("model", "PASS" if valid else "FAIL")
    model_report = (f"All {len(names)} nodes have an anchored solution in kelvin" if valid else
                    "Unknown node, technology, condition or nonphysical temperature")
    require(checks["model"]["observation"] == model_report, "inconsistent thermal model observation")
    if not valid:
        for name in checks.keys() - {"model"}:
            verify(name, "NOT_RUN")
        return counts

    if "worker-delivery" in checks:
        receipt = record("worker-delivery", "worker.json", True)
        ticket = receipt["ticket"]
        require(HASH.fullmatch(ticket), "invalid worker ticket")
        job = dict(ticket=ticket, backend="thermal-steady", version="1", operation="solve", input=encode(net),
                   digest=inputs["network.json"], schema=1)
        expected = dict(ticket=ticket, request=digest(job), input=job["digest"], output=inputs["temperatures.json"],
                        backend=job["backend"], version=job["version"])
        verify("worker-delivery", "PASS" if receipt == expected else "FAIL")
        message = ("Bound worker inputs and output to request " + expected["request"] if receipt == expected
                   else "Worker receipt mismatch")
        require(checks["worker-delivery"]["observation"] == message, "worker observation mismatch")
        counts["thermalWorkerReceipts"] += 1

    saved = record("power-balance", "balance.json")
    flows = balance(net, actual)
    require(saved.keys() == flows.keys() and all(number(saved[k]) == v for k, v in flows.items()),
            "power residuals differ from the reconstructed flows")
    tolerance = 1e-8 + flows["inputW"] * 1e-10
    ok = max(flows["netResidualW"], flows["maxResidualW"]) <= tolerance
    verify("power-balance", "PASS" if ok else "FAIL", flows, "W")
    words = re.fullmatch(r"Local and total power residuals must not exceed (\S+) W", checks["power-balance"]["observation"])
    require(words and float(words[1]) == tolerance, "balance tolerance observation mismatch")
    counts["thermalBalances"] += 1

    def peak(name, temps):
        maximum = max(temps.values())
        verify(name, "PASS" if maximum <= limit else "FAIL", dict(peak=maximum, margin=limit-maximum))
        words = re.fullmatch(r"Peak (\S+) K at (\S+), limit (\S+) K", checks[name]["observation"])
        require(words and float(words[1]) == maximum == temps.get(words[2]) and float(words[3]) == limit,
                f"inconsistent {name} observation")

    bound = actual
    if "reference-solve" in checks:
        independent, hot = reference(net)
        ref = solution(record("reference-solve", "reference.json"))
        compare_reference(ref, independent)
        delta = max(abs(ref[k]-v) for k, v in actual.items())
        verify("reference-solve", "PASS" if delta <= 1e-6 else "FAIL", dict(maxDifference=delta))
        words = re.fullmatch(r"DECIMAL128 reference maximum difference (\S+) K, reference peak (\S+) K",
                             checks["reference-solve"]["observation"])
        require(words and float(words[1]) == delta and float(words[2]) == max(ref.values()),
                "reference observation mismatch")
        bound = {k: max(t, ref[k]) for k, t in actual.items()}
        counts["thermalReferences"] += 1
        if "hot-corner" in checks:
            stressed = solution(record("hot-corner", "hot.json"))
            compare_reference(stressed, hot)
            peak("hot-corner", stressed)
            counts["thermalCorners"] += 1
    upper = solution(record("temperature-limit", "upper-bound.json"))
    require(upper == bound, "wrong per-node temperature bound")
    peak("temperature-limit", upper)
    return counts
