#!/usr/bin/env python3
"""Download only explicitly requested, pinned inputs to private build directories."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
PINS = json.loads((ROOT / "scripts/dependencies.json").read_text(encoding="utf-8"))
WRAPPER = "81a82aaea5abcc8ff68b3dfcb58b3c3c429378efd98e7433460610fecd7ae45f"


def digest(path: Path) -> str:
    sha = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            sha.update(chunk)
    return sha.hexdigest()


def validate(path: Path, expected: str) -> None:
    if path.is_symlink() or not path.is_file() or digest(path) != expected:
        raise SystemExit(f"SHA-256 or file type mismatch: {path.name}. Existing files are never replaced.")


def fetch(key: str, offline: bool) -> None:
    filename, sha, url = PINS[key]
    relative = Path(filename)
    if relative.is_absolute() or ".." in relative.parts or relative.parts[0] not in {"vendor", ".work"}:
        raise SystemExit("Pin must use a workspace-relative dependency path")
    target = ROOT / relative
    parent = ROOT
    for part in relative.parts[:-1]:
        parent /= part
        if parent.is_symlink():
            raise SystemExit(f"Refusing directory symlink: {parent}")
        parent.mkdir(exist_ok=True)
    if target.is_symlink() or target.exists():
        validate(target, sha)
    else:
        if offline:
            raise SystemExit(f"{filename} is missing in offline mode")
        fd, local_name = tempfile.mkstemp(dir=parent, prefix=".download-")
        os.close(fd)
        local = Path(local_name)
        try:
            subprocess.run(["curl", "-q", "--fail", "--show-error", "--silent", "--location",
                            "--proto", "=https", "--proto-redir", "=https", "--max-redirs", "8",
                            "--connect-timeout", "20", "--max-time", "900", "--retry", "2",
                            "--max-filesize", str(1024 ** 3), "--output", str(local), "--", url],
                           check=True)
            validate(local, sha)
            try:
                os.link(local, target)
            except FileExistsError:
                validate(target, sha)
        finally:
            local.unlink(missing_ok=True)
    print(f"OK {key} {sha}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true", help="check files without network access")
    parser.add_argument("packages", nargs="*", help=", ".join(PINS))
    args = parser.parse_args()
    packages = args.packages or ["electric"]
    if set(packages) - set(PINS):
        parser.error("Unknown package. See --help.")
    validate(ROOT / "gradle/wrapper/gradle-wrapper.jar", WRAPPER)
    for name in packages:
        fetch(name, args.offline)


if __name__ == "__main__":
    main()
