"""Independent replay of the bounded LEVEL1 characterization protocol. No SPICE evaluation."""
from __future__ import annotations

from collections import Counter
import io
import math
import re

from .common import decode, require
from .timing import audit_timing

VERSION = "ngspice-pwl-50ps-wrdata-v2"
POINTS = {"typical": (3.3, 27, 100), "slow": (3.0, 85, 80), "fast": (3.6, -20, 120)}
UNITS = dict(delay="ps", riseDelay="ps", fallDelay="ps", averagePower="uW", sampleMargin="V",
             gateArea="lambda^2", maxDelay="ps", slack="ps")


def metrics(check, expected):
    got = check["measurements"]
    require(got.keys() == expected.keys(), f"unexpected {check['name']} metrics")
    for name, value in expected.items():
        field = got[name]
        require(field.get("unit") == UNITS[name.split(".")[-1]] and
                type(field.get("value")) not in (str, bool, type(None)) and
                math.isclose(float(field["value"]), value, rel_tol=1e-12, abs_tol=1e-11),
                f"{check['name']}.{name} disagrees with raw measurements")


def extracted(data, logic):
    lines = [line.split("\t") for line in data.decode().splitlines()]
    require(lines and len(lines[0]) == 2 and lines[0][0] == "cell", "missing cell")
    devices = [line[1:] for line in lines[1:] if line[0] == "mos"]
    require(1 <= len(devices) <= 512 and all(len(row) == 7 and row[1] in ("N", "P") and
            0 < int(row[5]) <= 10000 and 0 < int(row[6]) <= 10000 for row in devices), "invalid MOS records")
    nets = sorted({net for row in devices for net in row[2:5]})
    exports = dict.fromkeys(logic["inputs"], "IN") | dict.fromkeys(logic["outputs"], "OUT") | dict(VDD="PWR", GND="GND")
    require([line for line in lines[1:] if line[0] != "mos"] ==
            [["port", name, exports[name]] for name in sorted(exports)] and exports.keys() <= set(nets),
            "extracted circuit interface differs from logic")
    nodes = {net: f"q{idx}" for idx, net in enumerate(nets)} | {"GND": "0", "VDD": "vdd"}
    return devices, nodes


def walk(count, timing):
    if not timing:
        return [v ^ (v >> 1) for v in range(1 << count)] + [0]
    # Visit highest numbered unused direction first. Also verify the entire edge set.
    choices = {v: [v ^ (1 << b) for b in range(count)] for v in range(1 << count)}
    edges = {(v, w) for v in choices for w in choices[v]}
    stack, path = [0], []
    while stack:
        outgoing = choices[stack[-1]]
        if outgoing:
            stack.append(outgoing.pop())
        else:
            path.append(stack.pop())
    path.reverse()
    require(len(path) == len(edges) + 1 and set(zip(path, path[1:])) == edges, "incomplete edge walk")
    return path


def experiment(devices, nodes, logic, expected, path, corner, legacy):
    """Derive every supported line from the extracted topology, the specification and the PVT tuple."""
    vdd, temp, scale = POINTS[corner]
    inputs, outputs = logic["inputs"], logic["outputs"]
    suffix = "gamma=0.4 phi=0.7 lambda=0.02 cgso=2e-10 cgdo=2e-10"
    lines = [f"* Engineering Harness educational CMOS 200nm/lambda | {corner}", f".temp {temp}",
             ".options reltol=0.0001 abstol=1p",
             f".model MN NMOS level=1 kp={scale}u vto=0.65 {suffix}",
             f".model MP PMOS level=1 kp={scale/2}u vto=-0.65 {suffix}", f"Vsrc vdd 0 {vdd}"]
    for j, pin in enumerate(inputs):
        mask = 1 << (len(inputs) - j - 1)
        knots = ["0 0"]
        for n, (before, after) in enumerate(zip(path, path[1:]), 1):
            if (before ^ after) & mask:
                knots.append(f"{n*5}n {vdd if before & mask else 0.0} {n*5}.05n {vdd if after & mask else 0.0}")
        lines.append(f"Vi{j} {nodes[pin]} 0 PWL({' '.join(knots)})")
    for k, (_, kind, g, s, d, w, length) in enumerate(devices):
        bulk = nodes["VDD" if kind == "P" else "GND"]
        lines.append(f"M{k} {nodes[d]} {nodes[g]} {nodes[s]} {bulk} M{kind} w={200*int(w)}n l={200*int(length)}n")
    lines.extend(f"C{j} {nodes[p]} 0 10f" for j, p in enumerate(outputs))
    end = len(path)*5
    lines.append(f".tran 2p {end}n")
    changes = []
    for n, vector in enumerate(path):
        for j, pin in enumerate(outputs):
            probe = f"v({nodes[pin]})"
            lines.append(f".measure tran vo_{n}_{j} FIND {probe} AT={n*5+4}n")
            if n and expected[vector][j] != expected[path[n-1]][j]:
                rising = expected[vector][j] == "1"
                name = f"ts_{len(changes)}"
                direction = "RISE" if rising else "FALL"
                lines.append(f".measure tran {name} WHEN {probe}={vdd/2} {direction}=1 TD={n*5}n")
                changes.append((name, n, j, rising))
    lines += [f".measure tran iavg AVG i(vsrc) FROM=5n TO={end}n", ".control"]
    if not legacy:
        lines += ["set measureprec=14", "set numdgt=16"]
    signals = [f"v({nodes[p]})" for p in inputs + outputs] + ["i(vsrc)"]
    lines += ["run", "set wr_vecnames", "set wr_singlescale", "wrdata trace.dat " + " ".join(signals),
              "quit", ".endc", ".end"]
    return "\n".join(lines) + "\n", ["time"] + signals, changes


def read_log(log, corner, end):
    rows = re.findall(r"No\. of Data Rows\s*:\s*(\d+)", log)
    require(len(rows) == 1 and 100 <= int(rows[0]) <= 500000 and
            log.count("Measurements for Transient Analysis") == 1 and "simulation(s) aborted" not in log and
            re.search(r"^ngspice-[^\n]+ done\s*\Z", log, re.M) and
            f"Doing analysis at TEMP = {POINTS[corner][1]:.6f} " in log, "incomplete ngspice log")
    values = {}
    for key, token in re.findall(r"^\s*(vo_\d+_\d+|ts_\d+|iavg)\s*=\s*(\S+)", log, re.M):
        value = float(token)
        require(key not in values and math.isfinite(value), "repeated or invalid ngspice measurement")
        values[key] = value
    span = re.findall(r"^iavg\s*=\s*\S+\s+from=\s*(\S+)\s+to=\s*(\S+)\s*$", log, re.M)
    require(len(span) == 1 and float(span[0][0]) == 5e-9 and abs(float(span[0][1]) - end) < 1e-20,
            "supply current window changed")
    return int(rows[0]), values


def waveform(raw, signals, rows, path, width, vdd, legacy):
    """Use one pass over the table. Retain only probes and crossings, never all time samples."""
    stream = io.BytesIO(raw)
    require(stream.readline(1024).decode().split() == signals, "unexpected wrdata columns")
    outputs = len(signals) - width - 2
    probes, edges = {}, [[] for _ in range(outputs)]
    thresholds = tuple(vdd*f for f in (0.2, 0.5, 0.8))
    # v1 printed time with nine significant digits. At 325 ns a half-unit is 0.5 fs.
    eps = 1.01e-15 if legacy else 1e-20
    input_eps = 4e-5 if legacy else 1e-9
    previous = None
    charge, compensation, start = 0.0, 0.0, None
    target = 0
    for i in range(rows):
        line = stream.readline(1024)
        require(len(line) < 1024, "wrdata line too long")
        row = tuple(map(float, line.split()))
        require(len(row) == len(signals) and all(map(math.isfinite, row)), "missing or invalid wrdata samples")
        t = row[0]
        require(0 <= t <= len(path)*5e-9 + eps, "wrdata time out of range")
        slot = min(int(t * 2e8), len(path)-1)
        ramp = min(1.0, max(0.0, (t - slot * 5e-9) / 5e-11))
        for bit in range(width):
            a = (path[max(0, slot-1)] >> bit) & 1
            b = (path[slot] >> bit) & 1
            require(abs(row[width-bit] - vdd * ((1-ramp)*a + ramp*b)) <= input_eps, "unexpected PWL input")
        if i == 0:
            require(t == 0, "missing initial state")
            previous = row
            continue
        dt = t - previous[0]
        require(0 < dt <= 2e-12 + eps, "wrdata time gap or repeated timestamp")
        if previous[0] >= 5e-9:
            if start is None:
                start = previous[0]
            term = dt * (previous[-1] + row[-1]) / 2 - compensation
            total = charge + term
            compensation = (total - charge) - term
            charge = total
        at = (5*target + 4)*1e-9
        for j in range(outputs):
            a, b = previous[width+1+j], row[width+1+j]
            if t >= at:
                probes[f"vo_{target}_{j}"] = a + (b-a)*((at-previous[0])/dt)
            for k, voltage in enumerate(thresholds):
                if a < voltage <= b or b <= voltage < a:
                    cross = previous[0] + (voltage-a)/(b-a)*dt
                    require(math.isfinite(cross) and len(edges[j]) < 8192, "excessive or invalid voltage crossings")
                    edges[j].append((cross, k, b > a))
        target += int(t >= at)
        previous = row
    require(not stream.read(1) and target == len(path) and abs(previous[0] - len(path)*5e-9) <= eps
            and start is not None and start < previous[0], "truncated or extended waveform")
    probes["iavg"] = charge/(previous[0] - start)
    return probes, edges


def reduce_log(values, probes, edges, path, changes, expected, vdd, legacy):
    for name, n, j, rising in changes:
        event = next((t for t, k, up in edges[j] if k == 1 and up == rising and t >= n*5e-9), None)
        if event is not None:
            probes[name] = event
    require(probes.keys() == values.keys(), "measurement names differ from waveform events")
    for name, actual in probes.items():
        if name == "iavg":
            atol, rtol = 1e-17, 5e-5 if legacy else 1e-10
        elif name.startswith("ts_"):
            atol, rtol = (1.01e-15, 5.01e-6) if legacy else (1e-20, 0)
        else:
            atol, rtol = (1e-8, 5.01e-6) if legacy else (1e-9, 0)
        require(math.isfinite(actual) and math.isclose(values[name], actual, rel_tol=rtol, abs_tol=atol),
                f"{name} disagrees with waveform, reported {values[name]}, calculated {actual}")
    margins = []
    for i, index in enumerate(path):
        for j, high in enumerate(expected[index]):
            level = values[f"vo_{i}_{j}"]
            margin = level - 0.8*vdd if high == "1" else 0.2*vdd - level
            if margin < 0 or not -0.1*vdd <= level <= 1.1*vdd:
                return None
            margins.append(margin)
    delay = {True: [], False: []}
    for name, n, _, up in changes:
        require(name in values, "no measured threshold crossing")
        elapsed = values[name]*1e12 - (n*5000 + 25)
        if not 0 <= elapsed <= 3975:
            return None
        delay[up].append(elapsed)
    power = -vdd * values["iavg"] * 1e6
    require(all(delay.values()) and power > 0 and math.isfinite(power), "nonpositive power or missing transitions")
    rise, fall = max(delay[True]), max(delay[False])
    return dict(delay=max(rise, fall), riseDelay=rise, fallDelay=fall, averagePower=power, sampleMargin=min(margins))


def transitions(corner, path, logic, expected, edges):
    records = []
    for i, (before, after) in enumerate(zip(path, path[1:]), 1):
        changed = before ^ after
        pin = logic["inputs"][-changed.bit_length()]
        for j, output in enumerate(logic["outputs"]):
            observed = [(t*1e12, k, up) for t, k, up in edges[j] if i*5000 <= t*1e12 <= i*5000+4000]
            if expected[before][j] == expected[after][j]:
                require(not observed, "threshold crossed by stable output")
                continue
            rises = expected[after][j] == "1"
            order = [0, 1, 2] if rises else [2, 1, 0]
            require([(k, up) for _, k, up in observed] == [(k, rises) for k in order], "invalid transition shape")
            first, mid, last = (t for t, _, _ in observed)
            delay, slew = mid - i*5000 - 25, last - first
            require(delay > 0 and slew > 0, "invalid delay or slew")
            records.append(dict(corner=corner, input=pin, output=output, initial=before, final=after,
                                inputRises=after > before, outputRises=rises, delayPs=delay, slewPs=slew))
    return records


def audit_analog(evidence, raw, wave, logic, expected):
    counts = Counter()
    checks = {c["name"]: c for c in evidence["checks"]
              if c["status"] in ("PASS", "FAIL") and c["name"] in ("area", "transient", "pvt", "timing")}
    if not checks:
        return counts
    circuit = evidence["inputs"]["extracted.tsv"]
    devices, nodes = extracted(raw(circuit), logic)
    if "area" in checks:
        area = checks.pop("area")
        require(area["status"] == "PASS" and area["engine"] == "eh-cmos" and
                [(a["name"], a["blob"]["hash"]) for a in area["artifacts"]] == [("extracted.tsv", circuit)],
                "area not based on extracted devices")
        metrics(area, {"gateArea": sum(int(row[5])*int(row[6]) for row in devices)})
        counts["gateAreas"] += 1
    if not checks:
        return counts
    contracts = {c["configuration"].get("traceContract") for c in checks.values()}
    require(contracts in ({None}, {VERSION}), "unknown or mixed ngspice contracts")
    legacy = contracts == {None}
    width = len(logic["inputs"])
    require(1 <= width <= 4 and len(logic["outputs"]) <= 3, "unsupported ngspice dimensions")
    nominal = None
    for name in ("transient", "pvt", "timing"):
        if name not in checks:
            continue
        check = checks[name]
        cfg = check["configuration"]
        timing = name == "timing"
        path = walk(width, timing)
        corners = ["typical"] if name == "transient" else list(POINTS)
        if timing:
            require(cfg.get("pathContract") in (None, "opensta-scalar-paths-v1") and
                    check["engine"] == "opensta" and cfg["ngspice"] and cfg["directedEdges"] == len(path)-1 and
                    cfg["periodPs"] == 1000 and cfg["inputDelayPs"] == cfg["outputDelayPs"] == 100 and
                    cfg["inputSlew20to80Ps"] == 30 and cfg["corners"] == 3 and cfg["parasitics"] is False,
                    "timing configuration mismatch")
        else:
            require(check["engine"] == "ngspice" and cfg["technology"] == "educational-mocmos/9.08-level1-v1" and
                    cfg["maxStepPs"] == 2 and float(cfg["lowFraction"]) == 0.2 and float(cfg["highFraction"]) == 0.8 and
                    [(p["id"], float(p["vdd"]), p["tempC"], p["kpPercent"]) for p in cfg["corners"]] ==
                    [(p, *POINTS[p]) for p in corners], "wrong transient or PVT configuration")
        require(cfg["loadFf"] == 10, "unexpected capacitive load")
        files = {f["name"]: f["blob"]["hash"] for f in check["artifacts"]}
        require(len(files) == len(check["artifacts"]), "duplicate analog artifacts")

        def get(filename):
            require(filename in files, f"missing {name}/{filename}")
            return (wave if filename.endswith(".dat") else raw)(files[filename])

        records, results = [], {}
        for point in corners:
            prefix = ("timing-" if timing else "") + point + "."
            if point == "typical" and not timing:
                key = tuple(files.get(prefix + ext) for ext in ("cir", "log", "dat"))
                if nominal is not None:
                    require(key == nominal[0], "nominal waveforms differ between transient and PVT")
                    results[point] = nominal[1]
                    continue
            deck, signals, changes = experiment(devices, nodes, logic, expected, path, point, legacy)
            require(get(prefix+"cir") == deck.encode(), f"stimulus inconsistent with circuit for {name}/{point}")
            rows, values = read_log(get(prefix+"log").decode(), point, len(path)*5e-9)
            vdd = POINTS[point][0]
            probes, edges = waveform(get(prefix+"dat"), signals, rows, path, width, vdd, legacy)
            result = reduce_log(values, probes, edges, path, changes, expected, vdd, legacy)
            counts["legacySpiceRuns" if legacy else "spiceRuns"] += 1
            counts["spiceRows"] += rows
            counts["spiceMeasurements"] += len(values)
            results[point] = result
            if name == "transient" and result is not None:
                nominal = (key, result)
            if timing:
                if result is None:
                    break
                records.extend(transitions(point, path, logic, expected, edges))
        ok = all(v is not None for v in results.values())
        if timing:
            quantities = {}
            if ok:
                quantities, paths = audit_timing(get, logic, expected, records)
                counts["cmosTimingPaths"] += paths
                counts["cmosTransitions"] += len(records)
                ok = quantities["slack"] >= 0
        elif name == "transient":
            quantities = results["typical"] or {}
        else:
            quantities = {f"{p}.{k}": val for p, sample in results.items() for k,val in (sample or {}).items()}
            if ok:
                for metric in ("delay", "averagePower"):
                    quantities[metric] = max(v[metric] for v in results.values())
        require((check["status"] == "PASS") == ok, f"incorrect {name} verdict")
        metrics(check, quantities)
    return counts


def audit_measurement(data, proof, raw, accepted):
    require(proof["policy"]["mode"] == "RESEARCH" and data["intent"] == decode(raw(proof["inputs"]["intent.json"])),
            "wrong experiment intent or policy")
    expected = None
    if accepted:
        checks = {c["name"]: c for c in proof["checks"]}
        require(all(checks[name]["status"] == "PASS" for name in proof["policy"]["required"]),
                "failed design has an accepted measurement")
        pvt = checks["pvt"]["measurements"]
        expected = dict(gateAreaLambda2=checks["area"]["measurements"]["gateArea"]["value"],
                        powerUw=pvt["averagePower"]["value"], delayPs=pvt["delay"]["value"])
    require(data.get("metrics") == expected, "optimizer metrics contradict verified evidence")
