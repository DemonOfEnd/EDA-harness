#!/usr/bin/env python3
"""Print a Codex MCP server stanza for this checkout, without changing user configuration."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import sys

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "harness/build/install/engineering-harness/bin/engineering-harness"
ELECTRIC = ROOT / "vendor/electric/electric-9.08.1.jar"


def toml(value):
    return json.dumps(value, ensure_ascii=False)


def stanza(name, workspace, java_home, *, minimal=False, read_only=False, minimum="STANDARD",
           limits=None, tool_dirs=(), private_home=None):
    if not re.fullmatch(r"[a-zA-Z][a-zA-Z0-9_-]{0,62}", name):
        raise ValueError("Invalid MCP server name")
    java_home = Path(java_home).resolve(strict=True)
    if not (java_home / "bin/java").is_file() or not APP.is_file():
        raise ValueError("Expected JAVA_HOME and :harness:installDist")
    if workspace.is_symlink() or workspace.resolve() == ROOT:
        raise ValueError("Choose a dedicated workspace directory")
    args = ["--workspace", str(workspace.resolve()), "--electric", str(ELECTRIC)]
    dirs = [Path(p).resolve(strict=True) for p in tool_dirs]
    for folder in (ROOT / ".work/digital/bin", ROOT / ".work/eda/bin", ROOT / ".work/bin"):
        if folder.is_dir() and folder not in dirs:
            dirs.append(folder)
    for exe in ("iverilog", "vvp", "yosys", "yosys-smtbmc", "z3", "python3", "ngspice", "sta", "sby", "eqy", "openroad"):
        file = shutil.which(exe)
        if file:
            folder = Path(file).absolute().parent
            if folder not in dirs:
                dirs.append(folder)
    for folder in dirs:
        if not folder.is_dir() or os.pathsep in str(folder):
            raise ValueError("Invalid operator tool directory")
        args += ["--tool-dir", str(folder)]
    if limits:
        args += ["--limits", str(Path(limits).resolve(strict=True))]
    if minimal:
        args += ["--minimal"]
    else:
        if minimum not in {"QUICK", "STANDARD", "RESEARCH"}:
            raise ValueError("Invalid publication minimum")
        args += ["--minimum-publish-mode", minimum]
    if read_only:
        args += ["--read-only"]
    lines = [f"[mcp_servers.{name}]", f"command = {toml(str(APP))}", f"args = {toml(args)}",
             f"cwd = {toml(str(ROOT))}", "startup_timeout_sec = 120", "tool_timeout_sec = 300",
             f"[mcp_servers.{name}.env]", f"JAVA_HOME = {toml(str(java_home))}"]
    if private_home is not None:
        options = ["-Xmx384m", f"-Duser.home={private_home}", f"-Djava.io.tmpdir={private_home}"]
        lines.append(f"JAVA_OPTS = {toml(shlex.join(options))}")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--name", default="engineering_harness")
    parser.add_argument("--workspace", type=Path, default=ROOT / ".work/state")
    parser.add_argument("--java-home", type=Path, default=os.environ.get("JAVA_HOME"))
    parser.add_argument("--tool-dir", type=Path, action="append", default=[])
    parser.add_argument("--limits", type=Path)
    parser.add_argument("--minimum", choices=("QUICK", "STANDARD", "RESEARCH"), default="STANDARD")
    parser.add_argument("--minimal", action="store_true")
    parser.add_argument("--read-only", action="store_true")
    args = parser.parse_args()
    if args.java_home is None:
        parser.error("Provide --java-home or set JAVA_HOME")
    try:
        sys.stdout.write(stanza(args.name, args.workspace, args.java_home, minimal=args.minimal,
                                read_only=args.read_only, minimum=args.minimum, limits=args.limits,
                                tool_dirs=args.tool_dir))
    except (ValueError, OSError) as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
