"""Independent CMOS function contracts and Verilog projections for a native electrical graph."""
from __future__ import annotations

from collections import Counter, defaultdict
import re

from .common import decode, digest, encode, require


def interface(gate):
    if isinstance(gate, dict):
        ins, outs, rows = gate["inputs"], gate["outputs"], gate["rows"]
        require(gate.keys() == {"schema", "inputs", "outputs", "rows"} and type(gate["schema"]) is int and
                gate["schema"] == 1 and 1 <= len(ins) <= 4 and 1 <= len(outs) <= 3 and
                all(re.fullmatch(r"[A-Z][A-Z0-9_]{0,15}", pin) and not re.match(r"(?:EH_|U[0-9]+_)", pin)
                    for pin in ins + outs) and len(rows) == 1 << len(ins) and
                all(re.fullmatch(f'[01]{{{len(outs)}}}', row) for row in rows) and
                all(len(set(column)) == 2 for column in zip(*rows)) and
                all(any(rows[i] != rows[i ^ (1 << bit)] for i in range(len(rows))) for bit in range(len(ins))),
                "unsupported function table")
        return ins, outs, rows
    if gate in ("INV", "BUFFER"):
        return ["A"], ["Y"], list("10" if gate == "INV" else "01")
    if gate in ("HALF_ADDER", "FULL_ADDER"):
        pins = ["A", "B"] if gate == "HALF_ADDER" else ["A", "B", "CIN"]
        return pins, ["SUM", "COUT"], [format(i.bit_count(), "02b")[::-1] for i in range(1 << len(pins))]
    if gate == "MUX2":
        return ["A", "B", "S"], ["Y"], [word[int(word[2])] for word in (f"{i:03b}" for i in range(8))]
    binary = dict(AND2="0001", OR2="0111", XOR2="0110", NAND2="1110", NOR2="1000", XNOR2="1001")
    require(gate in binary, "unsupported gate contract")
    return ["A", "B"], ["Y"], list(binary[gate])


def audit_function(spec, logic, expected, ports, devices, inputs, raw):
    gate = spec["gate"]
    ins, outs, rows = interface(gate)
    require(len(set(ins + outs + ["GND", "VDD"])) == len(ins) + len(outs) + 2 and
            ports == dict.fromkeys(ins, "IN") | dict.fromkeys(outs, "OUT") | dict(GND="GND", VDD="PWR") and
            logic["inputs"] == ins and logic["outputs"] == outs and expected == rows and
            raw(inputs["constraints.json"]) == encode(dict(expectedRows=rows, requiredOutputs=outs)).encode(),
            "native ports, logic order or requirements disagree with the function")
    arch = decode(raw(inputs["architecture.json"]))
    topology = arch["topology"]
    require(spec["schema"] == 1 and spec["topology"] in ("STATIC", "NAND", "NOR") and
            topology in (spec["topology"], "EXPLICIT") and
            all(type(spec[k]) is int and 1 <= spec[k] <= 10000 for k in ("length", "nWidth", "pWidth")) and
            arch == dict(top=spec["name"], function=gate, ports=ports, topology=topology, truth=rows),
            "architecture contradicts intent")
    if topology != "EXPLICIT":
        require(all(m[5:] == (spec[m[1].lower() + "Width"], spec["length"]) for m in devices),
                "native sizes disagree with intent")
    return "TABLE/" + digest(gate) if isinstance(gate, dict) else gate


def reference_model(ni, no, rows, dut=False):
    tag = "dut" if dut else "expected"
    drive = ", output drive_fault" if dut else ""
    lines = [f"module {tag}(input [{ni-1}:0] i, output reg [{no-1}:0] o{drive});"]
    if dut:
        lines.append("  assign drive_fault = 1'b0;")
    lines.append("  always @* case(i)")
    lines.extend(f"    {ni}'d{i}: o = {no}'b{word};" for i, word in enumerate(rows))
    lines.extend([f"    default: o = {no}'bx;", "  endcase", "endmodule", ""])
    return "\n".join(lines)


def audit_switches(devices, nets, ports, logic, expected, inputs, raw, tb):
    ins, outs = logic["inputs"], logic["outputs"]
    ni, no = len(ins), len(outs)
    wires = {n: f"w{i}" for i, n in enumerate(nets)} | dict(GND="gnd", VDD="vdd")
    wires.update({pin: f"i[{i}]" for i, pin in enumerate(reversed(ins))})
    wires.update({pin: f"o[{i}]" for i, pin in enumerate(reversed(outs))})
    circuit = [f"module switches(input [{ni-1}:0] i, output [{no-1}:0] o);", "  supply1 vdd; supply0 gnd;"]
    circuit.extend(f"  wire {wires[n]};" for n in nets if n not in ports)
    for i, (_, kind, gate, source, drain, _, _) in enumerate(devices):
        circuit.append(f"  {kind.lower()}mos t{i} ({wires[drain]}, {wires[source]}, {wires[gate]});")
    require(raw(inputs["switches.v"]) == ("\n".join(circuit) + "\nendmodule\n").encode(),
            "switch model does not represent the schematic")
    if tb is not None:
        lines = ["module tb;", f"  reg [{ni-1}:0] i; wire [{no-1}:0] o;", "  switches dut (.i(i), .o(o));",
                 "  initial begin", '    $dumpfile("trace.vcd"); $dumpvars(0, tb);']
        lines.extend(f"""    i = {ni}'d{i}; #10; $display("EH_ROW %b %b",i,o);""" for i in range(len(expected)))
        lines.extend(['    $display("EH_DONE"); $finish;', "  end", "endmodule", ""])
        require(tb == "\n".join(lines).encode(), "unexpected Icarus switch stimulus")
    if not {"rtl.json", "reference.v"} & inputs.keys():
        return {"legacySwitchModels": 1}
    rtl = dict(schema=1, encoding="msb-first-case-v1", module="expected", inputs=ins, outputs=outs,
               branches=[dict(input=i, bits=bits) for i, bits in enumerate(expected)])
    require({"rtl.json", "reference.v"} <= inputs.keys() and raw(inputs["rtl.json"]) == encode(rtl).encode() and
            raw(inputs["reference.v"]) == reference_model(ni, no, expected).encode(), "wrong reference RTL")
    return {"referenceModels": 1}


def conduction(ports, devices, logic, reports):
    """Solve bidirectional conducting components without relying on the simulator or the formal model."""
    require(logic.get("method") == "bidirectional-static-switch-v1" and
            logic.keys() == {"method", "inputs", "outputs", "rows"}, "unexpected switch analysis")
    usage = Counter(n for m in devices for n in m[2:5])
    issues = {f"DANGLING:{net}" for net, degree in usage.items() if degree == 1 and net not in ports}
    for dev, kind, gate, source, drain, _, _ in devices:
        if gate in (source, drain):
            issues.add(f"GATE_CHANNEL_ALIAS:{dev}")
        if any(ports.get(n) == "IN" for n in (source, drain)):
            issues.add(f"INPUT_DRIVEN:{dev}")
        if ("GND" if kind == "P" else "VDD") in (source, drain):
            issues.add(f"INCORRECT_RAIL:{dev}")

    observed = {m[2] for m in devices} | set(logic["outputs"])
    for row in logic["rows"]:
        word = row["input"]
        drivers = dict(GND="0", VDD="1") | dict(zip(logic["inputs"], word, strict=True))
        known = drivers.copy()
        while True:
            # Add channels only when their controlling voltage is known. A crossing
            # or a disconnected internal node supplies no voltage.
            edges = defaultdict(list)
            for _, kind, gate, source, drain, _, _ in devices:
                if known.get(gate) == ("0" if kind == "P" else "1"):
                    edges[source].append(drain)
                    edges[drain].append(source)
            conflicts, visited, new = [], set(), {}
            for origin in drivers:
                if origin in visited:
                    continue
                group, stack = {origin}, [origin]
                while stack:
                    for net in edges[stack.pop()]:
                        if net not in group:
                            group.add(net)
                            stack.append(net)
                visited.update(group)
                values = {drivers[net] for net in group if net in drivers}
                if len(values) > 1:
                    conflicts.append(group)
                else:
                    new.update(dict.fromkeys(group - known.keys(), values.pop()))
            known.update(new)
            if conflicts or not new:
                break
        output = "".join(known.get(n, "z") for n in logic["outputs"])
        # A conflict is attached to one representative of its component. Neither
        # discovery order nor the choice of a particular disjoint-set root is contractual.
        labels = {s.removeprefix("CONTENTION:") for s in row["violations"] if s.startswith("CONTENTION:")}
        require(len(labels) == len(conflicts) and all(len(group & labels) == 1 for group in conflicts),
                "incorrect conflicting supply component")
        problems = sorted([f"CONTENTION:{n}" for n in labels] +
                          [f"FLOATING:{n}" for n in observed - known.keys()])
        require(row == dict(input=word, output=output, violations=problems), "incorrect MOS conduction result")
        issues.update(f"{word}:{v}" for v in problems)
    require(reports["truth"] == encode(logic).encode() and reports["erc"] == encode(sorted(issues)).encode(),
            "truth or ERC report disagrees with native conduction")
    return len(logic["rows"])
