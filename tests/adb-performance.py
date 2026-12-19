#!/usr/bin/env python3
"""Developer control for the same 64 MiB round trip as mtp-performance.py."""
import argparse
import hashlib
import json
from pathlib import Path
import random
import subprocess
import tempfile
import time
import uuid


def adb(*args):
    start = time.perf_counter()
    subprocess.run(["adb", "-d", *args], check=True, stdout=subprocess.DEVNULL)
    return time.perf_counter() - start


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repeats", type=int, default=5)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as directory:
        source = Path(directory, "source")
        target = Path(directory, "target")
        rng = random.Random(7)
        with source.open("wb") as stream:
            for _ in range(64):
                stream.write(rng.randbytes(2**20))
        with source.open("rb") as stream:
            expected = hashlib.file_digest(stream, "sha256").digest()
        for rep in range(1, args.repeats + 1):
            remote = f"/sdcard/Download/PlugFS/plugfs-perf-{uuid.uuid4()}.bin"
            try:
                write = adb("push", "-Z", source, remote)
                read = adb("pull", "-Z", remote, target)
                with target.open("rb") as stream:
                    if hashlib.file_digest(stream, "sha256").digest() != expected:
                        raise RuntimeError("ADB round trip failed SHA-256 verification")
                target.unlink()
                print(json.dumps(dict(rep=rep, mib=64, write_s=write, read_s=read,
                                      write_mibs=64/write, read_mibs=64/read)), flush=True)
            finally:
                adb("shell", "rm", "-f", remote)


if __name__ == "__main__":
    main()
