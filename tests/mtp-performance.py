#!/usr/bin/env python3
"""Measure GIO MTP copies to an existing directory and verify SHA-256."""

import argparse
import hashlib
import json
from pathlib import Path
import random
import resource
import subprocess
import tempfile
import time
import uuid


def gio(*args):
    subprocess.run(["gio", *args], check=True)


def timed_copy(source, destination):
    cpu = resource.getrusage(resource.RUSAGE_CHILDREN)
    start = time.perf_counter()
    gio("copy", source, destination)
    elapsed = time.perf_counter() - start
    after = resource.getrusage(resource.RUSAGE_CHILDREN)
    return elapsed, after.ru_utime + after.ru_stime - cpu.ru_utime - cpu.ru_stime


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").digest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", help="MTP directory URI, e.g. the phone's Download folder")
    parser.add_argument("--mib", type=int, default=64, choices=range(1, 1025), metavar="1..1024")
    parser.add_argument("--repeats", type=int, default=5)
    parser.add_argument("--small-files", action="store_true", help="copy 32 files of 64 KiB")
    args = parser.parse_args()
    if args.repeats < 1:
        parser.error("--repeats must be at least one")
    if args.small_files:
        small_files(args.directory, args.repeats)
        return
    with tempfile.TemporaryDirectory() as working:
        source = Path(working, "source")
        destination = Path(working, "retrieved")
        rng = random.Random(7)
        with source.open("wb") as stream:
            for _ in range(args.mib):
                stream.write(rng.randbytes(2**20))
        expected = digest(source)
        for rep in range(1, args.repeats + 1):
            remote = f"{args.directory.rstrip('/')}/plugfs-perf-{uuid.uuid4()}.bin"
            try:
                write, write_cpu = timed_copy(source, remote)
                read, read_cpu = timed_copy(remote, destination)
                if digest(destination) != expected:
                    raise RuntimeError("MTP round trip failed SHA-256 verification")
                print(json.dumps(dict(rep=rep, mib=args.mib, write_s=write, read_s=read,
                                      write_mibs=args.mib/write, read_mibs=args.mib/read,
                                      write_gio_cpu_s=write_cpu, read_gio_cpu_s=read_cpu)),
                      flush=True)
                destination.unlink()
            finally:
                gio("remove", "--force", remote)


def small_files(directory, repeats):
    with tempfile.TemporaryDirectory() as working:
        local = Path(working)
        source = local / "source"
        target = local / "target"
        source.mkdir()
        target.mkdir()
        rng = random.Random(7)
        for index in range(32):
            (source / f"{index:02}.bin").write_bytes(rng.randbytes(64 * 1024))
        files = sorted(source.iterdir())
        for rep in range(1, repeats + 1):
            remote = f"{directory.rstrip('/')}/plugfs-perf-{uuid.uuid4()}"
            gio("mkdir", remote)
            try:
                start = time.perf_counter()
                for path in files:
                    gio("copy", path, f"{remote}/{path.name}")
                upload = time.perf_counter() - start
                start = time.perf_counter()
                listing = subprocess.check_output(["gio", "list", remote], text=True)
                listed = time.perf_counter() - start
                if sorted(listing.splitlines()) != [path.name for path in files]:
                    raise RuntimeError("Incorrect MTP directory listing")
                start = time.perf_counter()
                for path in files:
                    gio("copy", f"{remote}/{path.name}", target / path.name)
                download = time.perf_counter() - start
                for path in files:
                    retrieved = target / path.name
                    if path.read_bytes() != retrieved.read_bytes():
                        raise RuntimeError(f"MTP small file mismatch: {path.name}")
                    retrieved.unlink()
                print(json.dumps(dict(rep=rep, upload_s=upload, list_s=listed, download_s=download)),
                      flush=True)
            finally:
                for path in files:
                    gio("remove", "--force", f"{remote}/{path.name}")
                gio("remove", "--force", remote)


if __name__ == "__main__":
    main()
