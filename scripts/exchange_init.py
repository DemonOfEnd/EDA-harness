#!/usr/bin/env python3
"""Create a fresh operator-owned local exchange. Never print or replace its shared key."""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import secrets


def create(root: Path) -> tuple[Path, Path]:
    root.mkdir(mode=0o700, exist_ok=False)
    directory = root / "queue"
    directory.mkdir(mode=0o700)
    key = root / "operator.key"
    with os.fdopen(os.open(key, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "wb") as stream:
        stream.write(secrets.token_bytes(32))
        stream.flush()
        os.fsync(stream.fileno())
    return directory, key


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="new directory below the repository's private .work")
    args = parser.parse_args()
    work = Path(__file__).resolve().parents[1] / ".work"
    if work.is_symlink() or work not in args.directory.resolve().parents:
        parser.error("Choose a new directory below .work")
    work.mkdir(mode=0o700, exist_ok=True)
    queue, key_file = create(args.directory.resolve())
    print(f"--exchange {queue} --exchange-key {key_file}")
