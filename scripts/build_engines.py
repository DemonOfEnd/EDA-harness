#!/usr/bin/env python3
"""Build optional tools from verified archives into an isolated local prefix."""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import tarfile
import tempfile

from fetch import ROOT, PINS, fetch, validate

WORK = ROOT / ".work"
GROUPS = {
    "ngspice": ("ngspice",),
    "formal": ("sby", "eqy"),
    "sta": ("tcl", "cudd", "swig", "flex", "eigen", "opensta"),
    "openroad": ("openroad", "roadsta"),
}


def directory(path: Path) -> Path:
    if path != ROOT and not path.is_relative_to(ROOT):
        raise SystemExit("Local build path escaped project")
    parent = ROOT
    for part in path.relative_to(ROOT).parts:
        parent /= part
        if part == ".." or parent.is_symlink():
            raise SystemExit("Unsafe build directory")
        parent.mkdir(exist_ok=True)
    return path


def extract(key: str, parent: Path) -> Path:
    archive, digest, _ = PINS[key]
    validate(ROOT / archive, digest)
    path = directory(parent / key)
    with tarfile.open(ROOT / archive, "r:gz") as source:
        source.extractall(path, filter="data")
    roots = list(path.iterdir())
    if len(roots) != 1 or roots[0].is_symlink() or not roots[0].is_dir():
        raise SystemExit(f"Unexpected {key} archive structure")
    return roots[0]


def opensta_revision(source: Path) -> str:
    revision = PINS["opensta"][2].rsplit("/", 1)[1]
    if not re.fullmatch("[0-9a-f]{40}", revision) or source.name != "OpenSTA-" + revision:
        raise SystemExit("OpenSTA archive does not match the pinned commit")
    return revision


def sta_cmake_module(base: Path, revision: str) -> Path:
    # Upstream's CMake module walks past the extracted sources into the
    # caller's .git directory even with GIT_CEILING_DIRECTORIES set.
    modules = directory(base / "modules")
    (modules / "GetGitRevisionDescription.cmake").write_text(
        "function(get_git_head_revision ref hash)\n"
        '  set(${ref} "archive" PARENT_SCOPE)\n'
        '  set(${hash} "' + revision + '" PARENT_SCOPE)\n'
        "endfunction()\n", encoding="ascii")
    return modules


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("groups", nargs="+", choices=list(GROUPS))
    parser.add_argument("--offline", action="store_true", help="Require existing verified inputs and disable Bazel repository downloads")
    parser.add_argument("--check-only", action="store_true", help="Validate and securely unpack all archives without building")
    parser.add_argument("--prefix", default="eda", help="Name of a dedicated installation directory inside .work")
    args = parser.parse_args()
    if not hasattr(tarfile, "data_filter"):
        parser.error("Use a Python release with tarfile.data_filter")
    if not args.prefix.isalnum() or args.prefix in {"bin", "lib", "tmp", "home", "downloads", "gradle"}:
        parser.error("Choose a dedicated alphanumeric build directory")
    if os.name != "posix" or any(ch.isspace() for ch in str(ROOT)):
        parser.error("These upstream Makefiles require a POSIX path without whitespace")
    packages = list(dict.fromkeys(key for group in args.groups for key in GROUPS[group]))
    host = f"{platform.system().lower()}-{platform.machine()}"
    bazel_id = f"bazel-{host}"
    if "openroad" in packages:
        if bazel_id not in PINS:
            parser.error(f"No pinned OpenROAD Bazel binary for {host}. Supply a local openroad via --tool-dir.")
        packages.append(bazel_id)
    for key in packages:
        fetch(key, args.offline)
    prefix = directory(WORK / args.prefix)
    private_home = directory(prefix / "home")
    temp = directory(prefix / "tmp")
    binaries = directory(prefix / "bin")
    env = dict(PATH=f"{binaries}{os.pathsep}{os.environ['PATH']}", LC_ALL="C", HOME=str(private_home),
               TMPDIR=str(temp), XDG_CACHE_HOME=str(directory(prefix / "cache")), GIT_CEILING_DIRECTORIES=str(WORK))
    for k in ("SDKROOT", "DEVELOPER_DIR", "JAVA_HOME", "MACOSX_DEPLOYMENT_TARGET"):
        if k in os.environ:
            env[k] = os.environ[k]

    def run(where, *cmd):
        subprocess.run(cmd, check=True, cwd=where, env=env)

    def install(path: Path, name: str):
        dest = binaries / name
        if dest.is_symlink():
            raise SystemExit(f"Refusing link at {dest}")
        shutil.copyfile(path, dest)
        dest.chmod(0o755)

    def autotools(path, *args):
        run(path, "./configure", f"--prefix={prefix}", *args)
        run(path, "make", "-j1")
        run(path, "make", "-j1", "install")

    with tempfile.TemporaryDirectory(dir=temp, prefix="sources-") as raw:
        base = Path(raw)
        sources = {key: extract(key, base) for key in packages if key != bazel_id}
        if "opensta" in sources:
            revision = opensta_revision(sources["opensta"])
        if args.check_only:
            print("Verified source archives", *sources)
            return
        if "ngspice" in sources:
            autotools(sources["ngspice"], "--without-x", "--without-readline", "--disable-debug",
                      "--disable-openmp", "--enable-xspice", "--disable-cider", "--disable-osdi",
                      "--disable-dependency-tracking", "CFLAGS=-O1")
            run(base, "ngspice", "-v")
        if "sby" in sources:
            for name in ("sby", "eqy"):
                version = PINS[name][2].rsplit("/", 1)[1][:8]
                run(sources[name], "make", "-j1", "install", f"PREFIX={prefix}",
                    f"YOSYS_RELEASE_VERSION={name.upper()} {version}")
                run(base, name, "--version")
        if "opensta" in sources:
            autotools(sources["tcl"] / "unix", "--disable-shared", "--enable-threads", "CFLAGS=-O1 -fPIC")
            autotools(sources["cudd"], "CFLAGS=-O1 -fPIC")
            autotools(sources["swig"], "--without-alllang")
            # Build the generator together with its matching C++ interface.
            run(sources["flex"], "./configure", f"--prefix={prefix}", "--disable-shared", "--disable-nls")
            run(sources["flex"], "make", "-j1", "-C", "src", "install")
            run(base, binaries / "flex", "--version")
            if not (prefix / "include/FlexLexer.h").is_file():
                raise SystemExit("Flex installation is missing its C++ header")
            run(base, "cmake", "-S", sources["eigen"], "-B", "headers", "-G", "Ninja",
                f"-DCMAKE_INSTALL_PREFIX={prefix}", "-DBUILD_TESTING=OFF", "-DEIGEN_BUILD_DOC=OFF",
                "-DEIGEN_BUILD_TESTING=OFF", "-DEIGEN_BUILD_BLAS=OFF", "-DEIGEN_BUILD_LAPACK=OFF")
            run(base, "cmake", "--install", "headers")
            flags = "-framework CoreFoundation -lz" if platform.system() == "Darwin" else "-lz -ldl -lpthread"
            run(base, "cmake", "-S", sources["opensta"], "-B", "sta-build", "-G", "Ninja",
                "-DCMAKE_BUILD_TYPE=Release", "-DCMAKE_CXX_FLAGS_RELEASE=-O1 -DNDEBUG",
                f"-DCMAKE_INSTALL_PREFIX={prefix}", f"-DCMAKE_PREFIX_PATH={prefix}",
                f"-DCMAKE_MODULE_PATH={sta_cmake_module(base, revision)}",
                f"-DFLEX_EXECUTABLE={binaries}/flex", f"-DFLEX_INCLUDE_DIR={prefix}/include",
                f"-DTCL_HEADER={prefix}/include/tcl.h", f"-DTCL_LIBRARY={prefix}/lib/libtcl8.6.a",
                f"-DCUDD_DIR={prefix}", "-DBUILD_TESTS=OFF", "-DFETCHCONTENT_FULLY_DISCONNECTED=ON",
                f"-DCMAKE_EXE_LINKER_FLAGS={flags}")
            run(base, "cmake", "--build", "sta-build", "--parallel", "1")
            sta = base / "sta-build/sta"
            probe = base / "revision.tcl"
            probe.write_text("puts [sta::git_sha1]\n", encoding="ascii")
            reported = subprocess.check_output([sta, "-no_init", "-no_splash", "-exit", probe],
                                               cwd=base, env=env, text=True, timeout=30).strip()
            if reported != revision:
                raise SystemExit(f"Unexpected OpenSTA revision {reported!r}, expected {revision}")
            print(f"Verified OpenSTA commit {revision}")
            install(sta, "sta")
            run(base, binaries / "sta", "-version")
        if "openroad" in sources:
            road = sources["openroad"]
            # The submodule is absent from GitHub source archives.
            submodule = road / "openroad/sta"
            if submodule.exists():
                submodule.rmdir()
            sources["roadsta"].rename(submodule)
            install(ROOT / PINS[bazel_id][0], "bazel")
            env["OPENROAD_VERSION"] = PINS["openroad"][2].rsplit("/", 1)[1][:8]
            run(road, binaries / "bazel", f"--output_user_root={prefix}/bazel", "--batch",
                "--host_jvm_args=-Xmx1400m", f"--host_jvm_args=-Duser.home={private_home}",
                f"--host_jvm_args=-Djava.io.tmpdir={temp}", "build", "//:openroad", "--jobs=2",
                "--local_resources=cpu=1", "--local_resources=memory=2500", "--remote_cache=",
                "--experimental_remote_downloader=", "--noremote_upload_local_results",
                f"--disk_cache={prefix}/disk-cache", f"--repository_cache={prefix}/repos",
                f"--repo_env=HOME={private_home}", f"--repo_env=TMPDIR={temp}", f"--action_env=TMPDIR={temp}",
                "--config=no-werror", *(["--repository_disable_download"] if args.offline else []))
            install(road / "bazel-bin/openroad/openroad", "openroad")
            run(base, "openroad", "-version")
    print(f"Use --tool-dir {binaries}")


if __name__ == "__main__":
    main()
