"""Reconstruct the scalar Electric 9.08 schematic profile without opening an EDA process."""
from __future__ import annotations

from collections import Counter, defaultdict
import hashlib
import re

from .common import ELECTRIC, decode, require
from .formal import audit_formal
from .switches import audit_function, audit_switches, conduction

ID = r"[A-Za-z][A-Za-z0-9_]{0,47}"
COORD = r"-?[0-9]{1,6}(?:\.[0-9]{1,6})?"
PIN = r"pin@[0-9]{1,7}"
END = rf"(?:{PIN}|{ID})\|(?:{ID})?\|{COORD}\|{COORD}"
CELL = re.compile(rf"C({ID});1\{{sch\}}\|\|schematic\|[0-9]{{1,16}}\|[0-9]{{1,16}}\|")
WIRE = re.compile(rf"Awire\|(?:net@[0-9]{{1,7}}|{ID})\|(?:D5G1;)?\|\|[0-9]{{0,4}}\|{END}\|{END}")
JUNCTION = re.compile(rf"NWire_Pin\|{PIN}\|\|{COORD}\|{COORD}\|-0\.5\|-0\.5\|\|")
TRANSISTOR = re.compile(rf"NTransistor\|{ID}\|D5G1;\|{COORD}\|{COORD}\|\|\|(?:Y?R)?\|2?"
                        r"\|ATTR_length\(D5G1;\)D([0-9]{1,5})\.0\|ATTR_width\(D5G1;\)D([0-9]{1,5})\.0")
INSTANCE = re.compile(rf"I({ID});1\{{sch\}}\|{ID}\|D5G1;\|{COORD}\|{COORD}\|\|\|D5G4;")
EXPORT = re.compile(rf"E({ID})\|\|D5G2;\|{PIN}\|\|[IOPG]")
ROLES = dict(I="IN", O="OUT", P="PWR", G="GND")

# Active (non-comment) MoCMOS preamble, including scale and models, in the pinned export profile.
MODEL = "5cc5554577ca50628908567772914ef17edfdaa262fe23a4a2c0424fb54c6308"


def records(data, comment):
    require(0 < len(data) <= 4 * 1024**2 and b"\0" not in data, "invalid native artifact size or encoding")
    data = data.replace(b"\r\n", b"\n").replace(b"\r", b"\n")
    require(data.count(b"\n") + int(not data.endswith(b"\n")) <= 65000, "too many native records")
    for line in data.decode().split("\n"):
        require(len(line) <= 1024, "oversize native record")
        if line and not line.startswith(comment):
            yield line


class Cell:
    def __init__(self, name):
        self.name = name
        self.center = False
        self.pins = set()
        self.ports = {}
        self.children = {}
        self.transistors = {}
        self.arcs = []
        self.labels = defaultdict(set)

    def add(self, line):
        row = line.split("|")
        if line == "Ngeneric:Facet-Center|art@0||0|0||||AV":
            require(not self.center, "duplicate schematic center")
            self.center = True
        elif JUNCTION.fullmatch(line):
            require(row[1] not in self.pins, "duplicate wire pin")
            self.pins.add(row[1])
        elif match := TRANSISTOR.fullmatch(line):
            length, width = map(int, match.groups())
            require(1 <= width <= 10000 and 1 <= length <= 10000 and
                    len(self.transistors) < 512 and row[1] not in self.transistors, "invalid MOS device")
            self.transistors[row[1]] = ("P" if row[8] else "N", width, length)
        elif match := INSTANCE.fullmatch(line):
            require(len(self.children) < 64 and row[1] not in self.children, "invalid child instance")
            self.children[row[1]] = match[1]
        elif WIRE.fullmatch(line):
            first, last = tuple(row[5:7]), tuple(row[9:11])
            self.arcs.append((first, last))
            if not row[1].startswith("net@"):
                self.labels[first].add(row[1])
        elif match := EXPORT.fullmatch(line):
            require(match[1] not in self.ports and len(self.ports) < 20, "invalid schematic export")
            self.ports[match[1]] = ROLES[row[5]]
            self.labels[row[3], ""].add(match[1])
        else:
            raise ValueError("unrecognized schematic record")

    def connect(self, cells):
        """Trace only explicit endpoints. Crossing wires need a common pin to make contact."""
        require(self.center and bool(self.transistors) != bool(self.children) and
                self.ports.get("GND") == "GND" and self.ports.get("VDD") == "PWR" and
                set(self.ports.values()) == set(ROLES.values()) and
                sum(p in ("PWR", "GND") for p in self.ports.values()) == 2, "invalid cell interface")
        required = {(name, "") for name in self.pins}
        required.update((mos, pin) for mos in self.transistors for pin in "gsd")
        for inst, proto in self.children.items():
            require(proto in cells and not cells[proto].children, "unresolved or nested instance")
            required.update((inst, pin) for pin in cells[proto].ports)
        edges = defaultdict(list)
        for a, b in self.arcs:
            edges[a].append(b)
            edges[b].append(a)
        require(edges.keys() == required and self.labels.keys() <= required, "unknown or unconnected terminal")
        nets, names = {}, set()
        while required:
            stack = [required.pop()]
            group, labels = [], set()
            while stack:
                node = stack.pop()
                group.append(node)
                labels.update(self.labels.get(node, ()))
                for other in edges[node]:
                    if other in required:
                        required.remove(other)
                        stack.append(other)
            require(len(labels) == 1 and any(pin for _, pin in group), "unnamed, shorted or unused net")
            label = labels.pop()
            require(label.upper() not in names, "disconnected or aliased net")
            names.add(label.upper())
            nets.update(dict.fromkeys(group, label))
        self.devices = sorted((name, kind, nets[name, "g"], nets[name, "s"], nets[name, "d"], width, length)
                              for name, (kind, width, length) in self.transistors.items())
        self.bindings = {inst: {p: nets[inst, p] for p in cells[proto].ports}
                         for inst, proto in self.children.items()}
        names = self.children or self.transistors
        require(len({x.upper() for x in names}) == len(names), "case-insensitive instance alias")
        require(all(s != d for _, _, _, s, d, _, _ in self.devices), "shorted MOS channel")
        require(all(b["GND"] == "GND" and b["VDD"] == "VDD" for b in self.bindings.values()),
                "incorrect child supply binding")

    def expand(self, cells):
        if not self.children:
            return self.devices
        devices = []
        occupied = {net for pinmap in self.bindings.values() for net in pinmap.values()}
        for name, proto in self.children.items():
            wires = self.bindings[name].copy()
            for device, kind, g, s, d, width, length in cells[proto].devices:
                for local in (g, s, d):
                    if local not in wires:
                        private = f"{name}_{local}"
                        require(private not in occupied and re.fullmatch(ID, private), "ambiguous internal net")
                        wires[local] = private
                        occupied.add(private)
                require(len(devices) < 512 and re.fullmatch(ID, f"{name}_{device}"), "invalid expanded circuit")
                devices.append((f"{name}_{device}", kind, wires[g], wires[s], wires[d], width, length))
        require(len({m[0].upper() for m in devices}) == len(devices), "aliased expanded device")
        return sorted(devices)


def read_library(data, top):
    lines = records(data, "#")
    require(next(lines, None) == "Hdesign|9.08" and next(lines, None) == "Vschematic|sch", "unknown JELIB profile")
    cells, cell = {}, None
    for line in lines:
        if cell is None:
            match = CELL.fullmatch(line)
            require(match and len(cells) < 17 and match[1].upper() not in {n.upper() for n in cells},
                    "unexpected or duplicate schematic cell")
            cell = cells[match[1]] = Cell(match[1])
        elif line == "X":
            cell = None
        else:
            cell.add(line)
    require(cell is None and top in cells and set(cells[top].children.values()) == cells.keys() - {top},
            "incomplete or unused schematic cell")
    for item in cells.values():
        item.connect(cells)
    return cells


def circuit(cell, devices):
    lines = [f"cell\t{cell.name}"]
    lines.extend("mos\t" + "\t".join(map(str, m)) for m in devices)
    lines.extend(f"port\t{p}\t{role}" for p, role in sorted(cell.ports.items()))
    return "\n".join(lines) + "\n"


def hierarchy(root, cells):
    lines = [f"root\t{root.name}"]
    lines.extend(f"export\t{p}\t{role}" for p, role in sorted(root.ports.items()))
    for inst, proto in sorted(root.children.items()):
        lines.append(f"inst\t{inst}\t{proto}")
        lines.extend(f"bind\t{inst}\t{p}\t{net}" for p, net in sorted(root.bindings[inst].items()))
    for name in sorted(cells.keys() - {root.name}):
        lines.append(circuit(cells[name], cells[name].devices) + "end")
    return ("\n".join(lines) + "\n").encode()


def verify_export(data, root, cells):
    """Match the active SPICE statements as data only, including bulk contacts and positional bindings."""
    lines = [" ".join(line.split()) for line in records(data, "*") if line.strip()]
    start = next((i for i, line in enumerate(lines) if line.startswith(".SUBCKT ")), None)
    require(start and hashlib.sha256("\n".join(lines[:start]).encode()).hexdigest() == MODEL,
            "unexpected SPICE model or scale")
    body = []
    for line in lines[start:]:
        if line.startswith("+"):
            require(body and len(body[-1]) + len(line) <= 2048, "oversize SPICE continuation")
            body[-1] += " " + line[1:].lstrip()
        else:
            body.append(line)
    require(body and body.pop() == ".END", "unclosed SPICE deck")
    names = {name: name if name == root.name else "design__" + name for name in cells}
    ports = {name: sorted(cell.ports, key=str.lower) for name, cell in cells.items()}

    def node(net):
        return net.lower() if net in ("GND", "VDD") else net

    blocks = {}
    for name, cell in cells.items():
        head = " ".join([".SUBCKT", names[name], *map(node, ports[name])])
        devices = Counter()
        for dev, kind, gate, source, drain, width, length in cell.devices:
            bulk = "vdd" if kind == "P" else "gnd"
            devices[f"M{dev} {node(drain)} {node(gate)} {node(source)} {bulk} {kind} L={length} W={width}"] += 1
        for inst, proto in cell.children.items():
            pins = [node(cell.bindings[inst][p]) for p in ports[proto]]
            devices[" ".join(["X" + inst, *pins, names[proto]])] += 1
        require(head not in blocks, "aliased SPICE block")
        blocks[head] = (".ENDS " + names[name], devices)
    end = None
    for line in body:
        if end is None:
            require(line in blocks, "unexpected SPICE interface")
            end, devices = blocks.pop(line)
        elif line == end:
            require(not any(devices.values()), "missing SPICE devices")
            end = None
        else:
            require(devices[line] > 0, "SPICE device, terminal or dimension differs from JELIB")
            devices[line] -= 1
    require(end is None and not blocks, "missing or incomplete SPICE subcircuit")


def audit_schematic(evidence, raw, logic, expected, witness=None):
    checks = {c["name"]: c for c in evidence["checks"]}
    inputs = evidence["inputs"]
    if checks["reopen"]["status"] != "PASS" or checks["structure"]["status"] != "PASS":
        return {}
    spec = decode(raw(inputs["intent.json"]))
    name = spec["name"]
    cells = read_library(raw(inputs["design.jelib"]), name)
    root = cells[name]
    devices = root.expand(cells)
    nets = sorted({n for m in devices for n in m[2:5]})
    require(len({net.upper() for net in nets}) == len(nets) and root.ports.keys() <= set(nets),
            "aliased or missing expanded net")
    flat = circuit(root, devices).encode()
    require(raw(inputs["circuit.tsv"]) == flat == raw(inputs["extracted.tsv"]),
            "JELIB circuit and MOS projections disagree")
    verify_export(raw(inputs["design.spi"]), root, cells)
    contract = audit_function(spec, logic, expected, root.ports, devices, inputs, raw)
    require(evidence["technology"] == dict(id="educational-mocmos", version="9.08-level1-v1",
                                          manifest="5ebaf8f2b2f47e02b3416d46618dba0c5df2c4700970fe9c65066192ea433648")
            and inputs["technology.json"] == evidence["technology"]["manifest"], "unexpected technology profile")

    def artifacts(key):
        item = checks[key]
        config = item["configuration"]
        electric = key in ("reopen", "hierarchy", "schematic-drc")
        require(config.get("cell") == name and config.get("gate") == contract and
                (item["engine"], item["version"]) == (("electric", "9.08") if electric else ("eh-cmos", "1")) and
                (not electric or config.get("jar") == ELECTRIC), "wrong schematic provenance")
        files = {f["name"]: f["blob"]["hash"] for f in item["artifacts"]}
        require(len(files) == len(item["artifacts"]), "duplicate schematic output")
        return files

    reopened = artifacts("reopen")
    require(reopened.get("extracted.tsv") == inputs["extracted.tsv"] and
            reopened.keys() == {"extracted.tsv", "electric-read.log"}, "incomplete native read")
    log = raw(reopened["electric-read.log"]).decode().splitlines()
    require(log.count("Electric Version: 9.08") == log.count("Library Read found 0 errors, 0 warnings!") ==
            log.count("design.spi written") == log.count("Spice Output found 0 errors, 0 warnings!") == 1,
            "missing Electric read or export")
    if checks["schematic-drc"]["status"] == "PASS":
        require(raw(artifacts("schematic-drc")["drc.tsv"]) == b"schematic-drc\t0\t0\n" and
                log.count("   No errors found") == len(cells) and
                all(log.count(f"Checking schematic cell 'design:{n}{{sch}}'") == 1 for n in cells) and
                len(log) == 2*len(cells) + 4, "incomplete schematic DRC")

    hierarchical = bool(root.children)
    require(spec.get("hierarchical", False) is hierarchical and
            hierarchical == ("hierarchy" in checks) == ("hierarchy.tsv" in inputs) and
            (hierarchical or "plan.tsv" not in inputs), "inconsistent hierarchy classification")
    if hierarchical:
        structure = hierarchy(root, cells)
        require(checks["hierarchy"]["status"] == "PASS" and
                artifacts("hierarchy") == {"hierarchy.tsv": inputs["hierarchy.tsv"]} and
                raw(inputs["hierarchy.tsv"]) == structure and
                inputs.get("plan.tsv", inputs["hierarchy.tsv"]) == inputs["hierarchy.tsv"],
                "JELIB bindings and hierarchy disagree")

    files = artifacts("structure")
    nodes = 1 + len(root.pins) + len(root.children) + len(root.transistors)
    stats = f"stats\t{len(nets)}\t{nodes}\t{len(root.arcs)}\t{len(root.ports)}\t{len(devices)}\n"
    related = {k: inputs[k] for k in ("rtl.json", "reference.v", "mapping.json") if k in inputs}
    require("stats.tsv" in files and raw(files["stats.tsv"]) == stats.encode() and
            files == related | {"stats.tsv": files["stats.tsv"]} and
            checks["structure"]["observation"] == f"{len(devices)} MOS, {len(nets)} nets, {len(root.ports)} exports",
            "structural inventory differs from JELIB")
    result = dict(nativeSchematics=1, nativeMos=len(devices), hierarchyInstances=len(root.children), spiceExports=1)
    simulation = checks.get("simulation", {})
    tb = None
    if simulation.get("status") in ("PASS", "FAIL"):
        outputs = {a["name"]: a["blob"]["hash"] for a in simulation["artifacts"]}
        require(outputs.get("switches.v") == inputs["switches.v"] and "tb.v" in outputs, "missing switch simulation")
        tb = raw(outputs["tb.v"])
    result.update(audit_switches(devices, nets, root.ports, logic, expected, inputs, raw, tb))
    reports = {key: raw(artifacts(key)[key + ".json"]) for key in ("truth", "erc")}
    result["conductionVectors"] = conduction(root.ports, devices, logic, reports)
    result.update(audit_formal(devices, nets, logic, expected, spec["gate"], contract, checks, raw, witness))
    return result
