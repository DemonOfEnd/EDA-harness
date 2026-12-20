#!/usr/bin/env python3
"""Install or verify one pinned OSS CAD Suite in .work/digital. No activation or system changes."""
from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path, PurePosixPath
import platform
import shutil
import stat
import tarfile
import tempfile

from fetch import ROOT, PINS, fetch, digest, validate

BASE = "oss-cad-suite"
NEEDED = ("iverilog","vvp","yosys","yosys-smtbmc","sby","eqy","z3")
MAX_BYTES = 6 * 1024**3
MAX_MEMBERS = 160000


def host():
    cpu = {"x86_64":"x64","amd64":"x64","arm64":"arm64","aarch64":"arm64"}.get(platform.machine().lower())
    return f"digital-{platform.system().lower()}-{cpu}"


def require(value, message):
    if not value:
        raise SystemExit(message)


def member_path(member):
    path = PurePosixPath(member.name)
    require(path.parts and path.parts[0] == BASE and ".." not in path.parts and "\\" not in member.name,
            "Unexpected archive member path")
    require(member.isdir() or member.isreg() or member.issym(), "Archive contains unsupported file type")
    if member.issym():
        target = PurePosixPath(member.linkname)
        require(not target.is_absolute() and "\\" not in member.linkname, "Absolute link in suite")
        level = len(path.parts)-2
        for part in target.parts:
            level += -1 if part == ".." else 1
            require(level >= 0,"Archive link escapes the installation")
    return Path(*path.parts[1:])


def members(source):
    total = 0
    for count, item in enumerate(source,1):
        total += item.size
        require(count <= MAX_MEMBERS and 0 <= item.size and total <= MAX_BYTES, "Archive exceeds unpacking limit")
        member_path(item)
        yield item


def verify_existing(archive, target):
    """Compare every executable, dependency and link to the authenticated archive."""
    canonical = target.resolve(strict=True)
    require(target.is_dir() and not target.is_symlink(), "Invalid installation directory")
    expected = set()
    with tarfile.open(archive, "r:gz") as source:
        for member in members(source):
            path = target / member_path(member)
            expected.add(path)
            require(path.resolve().is_relative_to(canonical), "Installed path escapes digital tools")
            if member.issym():
                require(path.is_symlink() and os.readlink(path) == member.linkname, f"Changed link {path}")
            elif member.isdir():
                require(path.is_dir() and not path.is_symlink(), f"Changed directory {path}")
            else:
                require(path.is_file() and not path.is_symlink() and path.stat().st_nlink == 1
                        and path.stat().st_size == member.size, f"Changed file {path}")
                require(bool(path.stat().st_mode & stat.S_IXUSR) == bool(member.mode & stat.S_IXUSR),
                        f"Changed executable bit {path}")
                md = hashlib.sha256()
                with source.extractfile(member) as stream:
                    for part in iter(lambda: stream.read(1024**2), b""):
                        md.update(part)
                require(md.hexdigest() == digest(path),f"Changed content {path}")
    for path in target.rglob("*"):
        require(path in expected or (path.is_dir() and not path.is_symlink()), f"Untracked suite file {path}")


def check_commands(target):
    for name in NEEDED:
        path = target/"bin"/name
        require(path.resolve().is_relative_to(target.resolve()) and path.is_file() and os.access(path, os.X_OK),
                f"Missing or nonexecutable tool {name}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true",help="Require the verified archive in .work/downloads")
    parser.add_argument("--verify-only",action="store_true",help="Require the existing installation and compare all files")
    args = parser.parse_args()
    key = host()
    if key not in PINS:
        parser.error(f"No pinned bundle for {key}. Use operator-installed digital tools.")
    if not hasattr(tarfile,"data_filter") or any(ch.isspace() for ch in str(ROOT)):
        parser.error("Use a Python release with tarfile.data_filter and a path without whitespace")
    work = ROOT/".work"
    target = work/"digital"
    fetch(key,args.offline or args.verify_only)
    filename, checksum, _ = PINS[key]
    archive = ROOT/filename
    require(not work.is_symlink() and not target.is_symlink(), "Refusing installation through a link")
    if target.exists() or args.verify_only:
        require(target.is_dir(),"Missing existing digital toolchain")
        verify_existing(archive,target)
    else:
        require(shutil.disk_usage(work).free > MAX_BYTES+1024**3, "Reserve 7 GiB of free space before unpacking")
        with tempfile.TemporaryDirectory(dir=work,prefix="digital-") as raw:
            with tarfile.open(archive,"r:gz") as source:
                source.extractall(raw,members=members(source),filter="data")
            folder = Path(raw)/BASE
            require(folder.is_dir() and not folder.is_symlink(),"Unexpected suite root")
            folder.chmod(0o700)
            check_commands(folder)
            validate(archive,checksum)
            require(not target.exists() and not target.is_symlink(),"Installation appeared while unpacking")
            folder.rename(target)
    check_commands(target)
    print(f"Verified {key}. Use --tool-dir {target/'bin'}")


if __name__ == "__main__":
    main()
