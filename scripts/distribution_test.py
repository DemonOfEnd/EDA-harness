#!/usr/bin/env python3
"""Check an installed Gradle distribution independently of Gradle and compare two builds."""
from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path
import re
import xml.etree.ElementTree as ET
import zipfile

from fetch import ROOT, WRAPPER, digest, validate

BASE = Path("harness/build/install/engineering-harness")
MODULES = ("kernel", "storage", "execution", "thermal", "electric-worker", "vlsi", "harness")
LAUNCHERS = ("engineering-harness", "engineering-harness.bat")


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def runtime():
    locked = set()
    for line in (ROOT / "harness/gradle.lockfile").read_text().splitlines():
        if line.startswith("#") or not line:
            continue
        key, configs = line.split("=")
        if key != "empty" and "runtimeClasspath" in configs.split(","):
            locked.add(tuple(key.split(":")))
    tree = ET.parse(ROOT / "gradle/verification-metadata.xml")
    components = {tuple(node.attrib[k] for k in ("group", "name", "version")): node
                  for node in tree.findall(".//{*}component")}
    result = {}
    for key in sorted(locked):
        group, name, version = key
        require(key in components, f"Missing checksums for {key}")
        # BOMs and the metadata-only roots of Kotlin Multiplatform variants are not runtime files.
        if name.endswith("-bom") or (group, name + "-jvm", version) in locked:
            continue
        filename = f"{name}-{version}.jar"
        artifacts = [a for a in components[key].findall("{*}artifact") if a.get("name") == filename]
        require(len(artifacts) == 1 and filename not in result, f"Ambiguous or missing JAR {key}")
        sums = artifacts[0].findall("{*}sha256")
        require(len(sums) == 1 and re.fullmatch("[0-9a-f]{64}", sums[0].attrib["value"]),
                f"Expected unique SHA-256 for {key}")
        result[filename] = sums[0].attrib["value"]
    require(result, "Empty runtime")
    return result


def junit_inventory(root, modules=MODULES):
    """Match Gradle's JUnit XML to the project's single-class, zero-argument @Test sources."""
    suites = cases = 0
    for module in modules:
        expected = {}
        for kind, extension in (("java", "java"), ("kotlin", "kt")):
            base = root / module / "src/test" / kind
            for source in base.rglob(f"*Test.{extension}"):
                name = ".".join(source.relative_to(base).with_suffix("").parts)
                content = source.read_text(encoding="utf-8")
                methods = re.findall(r"(?m)^\s*@Test\s+(?:void|fun)\s+([A-Za-z_]\w*)\s*\(\s*\)", content)
                require(name not in expected and methods and len(set(methods)) == len(methods) ==
                        len(re.findall(r"(?m)^\s*@Test\b", content)), f"Review test discovery for {name}")
                expected[name] = {m + "()" for m in methods}
        directory = root / module / "build/test-results/test"
        files = {f.name: f for f in directory.glob("TEST-*.xml")}
        require(expected and files.keys() == {f"TEST-{name}.xml" for name in expected},
                f"Missing or unexpected JUnit suites in {module}")
        for name, names in expected.items():
            path = files[f"TEST-{name}.xml"]
            require(path.is_file() and not path.is_symlink() and path.stat().st_size <= 16 * 1024**2,
                    f"Invalid JUnit report for {name}")
            xml = path.read_bytes()
            require(b"<!DOCTYPE" not in xml, f"Unexpected document type in {name}")
            try:
                suite = ET.fromstring(xml)
            except ET.ParseError as error:
                raise SystemExit(f"Unreadable JUnit report for {name}") from error
            tests = suite.findall("testcase")
            require(suite.tag == "testsuite" and suite.get("name") == name and
                    suite.get("tests") == str(len(tests)) and len(tests) == len(names) and
                    all(suite.get(key) == "0" for key in ("errors", "failures", "skipped")) and
                    {t.get("name") for t in tests} == names and all(t.get("classname") == name for t in tests) and
                    not any(e.tag in {"failure", "error", "skipped"} for e in suite.iter()),
                    f"Incomplete, failed or skipped JUnit cases in {name}")
            suites += 1
            cases += len(tests)
    return suites, cases


def launchers(root, jars):
    if os.name == "posix":
        require(os.access(root / "bin" / LAUNCHERS[0], os.X_OK), "Unix launcher is not executable")
    ordered = []
    for name, prefix, delimiter, lib in zip(LAUNCHERS, ("CLASSPATH=", "set CLASSPATH="),
                                             (":", ";"), ("$APP_HOME/lib/", "%APP_HOME%\\lib\\")):
        lines = (root / "bin" / name).read_text().splitlines()
        paths = [line[len(prefix):] for line in lines if line.startswith(prefix)]
        require(len(paths) == 1, f"Missing or ambiguous classpath in {name}")
        entries = paths[0].split(delimiter)
        require(len(entries) == len(jars) and set(entries) == {lib + jar for jar in jars},
                f"Unexpected or missing classpath entries in {name}")
        ordered.append([s[len(lib):] for s in entries])
    require(ordered[0] == ordered[1], "Different launcher search order")


def inventory(root):
    require(root.is_dir() and not root.is_symlink(), f"Missing or aliased installDist at {root}")
    for subdir in ("bin", "lib"):
        folder = root / subdir
        require(folder.is_dir() and not folder.is_symlink(), f"Missing or aliased {subdir}")
        for path in folder.iterdir():
            require(not path.is_symlink() and path.is_file(), f"Unexpected path {path.name}")
    external = runtime()
    jars = set(external)
    for name, expected in external.items():
        validate(root / "lib" / name, expected)
    for module in MODULES:
        files = [p for p in (root / "lib").glob(f"{module}-*.jar")
                 if re.fullmatch(rf"{module}-[0-9]+\.[0-9]+\.[0-9]+\.jar", p.name)]
        require(len(files) == 1, f"Missing or duplicate {module} JAR")
        jar, = files
        jars.add(jar.name)
        with zipfile.ZipFile(jar) as z:
            classes = [n for n in z.namelist() if n.endswith(".class")]
            require(classes and all(n.startswith("eh/") for n in classes),
                    f"Unexpected compiled namespace in {jar.name}")
            require(not any(s.lower().endswith((".jar", ".so", ".dylib", ".dll", ".exe")) for s in z.namelist()),
                    f"Unexpected nested dependency in {jar.name}")
    expected = {"lib/" + j for j in jars} | {"bin/" + s for s in LAUNCHERS}
    local = {}
    for path in sorted(root.rglob("*")):
        name = path.relative_to(root).as_posix()
        require(not path.is_symlink(), f"Unexpected link {name}")
        if path.is_dir() and name in ("bin", "lib"):
            continue
        require(name in expected and path.is_file(), f"Unexpected entry {name}")
        local[name] = digest(path)
    require(set(local) == expected, f"Missing entries {expected - set(local)}")
    launchers(root, jars)
    return local


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--install", type=Path, default=ROOT/BASE)
    parser.add_argument("--compare", type=Path, help="Second installDist tree for the same source revision")
    parser.add_argument("--test-results", action="store_true", help="require complete Gradle JUnit reports")
    args = parser.parse_args()
    if args.test_results:
        suites, cases = junit_inventory(ROOT)
        print(f"Verified {cases} JUnit cases across {suites} suites, no failures or skips")
    validate(ROOT / "gradle/wrapper/gradle-wrapper.jar", WRAPPER)
    hashes = inventory(args.install)
    if args.compare:
        other = inventory(args.compare)
        changed = sorted(name for name in hashes.keys() | other.keys() if hashes.get(name) != other.get(name))
        require(not changed, f"Builds differ at {changed}")
        print("Both complete distributions match byte for byte")
    lines = "".join(f"{h}  {name}\n" for name,h in hashes.items())
    print(f"{len(MODULES)} project JARs, {len(runtime())} verified external JARs, {len(LAUNCHERS)} launchers")
    print("Inventory SHA-256", hashlib.sha256(lines.encode()).hexdigest())


if __name__ == "__main__":
    main()
