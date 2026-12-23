#!/usr/bin/env python3
"""Build optional tools from verified archives into an isolated local prefix."""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import platform
import re
import shutil
import signal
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


def archive_revision(key: str, source: Path) -> str:
    project = {"opensta": "OpenSTA", "roadsta": "OpenSTA", "openroad": "OpenROAD"}[key]
    revision = PINS[key][2].rsplit("/", 1)[1]
    if not re.fullmatch("[0-9a-f]{40}", revision) or source.name != f"{project}-{revision}":
        raise SystemExit(f"{key} archive does not match the pinned commit")
    return revision


def check_road_version(reported: str, expected: str) -> None:
    if reported.strip() != expected:
        raise SystemExit(f"Unexpected OpenROAD version {reported[:120]!r}, expected {expected}")
    print(f"Verified OpenROAD version {expected}")


def install_executable(source: Path, destination: Path) -> None:
    if source.is_symlink() or not source.is_file() or source.stat().st_size == 0:
        raise SystemExit(f"Invalid build output {source}")
    if destination.is_symlink() or (destination.exists() and
                                    (not destination.is_file() or destination.stat().st_nlink != 1)):
        raise SystemExit(f"Unsafe installation target {destination}")
    # A failed copy must leave a previously installed binary intact.
    with tempfile.TemporaryDirectory(dir=destination.parent, prefix="install-") as tmp:
        staged = Path(tmp) / destination.name
        shutil.copyfile(source, staged)
        staged.chmod(0o755)
        os.replace(staged, destination)


def run_bazel(where: Path, env: dict[str, str], timeout: int | None, *cmd) -> None:
    # A local disk cache miss can start a full compilation, even in offline mode.
    with subprocess.Popen(cmd, cwd=where, env=env, start_new_session=True) as job:
        try:
            result = job.wait(timeout=timeout)
        except (subprocess.TimeoutExpired, KeyboardInterrupt) as error:
            try:
                os.killpg(job.pid, signal.SIGTERM)
                try:
                    job.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    os.killpg(job.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            if isinstance(error, KeyboardInterrupt):
                raise
            raise SystemExit(f"Bazel timed out after {timeout} s") from None
        if result:
            raise subprocess.CalledProcessError(result, cmd)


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
    parser.add_argument("--bazel-timeout", type=int, metavar="SECONDS",
                        help="Limit the OpenROAD Bazel invocation, including analysis and cache lookups")
    parser.add_argument("--no-bazel-disk-cache", action="store_true", help="Disable duplicate Bazel action storage for cold CI builds")
    parser.add_argument("--check-only", action="store_true", help="Validate and securely unpack all archives without building")
    parser.add_argument("--prefix", default="eda", help="Name of a dedicated installation directory inside .work")
    args = parser.parse_args()
    if args.bazel_timeout is not None and (args.bazel_timeout <= 0 or "openroad" not in args.groups or args.check_only):
        parser.error("--bazel-timeout requires a positive duration and an OpenROAD build")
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

    def autotools(path, *args):
        run(path, "./configure", f"--prefix={prefix}", *args)
        run(path, "make", "-j1")
        run(path, "make", "-j1", "install")

    with tempfile.TemporaryDirectory(dir=temp, prefix="sources-") as raw:
        base = Path(raw)
        sources = {key: extract(key, base) for key in packages if key != bazel_id}
        if "opensta" in sources:
            revision = archive_revision("opensta", sources["opensta"])
        if "openroad" in sources:
            road_revision = archive_revision("openroad", sources["openroad"])
            archive_revision("roadsta", sources["roadsta"])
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
            install_executable(sta, binaries / "sta")
            run(base, binaries / "sta", "-version")
        if "openroad" in sources:
            road = sources["openroad"]
            # The submodule is absent from GitHub source archives.
            submodule = road / "openroad/sta"
            if submodule.exists():
                submodule.rmdir()
            sources["roadsta"].rename(submodule)
            install_executable(ROOT / PINS[bazel_id][0], binaries / "bazel")
            env["OPENROAD_VERSION"] = road_revision[:8]
            # TMPDIR forms part of the action key. Keep it stable across local installation prefixes.
            action_tmp = directory(WORK / "tmp")
            bazel_root = directory(prefix / "bazel")
            disk_cache = directory(prefix / "disk-cache")
            repo_cache = directory(prefix / "repos")
            run_bazel(road, env, args.bazel_timeout, binaries / "bazel", f"--output_user_root={bazel_root}", "--batch",
                "--host_jvm_args=-Xmx1400m", "--host_jvm_args=-XX:ActiveProcessorCount=1",
                f"--host_jvm_args=-Duser.home={private_home}",
                f"--host_jvm_args=-Djava.io.tmpdir={temp}", "build", "//:openroad", "--jobs=2",
                "--loading_phase_threads=1", "--local_resources=cpu=1", "--local_resources=memory=2500",
                "--remote_cache=",
                "--experimental_remote_downloader=", "--noremote_upload_local_results",
                ("--disk_cache=" if args.no_bazel_disk_cache else f"--disk_cache={disk_cache}"), f"--repository_cache={repo_cache}",
                f"--repo_env=HOME={private_home}", f"--repo_env=TMPDIR={temp}", f"--action_env=TMPDIR={action_tmp}",
                "--config=no-werror", *(["--repository_disable_download"] if args.offline else []))
            program = road / "bazel-bin/openroad/openroad"
            reported = subprocess.check_output([program, "-version"], cwd=base, env=env, text=True, timeout=30)
            check_road_version(reported, road_revision[:8])
            install_executable(program, binaries / "openroad")
            run(base, binaries / "openroad", "-version")
    print(f"Use --tool-dir {binaries}")


if __name__ == "__main__":
    main()
