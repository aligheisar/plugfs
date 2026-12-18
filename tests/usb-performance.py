#!/usr/bin/env python3
"""Measure a writable PlugFS mount and verify reads and writes by content."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import random
import statistics
import tempfile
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mount", type=Path)
    parser.add_argument("--mib", type=int, default=16, choices=range(1, 257), metavar="1..256")
    args = parser.parse_args()
    if not os.path.ismount(args.mount):
        parser.error("mount must be an active PlugFS mount")
    block = 128 * 1024
    rng = random.Random(7)
    data = rng.randbytes(args.mib * 2**20)
    offsets = [rng.randrange(len(data) - 4096) for _ in range(512)]

    with tempfile.TemporaryDirectory(prefix="plugfs-perf-", dir=args.mount) as directory:
        path = Path(directory) / "payload"
        with path.open("w+b", buffering=0) as stream:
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
            measure("Random 4 KiB read", lambda i: read(offsets[i], 4096), len(offsets))
            measure("Metadata stat", lambda _: path.stat(), len(offsets))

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
