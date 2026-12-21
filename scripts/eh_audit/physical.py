"""Independent checks for the fixed EH-Tutorial/1 placement and timing profile."""
from __future__ import annotations

from collections import Counter
from decimal import Decimal
import re

from .common import digest, require

PHYSICAL_INPUTS = "a26a779b300291bdacc8a3bdec9265fc26dbb49f1b0a1af06eae16a16d1f7e96"
NETS = {"A": {"PIN A", "x0 A"}, "Y": {"x3 Y", "PIN Y"},
        **{f"stage{i}": {f"x{i} Y", f"x{i+1} A"} for i in range(3)}}


def overlaps(a, b):
    return not (a[2] < b[0] or a[3] < b[1] or b[2] < a[0] or b[3] < a[1])


def contacts(lef, components, ports):
    """Transform the actual LEF contact rectangles into DEF coordinates."""
    local = {}
    for pin in ("A", "Y"):
        block = lef.split(f"  PIN {pin}\n")[1].split(f"  END {pin}\n")[0]
        require("LAYER metal1 ;" in block, "unexpected LEF pin layer")
        rect = re.search(r"RECT ([\d. ]+) ;", block)
        require(rect, "missing LEF pin rectangle")
        local[pin] = [int(Decimal(n)*1000) for n in rect[1].split()]
    pads, placed = {}, []
    for row in components:
        match = re.fullmatch(r"- (x[0-3]) EHINV \+ PLACED \( (\d+) (\d+) \) (N|FN|S|FS)", row)
        require(match, "unexpected physical cell")
        name, x, y, orient = match[1], int(match[2]), int(match[3]), match[4]
        require(4000 <= x <= 34000 and 4000 <= y <= 32000 and x % 400 == 0 and y % 4000 == 0
                and (y % 8000 == 0) == (orient in ("FS", "S")), "invalid site or row")
        require(all(abs(x-u) >= 2000 or abs(y-v) >= 4000 for u, v in placed), "overlapping cells")
        placed.append((x, y))
        for pin, (l, b, r, t) in local.items():
            if orient in ("FN", "S"):
                l, r = 2000-r, 2000-l
            if orient in ("FS", "S"):
                b, t = 4000-t, 4000-b
            pads[name+" "+pin] = (1, (x+l, y+b, x+r, y+t))
    for row in ports:
        match = re.fullmatch(r"- ([AY]) \+ NET \1 \+ DIRECTION (INPUT|OUTPUT) \+ USE SIGNAL \+ PORT "
                             r"\+ LAYER metal([23]) \( -70 -70 \) \( 70 70 \) \+ PLACED \( (\d+) (\d+) \) N", row)
        require(match and ((match[1] == "A") == (match[2] == "INPUT")), "invalid DEF port")
        level, x, y = map(int, match.groups()[2:])
        require((y if level == 2 else x) in (70, 39930), "port is not on die boundary")
        pads["PIN "+match[1]] = (level, (x-70, y-70, x+70, y+70))
    require(pads.keys() == set.union(*NETS.values()), "missing or duplicated terminal")
    return pads


def conductor(text):
    """Return one or two consecutive metal planes and the occupied rectangle."""
    via = re.fullmatch(r"metal([12]) \( (\d+) (\d+) \) V([12])([23])", text)
    if via:
        level, x, y, lo, hi = map(int, via.groups())
        require(lo == level and hi == lo+1, "wrong via for layer")
        return (lo, hi), (x-70, y-70, x+70, y+70)
    segment = re.fullmatch(r"metal([123]) \( (\d+) (\d+)(?: (70|0))? \) \( (\*|\d+) (\*|\d+)(?: (70|0))? \)", text)
    require(segment, "unsupported routed geometry")
    origin = [int(segment[2]), int(segment[3])]
    end = [v if s == "*" else int(s) for s, v in zip(segment.groups()[4:6], origin)]
    different = [axis for axis in (0, 1) if origin[axis] != end[axis]]
    require(len(different) == 1, "non-Manhattan or empty line")
    axis, = different
    step = 1 if end[axis] > origin[axis] else -1
    origin[axis] -= step * int(segment[4] or "70")
    end[axis] += step * int(segment[7] or "70")
    lo = [min(a, b) for a, b in zip(origin, end)]
    hi = [max(a, b) for a, b in zip(origin, end)]
    lo[1-axis] -= 70
    hi[1-axis] += 70
    return (int(segment[1]),), tuple(lo+hi)


def verify_routing(lef, text, guide):
    require(len(text) <= 65536 and len(guide) <= 65536, "unsupported layout size")
    normalized = " ".join(text.split())
    parts = re.split(r"COMPONENTS 4 ;|END COMPONENTS PINS 2 ;|END PINS NETS 5 ;|END NETS END DESIGN", normalized)
    require(len(parts) == 5 and not parts[-1] and "DESIGN chain ;" in parts[0] and
            "UNITS DISTANCE MICRONS 1000 ;" in parts[0] and "DIEAREA ( 0 0 ) ( 40000 40000 ) ;" in parts[0],
            "incomplete DEF or incorrect units")
    rows = [[s.strip() for s in section.split(";") if s.strip()] for section in parts[1:4]]
    require([len(section) for section in rows] == [4, 2, 5], "unexpected DEF object counts")
    pads = contacts(lef, rows[0], rows[1])
    boxes = {}
    for name, body in re.findall(r"(?m)^(\w+)\n\(\n([^)]+)\n\)$", guide):
        require(name in NETS and name not in boxes, "invalid routing guide key")
        boxes[name] = []
        for line in body.splitlines():
            match = re.fullmatch(r"(\d+) (\d+) (\d+) (\d+) metal([123])", line)
            require(match, "invalid routing guide entry")
            x, y, u, v, layer = map(int, match.groups())
            require(0 <= x < u <= 40000 and 0 <= y < v <= 40000, "invalid guide interval")
            boxes[name].append((layer, (x, y, u, v)))
    require(boxes.keys() == NETS.keys() and "".join(f"{name}\n(\n" + "".join(
        " ".join(map(str, box))+f" metal{layer}\n" for layer, box in guides)+")\n"
        for name, guides in boxes.items()) == guide.rstrip()+"\n", "incomplete guide or unparsed data")

    # Join shapes by physical intersection, regardless of the labels in the netlist.
    labels, parent, layers = [], [], {1: [], 2: [], 3: []}

    def root(a):
        while parent[a] != a:
            parent[a] = parent[parent[a]]
            a = parent[a]
        return a

    def add(signal, levels, box):
        x, y, u, v = box
        require(0 <= x < u <= 40000 and 0 <= y < v <= 40000 and all(p%5 == 0 for p in box), "wire outside die or grid")
        current = len(parent)
        parent.append(current)
        labels.append(signal)
        for level in levels:
            for index, other in layers[level]:
                if overlaps(box, other):
                    parent[root(index)] = root(current)
            layers[level].append((current, box))

    seen = set()
    for row in rows[2]:
        head, sep, body = row.partition(" + USE SIGNAL + ROUTED ")
        match = re.fullmatch(r"- (\w+) \( ((?:PIN|x[0-3]) [AY]) \) \( ((?:PIN|x[0-3]) [AY]) \)", head)
        require(sep and match and match[1] not in seen and NETS.get(match[1]) == {match[2], match[3]},
                "incorrect routed terminals")
        name = match[1]
        seen.add(name)
        for pin in NETS[name]:
            level, box = pads[pin]
            require(any(level == l and overlaps(box, rect) for l, rect in boxes[name]), "guide misses a contact")
            add(name, [level], box)
        pieces = body.split(" NEW ")
        require(len(pieces) <= 128, "too many pieces")
        for piece in pieces:
            add(name, *conductor(piece))
    components = {name: {root(i) for i, label in enumerate(labels) if label == name} for name in NETS}
    require(all(len(ids) == 1 for ids in components.values()) and len(set.union(*components.values())) == 5,
            "disconnected conductor or contact between nets")


def verify_path(log, routed, item, legacy):
    """Sum the reported increments, then compare both presentations of arrival and required time."""
    marker = "EH_ROUTE_COMPLETE" if routed else "EH_STA_COMPLETE"
    require(all(bad not in log for bad in ("[ERROR", "ERROR:", "Error:")) and
            log.count("Startpoint:") == log.count("Endpoint:") == log.count("worst slack") == 1 and
            log.count(marker) == 1 and log.rstrip().endswith(marker), "incomplete timing report")
    block = log[log.index("Startpoint:"):]
    lines = [" ".join(line.split()) for line in block.splitlines() if line.strip() and line.strip("- \t")]
    require(len(lines) == 25 and lines[:5] == ["Startpoint: A (input port clocked by reference)",
            "Endpoint: Y (output port clocked by reference)", "Path Group: reference",
            "Path Type: max", "Delay Time Description"], "unexpected timing path")
    require(lines[5:7] == ["0.000000 0.000000 clock reference (rise edge)",
            "0.000000 0.000000 clock network delay (ideal)"] and
            lines[15:19] == ["1.000000 1.000000 clock reference (rise edge)",
            "0.000000 1.000000 clock network delay (ideal)", "0.000000 1.000000 clock reconvergence pessimism",
            "-0.100000 0.900000 output external delay"], "incorrect timing constraints")
    steps = ["input external delay", "A (in)", *(f"x{n}/Y (EHINV)" for n in range(4)), "Y (out)"]
    prior, transition = Decimal(0), None
    good = True
    for target, row in zip(steps, lines[7:14]):
        match = re.fullmatch(r"(\d+\.\d{6}) (\d+\.\d{6}) ([v^]) (.+)", row)
        require(match and match[4] == target, "missing or out-of-order path point")
        delay, when = Decimal(match[1]), Decimal(match[2])
        require(when >= prior and abs(prior + delay - when) <= Decimal("0.000001"), "inconsistent path increment")
        if target.startswith("x"):
            require(match[3] != transition, "missing inversion")
            intrinsic = Decimal("0.072" if match[3] == "v" else "0.070")
            good &= (delay + Decimal("0.000001") >= intrinsic if routed else delay == intrinsic)
        elif transition is None:
            require(delay == Decimal(".1"), "wrong input delay")
        else:
            require(transition == match[3], "port transition mismatch")
            if target == "A (in)":
                require(delay == 0, "input arrival time mismatch")
            elif not routed:
                good &= delay == 0
        prior, transition = when, match[3]
    required = Decimal(".9")
    require(lines[14] == f"{prior:.6f} data arrival time" and lines[21] == f"{-prior:.6f} data arrival time" and
            lines[19:21] == ["0.900000 data required time"]*2, "wrong or missing endpoint time")
    slack_line = re.fullmatch(r"worst slack max (-?\d+\.\d{6})", lines[23])
    require(slack_line, "missing worst slack")
    slack = Decimal(slack_line[1])
    label = "MET" if slack >= 0 else "VIOLATED"
    require(lines[22] == f"{slack:.6f} slack ({label})" and abs(required-prior-slack) <= Decimal("0.000001"),
            "incorrect timing arithmetic")
    metrics = {"slack": slack}
    if not legacy:
        metrics.update(arrival=prior, required=required)
    require(item["measurements"] == {k: dict(value=v, unit="ns") for k, v in metrics.items()},
            "inconsistent timing metrics")
    return good and (slack >= 0 if routed else slack == Decimal(".516"))


def audit_physical(evidence, raw):
    counts = Counter()
    inputs = evidence["inputs"]
    require(digest(inputs) == PHYSICAL_INPUTS and evidence["technology"] ==
            dict(id="tutorial-physical", version="1", manifest=inputs["technology.json"]),
            "unrecognized physical benchmark")
    require([check["name"] for check in evidence["checks"]] == ["routing", "timing"], "missing physical checks")
    for item in evidence["checks"]:
        if item["status"] not in ("PASS", "FAIL"):
            require(item["status"] in ("ERROR", "TIMEOUT", "UNSUPPORTED"), "unexpected physical check state")
            continue
        routed = item["name"] == "routing"
        engine = "openroad" if routed else "sta"
        cmd = (["-no_init", "-no_settings", "-no_splash", "-threads", "1", "-exit", "route.tcl"] if routed
               else ["-no_init", "-no_splash", "-exit", "chain.tcl"])
        cfg = item["configuration"]
        legacy = "pathContract" not in cfg
        require(item["engine"] == engine and cfg["command"] == cmd and cfg["signalOnly"] is True and
                type(cfg["periodNs"]) is int and cfg["periodNs"] == 1 and cfg["loadPf"] == Decimal(".01") and
                cfg["rc"] == ("global-route estimate" if routed else "ideal wires"),
                "unexpected physical benchmark settings")
        if legacy:
            require("layoutContract" not in cfg, "incomplete physical profile")
            counts["legacyPhysicalReports"] += 1
        else:
            require(cfg.get("pathContract") == "eh-tutorial-path-1" and
                    cfg.get("layoutContract") == ("eh-tutorial-def-1" if routed else None), "unknown physical profile")
        files = {f["name"]: f["blob"]["hash"] for f in item["artifacts"]}
        require(files.keys() == ({"openroad.log", "routed.def", "violations.rpt", "routing.guide"}
                                  if routed else {"sta.log"}), "unexpected physical outputs")
        log = raw(files[engine+".log"]).decode()
        good = verify_path(log, routed, item, legacy)
        counts["timingPaths"] += 1
        message = "Four measured path increments match the tutorial Liberty budget"
        if routed:
            violations = re.findall(r"(?m)^\[INFO DRT-\d+\] +Number of violations = (\d+)\.\s*$", log)
            require(violations, "missing detailed routing report")
            good &= int(violations[-1]) == 0 and not raw(files["violations.rpt"])
            try:
                verify_routing(raw(inputs["tutorial.lef"]).decode(), raw(files["routed.def"]).decode(),
                               raw(files["routing.guide"]).decode())
            except ValueError:
                if item["status"] == "PASS":
                    raise
                good = False
            else:
                counts["routedSignalNets"] += 5
            message = ("Four placed inverters and five routed signal nets with matching terminals. Zero DRT violations"
                       if legacy else "Five connected signal nets reach all ten terminals without a cross-net contact. Zero DRT violations")
        require(good == (item["status"] == "PASS"), "unsubstantiated physical result")
        if good:
            require(item["observation"] == message, "physical observation disagrees with evidence")
    return counts
