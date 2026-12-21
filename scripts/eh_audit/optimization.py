"""Recompute experimental rankings from verified CMOS measurements without using the search implementation."""
from __future__ import annotations

import hashlib
import math
from decimal import Decimal

from .common import digest, require

FIELDS = ("delayPs", "powerUw", "gateAreaLambda2")
LIMITS = ("maxDelayPs", "maxPowerUw", "maxGateArea")
OBJECTIVES = ("DELAY", "POWER", "AREA")
TOPOLOGIES = ("STATIC", "NAND", "NOR")


def close(actual, expected):
    return type(actual) in (int, Decimal) and math.isclose(float(actual), expected, rel_tol=1e-12, abs_tol=1e-12)


def check_values(data, expected):
    return expected.keys() == data.keys() and all(close(data[k], v) for k,v in expected.items())


def neighbors(point, seed):
    variants = []
    for field in ("nWidth", "pWidth"):
        step = max(1, point[field]//4)
        for width in (point[field]-step, point[field]+step):
            if 1 <= width <= 10000:
                variants.append(point | {field: width})
    return sorted(variants, key=lambda x: hashlib.sha256(f"{seed}/{digest(x)}".encode()).digest())


def proposals(plan, base, ranked):
    if plan["sweep"]:
        for supplied in plan["sweep"]:
            require(supplied.keys() <= {"nWidth", "pWidth", "topology"} and
                    {"nWidth", "pWidth"} <= supplied.keys(), "bad sweep dimensions")
            yield base | supplied
        return
    gate = base["gate"]
    if plan["alternatives"] and (isinstance(gate, dict) or gate in ("XOR2", "XNOR2", "HALF_ADDER", "FULL_ADDER")):
        for topology in TOPOLOGIES:
            if topology != base["topology"]:
                yield base | {"topology": topology}
    yield from neighbors(base, plan["seed"])
    for _, _, _, intent in sorted(ranked):
        for n in (intent["nWidth"]-1, intent["nWidth"]+1):
            p = round(n*intent["pWidth"]/intent["nWidth"])
            if 1 <= n <= 10000 and 1 <= p <= 10000:
                yield intent | dict(nWidth=n, pWidth=p)
        yield from neighbors(intent, plan["seed"])


def audit_experiment(report, layout, validate):
    plan, trials = report["plan"], report["trials"]
    objective = plan["objective"]
    require(plan["schema"] == 1 and plan["algorithm"] == "width-search-1" and
            2 <= plan["budget"] <= 64 and 1 <= len(trials) <= plan["budget"] and
            1 <= plan["patience"] <= 64 and type(plan["alternatives"]) is bool and plan["seed"] >= 0 and
            objective in (*OBJECTIVES, "BALANCED") and plan["bounds"].keys() <= set(LIMITS) and
            all(type(v) is int and v > 0 for v in plan["bounds"].values()) and
            (not plan["sweep"] or len(plan["sweep"]) == plan["budget"]-1), "unsupported experiment plan")
    require(report["objectiveInputs"] ==
            "max observed PVT delay (ps), max mean PVT supply power (uW), gate area (lambda^2)",
            "experiment objectives changed")
    first = trials[0]["measurement"]
    require(first["revision"] == plan["baseline"] and first.get("metrics"), "missing experiment reference")
    base = first["intent"]
    reference = tuple(float(first["metrics"][key]) for key in FIELDS)
    ranked, visited, eligible, gradients = [], set(), {}, {}
    stale, best = 0, None

    def next_point():
        if not visited:
            return base
        for proposal in proposals(plan, base, ranked):
            if digest(proposal) in visited:
                continue
            if layout and any(not 3 <= proposal[f] <= 10 for f in ("nWidth", "pWidth")):
                require(not plan["sweep"], "unbuildable sweep point")
                continue
            return proposal
        return None

    def stopping_reason():
        if len(visited) == plan["budget"]:
            return "budget"
        if plan["sweep"] and len(visited) == len(plan["sweep"])+1:
            return "sweep-complete"
        if not plan["sweep"] and best is not None and stale >= plan["patience"]:
            return "early-stop"
        return None

    for idx, trial in enumerate(trials):
        sample = trial["measurement"]
        intent = sample["intent"]
        require(stopping_reason() is None and intent == next_point(), "wrong order, seed or stopping point")
        validate(idx, sample)
        visited.add(digest(intent))
        point = sample.get("metrics")
        prior = best
        if point is None:
            require(trial["excludedBy"] == ["verification"] and not trial["improvementPercent"] and
                    trial.get("score") is None, "failed candidate assigned a score")
        else:
            values = tuple(float(point[k]) for k in FIELDS)
            require(all(math.isfinite(v) and v > 0 for v in values), "invalid experiment metric")
            ratios = [v / r for v,r in zip(values, reference)]
            score = (sum(math.log(v) for v in ratios)/3 if objective == "BALANCED" else
                     ratios[OBJECTIVES.index(objective)])
            blocked = [key for key,v in zip(LIMITS, values) if v > plan["bounds"].get(key, math.inf)]
            improvement = {k: 100*(1-v) for k,v in zip(("delay", "power", "gateArea"), ratios)}
            require(trial["excludedBy"] == blocked and close(trial["score"], score) and
                    check_values(trial["improvementPercent"], improvement), "incorrect constraints, score or improvement")
            ranked.append((len(blocked), score, idx, intent))
            if not blocked:
                eligible[idx] = (values, score)
                best = score if best is None else min(best, score)
            changes = [k for k in ("nWidth", "pWidth") if intent[k] != base[k]]
            if intent["topology"] == base["topology"] and len(changes) == 1:
                field = changes[0]
                step = intent[field] - base[field]
                gradients[f"{field}/{step}"] = {k+"PerLambda": (v-r)/step for k,v,r in zip(FIELDS,values,reference)}
        stale = 0 if prior is None or best < prior-1e-10 else stale+1

    stop = stopping_reason()
    require((stop is not None or next_point() is None) and report["stop"] == (stop or "neighborhood-exhausted"),
            "premature or incorrect experiment stop")
    actual = report["sensitivity"]
    require(actual.keys() == gradients.keys() and all(check_values(actual[k], v) for k,v in gradients.items()),
            "incorrect finite differences")

    def dominates(a, b):
        return a != b and all(x <= y for x,y in zip(a,b))
    frontier = [i for i,(v,_) in eligible.items() if not any(dominates(w,v) for w,_ in eligible.values())]
    selected = min(frontier, key=lambda i: eligible[i][1], default=None)
    require(report["pareto"] == frontier and all(type(i) is int for i in report["pareto"]) and
            report.get("selected") == selected and type(report.get("selected")) is type(selected),
            "reported Pareto frontier or selection is inconsistent")
    return len(trials)
