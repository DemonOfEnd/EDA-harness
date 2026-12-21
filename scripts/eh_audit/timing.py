"""Verify the single-cell educational timing model and each reported OpenSTA path."""
from __future__ import annotations

from collections import defaultdict
import math
import re

from .common import decode, require


def library(raw, logic, expected, pairs):
    text = raw.decode()
    scalars = re.findall(r'values \("([^"]+)"\)', text)
    skeleton = re.sub(r'values \("[^"]+"\)', 'values ("#")', text)
    lines = ["library (eh_measured) {", ' delay_model : table_lookup; time_unit : "1ns"; voltage_unit : "1V";',
             ' current_unit : "1mA"; capacitive_load_unit (1,pf);']
    for side in ("rise", "fall"):
        lines += [f" input_threshold_pct_{side} : 50.0; output_threshold_pct_{side} : 50.0;",
                  f" slew_lower_threshold_pct_{side} : 20.0; slew_upper_threshold_pct_{side} : 80.0;"]
    lines += [" cell (EH_MEASURED) {"]
    ins = logic["inputs"]
    lines.extend(f"  pin ({pin}) {{ direction : input; }}" for pin in ins)
    quantities = []
    for j, out in enumerate(logic["outputs"]):
        terms = []
        for i, vector in enumerate(expected):
            if vector[j] == "1":
                literals = [name if bit == "1" else "!" + name for name, bit in zip(ins, f"{i:0{len(ins)}b}")]
                terms.append("(" + " * ".join(literals) + ")")
        lines.append(f'  pin ({out}) {{ direction : output; function : "{" + ".join(terms)}";')
        for pin in ins:
            arcs = pairs.get((pin, out))
            if not arcs:
                continue
            sense = {a["inputRises"] == a["outputRises"] for a in arcs}
            label = "non_unate" if len(sense) > 1 else "positive_unate" if True in sense else "negative_unate"
            lines.append(f'   timing () {{ related_pin : "{pin}"; timing_sense : {label}; timing_type : combinational;')
            for side in ("rise", "fall"):
                selected = [a for a in arcs if a["outputRises"] == (side == "rise")]
                require({a["corner"] for a in selected} == {"typical", "slow", "fast"}, "incomplete timing arc")
                for key, name in (("delayPs", f"cell_{side}"), ("slewPs", f"{side}_transition")):
                    quantities.append(max(a[key] for a in selected)/1000)
                    lines.append(f'    {name} (scalar) {{ values ("#"); }}')
            lines.append("   }")
        lines.append("  }")
    lines += [" }", "}"]
    require(skeleton == "\n".join(lines)+"\n" and len(scalars) == len(quantities) and
            all(abs(float(got)-want) < 1e-10 for got, want in zip(scalars, quantities)), "inconsistent Liberty model")


def one(pattern, text):
    matches = re.findall(pattern, text, re.M)
    require(len(matches) == 1, "missing or ambiguous path component " + pattern)
    return matches[0]


def paths(log, pairs):
    require(log.endswith("EH_STA_DONE\n") and "Warning:" not in log and "Error:" not in log and
            log.count("EH_STA_DONE") == 1, "incomplete OpenSTA log")
    slack = float(one(r"^worst slack max\s+(\S+)$", log))
    reports = re.split(r"^Startpoint: ", log, flags=re.M)
    require(not reports[0].strip() and len(reports) == len(pairs)+1, "wrong number of OpenSTA paths")
    budgets = []
    for (pin, out), report in zip(pairs, reports[1:], strict=True):
        require(report.startswith(f"{pin} (input port clocked by reference)\nEndpoint: {out} "
                                  "(output port clocked by reference)\nPath Group: reference\nPath Type: max\n"),
                "unexpected timing endpoints")
        demand = pairs[pin, out]
        delay = max(a["delayPs"] for a in demand) / 1000
        arrival, budget = 0.1+delay, 0.8-delay
        budgets.append(budget)
        def compare(value, wanted):
            require(abs(float(value)-wanted) <= 1.1e-6, f"invalid timing path {pin} to {out}")
        for title, increments in (("clock reference (rise edge)", [0, 1]), ("clock network delay (ideal)", [0, 0])):
            values = re.findall(r"^[ \t]*(\S+)[ \t]+(\S+)[ \t]+" + re.escape(title) + r"$", report, re.M)
            require(len(values) == 2, "wrong clock path")
            for i, (delta, stamp) in enumerate(values):
                compare(delta, increments[i])
                compare(stamp, i)

        def row(description, increment, total):
            measured, stamp, edge = one(r"^[ \t]*(\S+)[ \t]+(\S+)[ \t]+(?:([\^v]) )?" +
                                        re.escape(description) + r"$", report)
            compare(measured, increment)
            compare(stamp, total)
            return edge
        incoming = row("input external delay", 0.1, 0.1)
        outgoing = row("cell0/"+out+" (EH_MEASURED)", delay, arrival)
        require(incoming and incoming == row(pin+" (in)", 0, 0.1) and
                outgoing and outgoing == row(out+" (out)", 0, arrival) and
                any(t["inputRises"] == (incoming == "^") and t["outputRises"] == (outgoing == "^")
                    for t in demand), "inconsistent transition polarity")
        require(not row("clock reconvergence pessimism", 0, 1.0) and
                not row("output external delay", -0.1, 0.9), "incorrect timing constraint direction")
        for label, wanted in (("data arrival time", [arrival, -arrival]), ("data required time", [0.9, 0.9])):
            times = re.findall(r"^[ \t]*(\S+)[ \t]+"+label+"$", report, re.M)
            require(len(times) == 2, "wrong arrival or required time count")
            for actual, stamp in zip(times, wanted):
                compare(actual, stamp)
        reported, verdict = one(r"^[ \t]*(\S+)[ \t]+slack \((MET|VIOLATED)\)$", report)
        compare(reported, budget)
        require((float(reported) >= 0) == (verdict == "MET") == (budget >= 0), "inconsistent path slack")
        require(any(a["outputRises"] == (outgoing == "^") and abs(a["delayPs"]/1000-delay) <= 1.1e-6
                    for a in demand), "path polarity unavailable for maximum delay")
    require(budgets and math.isfinite(slack) and (slack >= 0) == (min(budgets) >= 0) and
            abs(slack-min(budgets)) <= 1.1e-6, "worst slack mismatch")
    return slack*1000


def audit_timing(get, logic, expected, records):
    stored = decode(get("transitions.json"))
    require(len(stored) == len(records) > 0, "missing or extra timing arcs")
    pairs = defaultdict(list)
    for found, want in zip(stored, records):
        require(found.keys() == want.keys(), "wrong transition fields")
        for field in want:
            if field in ("delayPs", "slewPs"):
                require(abs(float(found[field])-want[field]) < 1e-7, "transition measurement contradicts waveform")
            else:
                require(type(found[field]) is type(want[field]) and found[field] == want[field], "wrong transition")
        pairs[want["input"], want["output"]].append(want)
    library(get("measured.lib"), logic, expected, pairs)
    pins = logic["inputs"] + logic["outputs"]
    declarations = [(("input " if p in logic["inputs"] else "output ") + p) for p in pins]
    bindings = [f".{p}({p})" for p in pins]
    require(get("timing.v").decode() == f"module timing({', '.join(declarations)});\n"
            f"EH_MEASURED cell0({', '.join(bindings)});\nendmodule\n", "wrong timing netlist")
    require(get("timing.sdc").decode() == "create_clock -name reference -period 1.0\n"
            "set_input_delay 0.1 -clock reference [all_inputs]\nset_output_delay 0.1 -clock reference [all_outputs]\n"
            "set_input_transition 0.03 [all_inputs]\nset_load 0.010 [all_outputs]\n", "timing constraints changed")
    driver = ["read_liberty measured.lib", "read_verilog timing.v", "link_design timing",
              "read_sdc timing.sdc", "check_setup -verbose"]
    driver.extend(f"report_checks -from [get_ports {a}] -to [get_ports {b}] -path_delay max -digits 6" for a,b in pairs)
    driver.extend(["report_worst_slack -max -digits 6", "puts EH_STA_DONE", "exit"])
    require(get("timing.tcl").decode().splitlines() == driver, "wrong timing commands or path selection")
    slack = paths(get("timing.log").decode(), pairs)
    return dict(maxDelay=max(float(t["delayPs"]) for t in stored), slack=slack), len(pairs)
