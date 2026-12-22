"""Replay the closed dual-rail proof profile from native MOS terminals, including failing SAT words."""
from __future__ import annotations

from collections import Counter, defaultdict

from .common import require
from .switches import reference_model

EQY = """[gold]
read_verilog expected.v
prep -top dut
memory_map
opt_clean

[gate]
read_verilog actual.v
prep -top dut
memory_map
opt_clean

[collect dut]
group o drive_fault

[strategy local]
use sat
depth 1
"""
SBY = """[options]
mode prove
depth 2

[engines]
smtbmc z3

[script]
read -formal proof.v
prep -top contract
memory_map
opt_clean

[files]
proof.v
"""


def equations(devices, nets, inputs, outputs, rows):
    """Build the reachable rail equations and evaluate all words in parallel as bit masks."""
    mask = (1 << len(rows)) - 1
    indices = {n: i for i, n in enumerate(nets)}
    names, values = {}, {}
    for net, high in (("GND", 0), ("VDD", 1)):
        for side in "PN":
            level = high if side == "P" else 1 - high
            values[net, side] = level * mask
            names[net, side] = f"1'b{level}"
    for i, pin in enumerate(reversed(inputs)):
        names[pin, "P"], names[pin, "N"] = f"i[{i}]", f"(~i[{i}])"
        bits = sum(1 << word for word in range(len(rows)) if word & (1 << i))
        values[pin, "P"], values[pin, "N"] = bits, bits ^ mask
    drivers = defaultdict(list)
    for _, kind, gate, source, drain, _, _ in devices:
        drivers[drain, kind].append(((gate, "P"), (source, kind)))
    observed = sorted((set(outputs) | {m[2] for m in devices}) - set(inputs) - {"GND", "VDD"})
    pending = set()
    stack = [(net, side) for net in observed for side in "PN"]
    while stack:
        key = stack.pop()
        if key in values or key in pending:
            continue
        pending.add(key)
        for ctrl, path in drivers[key]:
            stack.extend((ctrl, path))

    wires, assignments = set(), []
    while pending:
        ready = {key for key in pending if all(c in values and p in values for c, p in drivers[key])}
        require(ready, "feedback in a combinational rail proof")
        for key in ready:
            net, side = key
            up = side == "P"
            if up and net in outputs:
                name = f"o[{len(outputs)-1-outputs.index(net)}]"
            else:
                name = ("w" if up else "l") + str(indices[net])
                wires.add(f"  wire {name};")
            names[key] = name
            result, terms = 0, []
            for ctrl, path in drivers[key]:
                enable = values[ctrl] ^ (mask if up else 0)
                result |= enable & values[path]
                condition = ("~" if up else "") + names[ctrl]
                terms.append(f"({condition} & {names[path]})")
            values[key] = result
            expression = " | ".join(terms) or "1'b0"
            assignments.append(f"  assign {name} = {expression};")
        pending -= ready
    fault, wrong, tests = 0, 0, []
    for net in observed:
        fault |= mask ^ values[net, "P"] ^ values[net, "N"]
        tests.append(f"({names[net, 'P']} == {names[net, 'N']})")
    for j, pin in enumerate(outputs):
        expected = sum(1 << idx for idx, bits in enumerate(rows) if bits[j] == "1")
        wrong |= expected ^ values[pin, "P"]
    assignments.append("  assign drive_fault = " + " | ".join(tests) + ";")
    return Counter([*wires, *assignments]), fault, wrong


def assertion(gate, rows, ni, no):
    if isinstance(gate, str):
        return dict(INV="~i[0]", BUFFER="i[0]", NAND2="~&i", NOR2="~|i", AND2="&i", OR2="|i", XOR2="^i",
                    XNOR2="~^i", MUX2="i[0] ? i[1] : i[2]", HALF_ADDER="{^i, &i}",
                    FULL_ADDER="{^i, (i[0] & i[1]) | (i[1] & i[2]) | (i[0] & i[2])}")[gate]
    expressions = []
    for bit in range(no):
        terms = [f"(i == {ni}'d{i})" for i, row in enumerate(rows) if row[bit] == "1"]
        expressions.append("(" + " | ".join(terms) + ")")
    return "{" + ", ".join(expressions) + "}"


def audit_formal(devices, nets, logic, rows, gate, contract, checks, raw, witness):
    jobs = {k: v for k, v in checks.items() if k in ("equivalence", "properties", "partition-equivalence")
            and v["status"] in ("PASS", "FAIL") and v["configuration"].get("model") == "static-cmos-rails-v2"}
    if not jobs:
        return {}
    inputs, outputs = logic["inputs"], logic["outputs"]
    ni, no = len(inputs), len(outputs)
    statements, fault, wrong = equations(devices, nets, inputs, outputs, rows)
    miter = f"""module miter(input [{ni-1}:0] i, output drive_fault, logic_fault, mismatch);
  wire [{no-1}:0] a, b;
  actual left (.i(i), .o(a), .drive_fault(drive_fault)); expected right (.i(i), .o(b));
  assign logic_fault = |(a ^ b);
  assign mismatch = drive_fault | logic_fault;
endmodule
"""
    prop = f"""module contract(input [{ni-1}:0] i);
  wire [{no-1}:0] observed;
  wire drive_fault;
  actual instance0(.i(i), .o(observed), .drive_fault(drive_fault));
  always @* assert(!drive_fault && observed == ({assertion(gate, rows, ni, no)}));
endmodule
"""

    def check_module(source, name, suffix):
        require(len(source) <= 1024**2 and source.count("\n") <= 8192, "oversize formal source")
        header, _, body = source.partition("\n")
        active, separator, extra = body.partition("endmodule\n")
        require(header == f"module {name}(input [{ni-1}:0] i, output [{no-1}:0] o, output drive_fault);" and
                separator and active.endswith("\n") and extra == suffix and
                Counter(active[:-1].split("\n")) == statements, "wrong CMOS equations or formal boundary")

    for name, check in jobs.items():
        files = {f["name"]: f["blob"]["hash"] for f in check["artifacts"]}
        config = check["configuration"]

        def text(filename):
            require(filename in files, f"missing formal artifact {filename}")
            return raw(files[filename]).decode()

        require((check["status"] == "PASS") == (fault == wrong == 0),
                "formal verdict contradicts independently evaluated rail equations")
        if name == "equivalence":
            require(text("reference.v") == reference_model(ni, no, rows), "SAT specification changed")
            check_module(text("proof.v"), "actual", reference_model(ni, no, rows) + miter)
            if check["status"] == "FAIL":
                require(witness, "missing rail counterexample")
                vector = int(witness["i"], 2)
                require(witness["drive_fault"] == str((fault >> vector) & 1) and
                        witness["logic_fault"] == str((wrong >> vector) & 1),
                        "SAT witness disagrees with rail values at its input")
        elif name == "properties":
            require(config.get("contract") == contract and config.get("method") == "smtbmc-k-induction" and
                    config.get("depth") == 2 and text("verify.sby") == SBY, "SBY job changed")
            check_module(text("proof.v"), "actual", prop)
        else:
            require(config.get("contract") == contract and config.get("method") == "partition-sat" and
                    config.get("depth") == 1 and text("verify.eqy") == EQY and text("expected.v") == reference_model(ni, no, rows, dut=True),
                    "EQY job or gold model changed")
            check_module(text("actual.v"), "dut", "")
    return {"directedVectors": len(rows)}
