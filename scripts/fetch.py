#!/usr/bin/env python3
"""Download only explicitly requested, pinned inputs to private build directories."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
WRAPPER = "81a82aaea5abcc8ff68b3dfcb58b3c3c429378efd98e7433460610fecd7ae45f"


def read_pins(source: str) -> dict[str, list[str]]:
    def unique(pairs):
        values = dict(pairs)
        if len(values) != len(pairs):
            raise SystemExit("Duplicate dependency key")
        return values

    pins = json.loads(source, object_pairs_hook=unique)
    if not isinstance(pins, dict) or not pins:
        raise SystemExit("Expected dependency manifest")
    paths = set()
    for key, entry in pins.items():
        if (not re.fullmatch(r"[a-z0-9_-]+", key) or not isinstance(entry, list) or len(entry) != 3
                or not all(isinstance(item, str) for item in entry)):
            raise SystemExit("Invalid dependency declaration")
        file, checksum, link = entry
        folder = "vendor/electric/" if key == "electric" else ".work/downloads/"
        if (not file.startswith(folder) or file.casefold() in paths
                or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.@+-]*", file[len(folder):])):
            raise SystemExit("Invalid dependency path")
        paths.add(file.casefold())
        if not re.fullmatch("[0-9a-f]{64}", checksum):
            raise SystemExit("Expected lowercase SHA-256")
        url = urlsplit(link)
        if (url.scheme != "https" or not url.hostname or url.username is not None
                or url.fragment or not link.isascii() or any(ord(ch) < 33 or ord(ch) > 126 for ch in link)):
            raise SystemExit("Expected HTTPS dependency URL")
    return pins


PINS = read_pins((ROOT / "scripts/dependencies.json").read_text(encoding="utf-8"))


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
