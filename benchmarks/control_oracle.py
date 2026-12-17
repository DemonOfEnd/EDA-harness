"""Independent finite CMOS reference. No expected values from the Kotlin generator or proof."""
from __future__ import annotations

import itertools


def check(ok, reason):
    if not ok:
        raise ValueError(reason)


def expected(gate):
    if gate in ("INV", "BUFFER"):
        return ["1", "0"] if gate == "INV" else ["0", "1"]
    table = []
    for a, b in itertools.product((0, 1), repeat=2):
        value = {"NAND2": 1-a*b, "NOR2": int(a+b == 0), "AND2": a*b, "OR2": int(a+b > 0),
                 "XOR2": int(a != b), "XNOR2": int(a == b)}[gate]
        table.append(str(value))
    return table


def netlist(tsv):
    """Treat all switch channels as undirected. Accept only the known, bounded holdout interface."""
    devices, ports, identifiers = [], {}, set()
    rows = tsv.strip().splitlines()
    check(rows and rows[0].startswith("cell\t"), "missing cell")
    for line in rows[1:]:
        parts = line.split("\t")
        if parts[0] == "mos":
            _, name, kind, gate, source, drain, width, length = parts
            check(name not in identifiers and kind in ("P", "N") and int(width) > 0 and
                  int(length) == 2 and source != drain, "malformed transistor")
            identifiers.add(name)
            devices.append((kind, gate, source, drain))
        elif parts[0] == "port":
            _, name, role = parts
            check(name not in ports, "repeated port")
            ports[name] = role
        else:
            raise ValueError("unexpected record")
    inputs = sorted(k for k, v in ports.items() if v == "IN")
    check(inputs in (["A"], ["A", "B"]) and ports == dict(VDD="PWR", GND="GND", Y="OUT",
          **{i: "IN" for i in inputs}) and 2 <= len(devices) <= 64, "unexpected interface")
    return inputs, devices


def solve(tsv):
    """Enumerate all internal gate assignments, retain exactly one physically consistent DC state."""
    inputs, devices = netlist(tsv)
    unknown = sorted({gate for _, gate, _, _ in devices} - {"VDD", "GND"} - set(inputs))
    check(len(unknown) <= 12, "oracle bound exceeded")
    observed = []
    for bits in itertools.product((0, 1), repeat=len(inputs)):
        stable = []
        for trial in itertools.product((0, 1), repeat=len(unknown)):
            state = {"GND": 0, "VDD": 1, **dict(zip(inputs, bits)), **dict(zip(unknown, trial))}
            channels = {}
            for kind, gate, left, right in devices:
                if state[gate] == int(kind == "N"):
                    channels.setdefault(left, set()).add(right)
                    channels.setdefault(right, set()).add(left)

            def reach(rail):
                queue, seen = [rail], {rail}
                while queue:
                    for contact in channels.get(queue.pop(), ()):
                        if contact not in seen:
                            seen.add(contact)
                            queue.append(contact)
                return seen

            high, low = reach("VDD"), reach("GND")
            if high & low or (high | low).intersection(inputs):
                continue
            if not set(unknown + ["Y"]) <= (high | low):
                continue
            if all(state[k] == int(k in high) for k in unknown):
                stable.append("1" if "Y" in high else "0")
        check(len(stable) == 1, "no unique static solution")
        observed.append(stable[0])
    return observed
