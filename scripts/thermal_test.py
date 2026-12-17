#!/usr/bin/env python3
"""Prove domain isolation, transactional editing, memory, checks, DAG and restore with Electric absent."""
from pathlib import Path
import math
import tempfile
from protocol_test import Client, ROOT
from tasks_test import wait


def run(work):
    options = ["--electric", str(work / "absent.jar")]
    p = "package"
    params = dict(name="package", ambientK=300.0, limitK=350,
                  nodes=[dict(id="die", powerW=2), dict(id="case", powerW=1, sinkKPerW=8.0)],
                  links=[dict(a="die", b="case", resistanceKPerW=4.0)])
    with Client(work, options) as c:
        caps = c.call("engine_capabilities")
        states = {b["id"]: b for b in caps["backends"]}
        assert not caps["electric"]["available"] and not states["electric"]["available"]
        assert states["thermal-steady"]["available"] and states["thermal-steady"]["domains"] == ["thermal"]
        c.call("project_open", project=p)
        c.call("thermal_create", project=p, idempotencyKey="floating", **dict(params, links=[]), error="INVALID_INPUT")
        c.call("thermal_create", project=p, idempotencyKey="string", **dict(params, ambientK="300"), error="INVALID_INPUT")
        c.call("thermal_create", project=p, idempotencyKey="untrusted", **dict(params, execute="echo"), error="INVALID_INPUT")
        task = c.call("task_submit", project=p, idempotencyKey="first", operation="thermal_create", arguments=params)
        value = wait(c, p, task["id"])["result"]
        pub = value["publication"]
        base = pub["revision"]
        assert value["verification"]["accepted"] and value["verification"]["checks"]["reference-solve"]["status"] == "PASS"
        original = c.call("design_inspect", project=p)
        assert math.isclose(original["temperatureK"]["die"], 332.0) and math.isclose(original["temperatureK"]["case"], 324.0)
        c.call("revision_checkpoint", project=p, checkpoint="known", revision=base)
        query = c.call("project_query", project=p, operation="path", relation="conducts",
                       start="node/die", destination="air")
        assert query["path"] == ["node/die", "link/0", "node/case", "air"]
        c.call("design_patch", project=p, base=base, nWidth=6, idempotencyKey="wrong", error="CONFLICT")
        c.call("thermal_patch", project=p, base=base, idempotencyKey="loosen", limitK=2000, error="INVALID_INPUT")
        c.call("simulate", project=p, analysis="DIGITAL", error="UNSUPPORTED")
        assert c.call("simulate", project=p, analysis="STEADY_STATE")["accepted"]
        rejected = c.call("thermal_patch", project=p, base=base, idempotencyKey="heat",
                          powers=[dict(id="die", powerW=6)], error="VERIFICATION_FAILED")
        details = c.call("project_context", project=p, proof=rejected["details"]["proof"])
        assert details["statuses"]["temperature-limit"] == "FAIL" and not details["published"]
        assert details["statuses"]["reference-solve"] == details["statuses"]["power-balance"] == "PASS"
        assert c.call("project_state", project=p)["head"]["revision"] == base
        assert c.call("memory_query", project=p, kind="FAILURE")[0]["trust"] == "REJECTED"
        edited = dict(project=p, base=base, idempotencyKey="cool", powers=[dict(id="die", powerW=1.5)])
        result = c.call("thermal_patch", **edited)
        second = result["publication"]["revision"]
        assert c.call("thermal_patch", **edited) == result
        assert math.isclose(c.call("design_inspect", project=p)["temperatureK"]["die"], 326.0)
        check = c.call("verify", project=p, mode="SIGN_OFF", revision=second)
        assert check["accepted"] and math.isclose(check["checks"]["hot-corner"]["measurements"]["peak"]["value"], 336.46)
        delta = c.call("project_context", project=p, since=base, focus="node/die")
        assert delta["delta"]["changed"] == ["node/case", "node/die"]
        assert delta["requirements"]["constraints.json"]["limitK"] == 350
        assert delta["technology"]["id"] == "thermal-lumped"
        assert all(m["technologyManifest"] == delta["technology"]["manifest"] for m in c.call("memory_query", project=p))
        c.call("design_export", project=p, artifact="temperatures.json", file="readings.json")
        assert (work / "exports/readings.json").is_file()
    with Client(work, options) as c:
        restored = c.call("revision_restore", project=p, idempotencyKey="return", base=second, checkpoint="known")
        assert restored["publication"]["sequence"] == 3
        assert c.call("design_inspect", project=p)["temperatureK"] == original["temperatureK"]
        assert c.call("design_compare", project=p, first=base, second=restored["publication"]["revision"]) == {}
        print("Thermal MCP verified without Electric. Initial 332 K, cooled 326 K, hot corner 336.46 K, rollback 332 K.")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(dir=ROOT / ".work",prefix="thermal-") as directory:
        run(Path(directory))
