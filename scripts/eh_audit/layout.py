"""Read the bounded MoCMOS GDSII profile and check the Electric comparison reports."""
from __future__ import annotations

from collections import Counter
from decimal import Decimal
import hashlib
import re
import struct

from .common import decode, encode, require

ELECTRIC = "a4fabcedfb50cf8fb04d9e0f91be80c55c026f2f5c5b1214e493128f2b8e022c"
UNITS = bytes.fromhex("3e4189374bc6a7f03944b82fa09b5a53")
LAYERS = {25, 41, 42, 43, 44, 45, 46, 49, 50, 51}
REPORTS = {"layout-drc", "ncc", "gds-roundtrip"}


def rectangles(data):
    """Check record framing, layers and the four distinct corners of each BOUNDARY."""
    require(100 <= len(data) <= 4 * 1024**2, "invalid GDSII size")
    offset = 0

    def record(code, size):
        nonlocal offset
        require(offset + 4 <= len(data), "truncated GDSII header")
        length, tag = struct.unpack_from(">HH", data, offset)
        require(tag == code and length % 2 == 0 and offset + length <= len(data) and
                (length == size + 4 if size is not None else 6 <= length <= 52),
                f"invalid GDSII record at {offset}")
        offset += length
        return data[offset-length+4:offset]

    def name(code):
        value = record(code, None).removesuffix(b"\x00")
        require(re.fullmatch(rb"[A-Za-z][A-Za-z0-9_]{0,47}", value), "invalid GDSII identifier")

    require(record(0x0002, 2) == b"\x00\x03", "unexpected GDSII version")
    record(0x0102, 24)
    name(0x0206)
    require(record(0x0305, 16) == UNITS, "unexpected GDSII units")
    record(0x0502, 24)
    name(0x0606)
    shapes = []
    while data[offset:offset+4] == b"\x00\x04\x08\x00":
        require(len(shapes) < 32768, "GDSII shape limit")
        record(0x0800, 0)
        layer, = struct.unpack(">H", record(0x0D02, 2))
        require(layer in LAYERS and record(0x0E02, 2) == b"\x00\x00", "unsupported GDSII layer or datatype")
        points = list(struct.iter_unpack(">ii", record(0x1003, 40)))
        record(0x1100, 0)
        require(all(abs(n) <= 20_000_000 and n % 2 == 0 for p in points for n in p),
                "off-grid or out-of-range GDSII coordinate")
        corners = set(points[:4])
        xs, ys = {x for x, _ in corners}, {y for _, y in corners}
        require(points[0] == points[-1] and len(corners) == 4 and len(xs) == len(ys) == 2 and
                all(x == u or y == v for (x, y), (u, v) in zip(points, points[1:])),
                "expected closed orthogonal GDSII rectangle")
        shapes.append((layer, min(xs), min(ys), max(xs), max(ys)))
    record(0x0700, 0)
    record(0x0400, 0)
    require(shapes and not any(data[offset:]), "empty GDSII structure or extra data")
    return sorted(shapes)


def audit_layout(evidence, raw):
    checks = {c["name"]: c for c in evidence["checks"] if c["name"] in REPORTS}
    inputs = evidence["inputs"]
    if not any(c["status"] in ("PASS", "FAIL") for c in checks.values()):
        return {}
    require(checks.keys() == REPORTS and all(c["status"] in ("PASS", "FAIL") for c in checks.values()),
            "incomplete layout result")
    require({"layout.jelib", "layout.gds", "layout.json"} <= inputs.keys(), "missing layout input")
    top = decode(raw(inputs["intent.json"]))["name"]
    native = raw(inputs["layout.jelib"]).decode().splitlines()
    require([line for line in native if line.startswith("C")] == [f"C{top};1{{lay}}||mocmos|0|0|"],
            "unexpected layout cell or technology")
    expected = rectangles(raw(inputs["layout.gds"]))
    body = "\n".join(" ".join(map(str, shape)) for shape in expected)
    bounds = [fn(r[index] for r in expected) for fn, index in ((min, 1), (min, 2), (max, 3), (max, 4))]
    index = dict(top=top, schema=1, placement="mocmos-columns-v1", nativeHash=inputs["layout.jelib"],
                 gdsHash=inputs["layout.gds"], geometryHash=hashlib.sha256(body.encode()).hexdigest(),
                 rectangles=len(expected), layers=Counter(str(r[0]) for r in expected), boundingBoxNm=bounds)
    require(encode(index).encode() == raw(inputs["layout.json"]), "layout index differs from GDSII")
    shared = "electric-layout-check.log"
    artifacts = {}
    for name, check in checks.items():
        config = check["configuration"]
        require(check["engine"] == "electric" and check["version"] == "9.08" and
                config.get("jar") == ELECTRIC and config.get("technology") == "mocmos" and
                config.get("lambdaNm") == 200 and
                config.get("gds") == "single-structure rectangle multiset in 1 nm DBU, no labels" and
                config.get("ncc") == "flat top, exports, topology and exact W/L, three-terminal MOS",
                "unexpected layout verification configuration")
        files = {f["name"]: f["blob"]["hash"] for f in check["artifacts"]}
        required = {"gds.tsv", "native.gds", "roundtrip.gds"} if name == "gds-roundtrip" else {name+".tsv"}
        require(files.keys() == required | {shared} and len(files) == len(check["artifacts"]) and
                files[shared] == artifacts.get(shared, files[shared]), "inconsistent layout output set")
        artifacts.update(files)

    def lines(name):
        return raw(artifacts[name]).decode().splitlines()

    log = lines(shared)
    require(log.count("Electric Version: 9.08") == 1 and
            log.count("Library Read found 0 errors, 0 warnings!") == 2 and
            log.count("GDS Output found 0 errors, 0 warnings!") == 2 and
            log.count(f"Checking cell 'layout:{top}{{lay}}'") == 1 and
            log.count(f"Flat NCC top cells: cell 'design:{top}{{sch}}'  cell 'layout:{top}{{lay}}'") == 1 and
            all(log.count(f"{label}.gds written") == 1 for label in ("native", "roundtrip")) and
            not any("WARNING: GDS Export" in line for line in log), "missing Electric layout operations")

    drc = lines("layout-drc.tsv")
    counts = drc and re.fullmatch(r"layout-drc\t(0|[1-9]\d{0,8})\t(0|[1-9]\d{0,8})", drc[0], re.ASCII)
    require(counts, "invalid layout DRC report")
    errors, warnings = counts.groups()
    clean = errors == warnings == "0"
    x0, y0, x1, y1 = bounds
    area = Decimal((x1-x0)*(y1-y0)) / 1_000_000
    item = checks["layout-drc"]
    require(clean == (item["status"] == "PASS") and
            (not clean or (len(drc) == 1 and log.count("\tNo errors/warnings found") == 1)) and
            item["observation"] == f"Layout DRC errors={errors}, warnings={warnings}" and
            item["measurements"] == {"gdsBoundingBox": {"unit": "um^2", "value": area}},
            "layout DRC or footprint contradicts evidence")

    ncc = lines("ncc.tsv")
    fields = ncc[0].split("\t") if len(ncc) == 1 else []
    require(len(fields) == 5 and fields[0] == "ncc" and set(fields[1:]) <= {"true", "false"},
            "invalid NCC report")
    _, overall, ports, nets, sizes = fields
    matched = all(value == "true" for value in (overall, ports, nets, sizes))
    summary = [line for line in log if line.startswith("Summary for all cells:")]
    item = checks["ncc"]
    require(len(summary) == 1 and matched == (item["status"] == "PASS") ==
            (summary == ["Summary for all cells: exports match, topologies match, sizes match"]) and
            item["observation"] == f"Exports match={ports}, topology={nets}, sizes={sizes}" and
            not item["measurements"], "NCC verdict contradicts comparison")

    regenerated = rectangles(raw(artifacts["native.gds"]))
    reimported = rectangles(raw(artifacts["roundtrip.gds"]))
    first, second = (str(other == expected).lower() for other in (regenerated, reimported))
    report = f"gds\t{len(expected)}\t{len(regenerated)}\t{len(reimported)}\t{first}\t{second}"
    item = checks["gds-roundtrip"]
    require(lines("gds.tsv") == [report] and (item["status"] == "PASS") == (first == second == "true") and
            item["observation"] == f"{len(expected)} rectangles. Native match={first}, reimport match={second}" and
            not item["measurements"], "GDSII geometry and round-trip report disagree")
    return {"layoutReports": 1, "gdsRectangles": len(expected)}
