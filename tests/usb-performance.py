#!/usr/bin/env python3
"""Measure a writable PlugFS mount and verify reads and writes by content."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import random
import statistics
import tempfile
import threading
import time


def measure(label, operation, count, byte_count=0):
    started = time.perf_counter()
    samples = []
    for index in range(count):
        before = time.perf_counter()
        operation(index)
        samples.append(time.perf_counter() - before)
    elapsed = time.perf_counter() - started
    if byte_count:
        print(f"{label}: {byte_count / elapsed / 2**20:.2f} MiB/s ({elapsed:.3f} s)")
    samples.sort()
    print(f"{label}: median {statistics.median(samples)*1000:.3f} ms, "
          f"p95 {samples[(95 * len(samples) - 1) // 100]*1000:.3f} ms")


def small_files(mount):
    rng = random.Random(7)
    data = [rng.randbytes(64 * 1024) for _ in range(32)]
    names = [f"{index:02}.bin" for index in range(len(data))]
    with tempfile.TemporaryDirectory(prefix="plugfs-perf-", dir=mount) as directory:
        root = Path(directory)
        started = time.perf_counter()
        for name, payload in zip(names, data):
            if (root / name).write_bytes(payload) != len(payload):
                raise OSError("Short small-file write")
        print(f"Small files upload: {time.perf_counter() - started:.3f} s")
        started = time.perf_counter()
        listing = sorted(os.listdir(root))
        print(f"Small files list: {time.perf_counter() - started:.3f} s")
        if listing != names:
            raise OSError("Incorrect small-file listing")
        started = time.perf_counter()
        retrieved = [(root / name).read_bytes() for name in names]
        print(f"Small files download: {time.perf_counter() - started:.3f} s")
        if retrieved != data:
            raise OSError("Small-file data mismatch")


def mixed_io(root, data, block):
    source = root / "source"
    destination = root / "destination"
    source.write_bytes(data)
    start_together = threading.Barrier(3)

    def transfer(path, upload):
        with path.open("wb" if upload else "rb", buffering=0) as stream:
            start_together.wait(timeout=10)
            started = time.perf_counter()
            for offset in range(0, len(data), block):
                expected = data[offset:offset + block]
                if upload:
                    if stream.write(expected) != len(expected):
                        raise OSError("Short mixed workload write")
                elif stream.read(len(expected)) != expected:
                    raise OSError(f"Mixed workload data mismatch at offset {offset}")
            return time.perf_counter() - started

    # Create the destination before releasing the barrier so setup does not
    # consume a bulk request slot during the workload.
    with ThreadPoolExecutor(max_workers=2) as executor:
        write = executor.submit(transfer, destination, True)
        read = executor.submit(transfer, source, False)
        start_together.wait(timeout=10)
        latency = []
        while not write.done() and not read.done():
            started = time.perf_counter()
            source.stat()
            latency.append(time.perf_counter() - started)
            time.sleep(0.01)
        print(f"Mixed write: {len(data) / write.result() / 2**20:.2f} MiB/s")
        print(f"Mixed read: {len(data) / read.result() / 2**20:.2f} MiB/s")
        if latency:
            latency.sort()
            print(f"Mixed stat: median {statistics.median(latency)*1000:.3f} ms, "
                  f"p95 {latency[(95 * len(latency) - 1) // 100]*1000:.3f} ms")
    if destination.read_bytes() != data:
        raise OSError("Mixed workload upload verification failed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mount", type=Path)
    parser.add_argument("--mib", type=int, default=16, choices=range(1, 257), metavar="1..256")
    parser.add_argument("--block-kib", type=int, choices=(16, 128, 512, 1024), default=128)
    workload = parser.add_mutually_exclusive_group()
    workload.add_argument("--small-files", action="store_true", help="copy 32 files of 64 KiB")
    workload.add_argument("--mixed", action="store_true", help="overlap upload, download and stat")
    workload.add_argument("--sequential-only", action="store_true", help="skip random and metadata probes")
    args = parser.parse_args()
    if not os.path.ismount(args.mount):
        parser.error("mount must be an active PlugFS mount")
    if args.small_files:
        small_files(args.mount)
        return
    block = args.block_kib * 1024
    rng = random.Random(7)
    data = rng.randbytes(args.mib * 2**20)
    offsets = [rng.randrange(len(data) - 4096) for _ in range(512)]

    if args.mixed:
        with tempfile.TemporaryDirectory(prefix="plugfs-perf-", dir=args.mount) as directory:
            mixed_io(Path(directory), data, block)
        return
    with tempfile.NamedTemporaryFile(
        prefix="plugfs-perf-", dir=args.mount, mode="w+b", buffering=0
    ) as stream:
        def write(index):
            offset = index * block
            assert stream.write(data[offset:offset + block]) == block

        def read(offset, size):
            assert os.pread(stream.fileno(), size, offset) == data[offset:offset + size]

        measure("Sequential write", write, len(data) // block, len(data))
        started = time.perf_counter()
        os.fsync(stream.fileno())
        print(f"fsync: {(time.perf_counter() - started)*1000:.3f} ms")
        measure("Sequential read", lambda i: read(i * block, block),
                len(data) // block, len(data))
        if args.sequential_only:
            return
        measure("Random 4 KiB read", lambda i: read(offsets[i], 4096), len(offsets))
        measure("Metadata stat", lambda _: os.stat(stream.name), len(offsets))

        # With 512-byte packets, these sizes exercise aligned frames
        # in both directions, as well as neighboring short packets.
        for size in (471, 472, 473):
            assert os.pwrite(stream.fileno(), data[:size], 0) == size
        for size in (487, 488, 489):
            read(0, size)

        with ThreadPoolExecutor(max_workers=4) as executor:
            def concurrent(index):
                reads = [executor.submit(read, offset, 4096)
                         for offset in offsets[index * 4:index * 4 + 4]]
                for pending in reads:
                    pending.result()

            measure("Four concurrent random reads", concurrent,
                    len(offsets) // 4, len(offsets) * 4096)


if __name__ == "__main__":
    main()
