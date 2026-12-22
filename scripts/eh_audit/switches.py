"""Independent CMOS function contracts and Verilog projections for a native electrical graph."""
from __future__ import annotations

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
    reference = [f"module expected(input [{ni-1}:0] i, output reg [{no-1}:0] o);", "  always @* case(i)"]
    reference.extend(f"    {ni}'d{i}: o = {no}'b{bits};" for i, bits in enumerate(expected))
    reference.extend([f"    default: o = {no}'bx;", "  endcase", "endmodule", ""])
    require({"rtl.json", "reference.v"} <= inputs.keys() and raw(inputs["rtl.json"]) == encode(rtl).encode() and
            raw(inputs["reference.v"]) == "\n".join(reference).encode(), "wrong reference RTL")
    return {"referenceModels": 1}
