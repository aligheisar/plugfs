#!/usr/bin/env python3
"""Check an explicitly mounted PlugFS tree against a local fixture directory."""

import argparse
import concurrent.futures
import errno
import os
from pathlib import Path
import stat


def verify_file(mounted, original):
    assert mounted.stat().st_size == original.stat().st_size, mounted
    size = original.stat().st_size
    with mounted.open("rb") as remote, original.open("rb") as local:
        for offset in (size // 2, 0, max(0, size - 37), size, size + 8):
            assert os.pread(remote.fileno(), 9000, offset) == os.pread(
                local.fileno(), 9000, offset
            ), (mounted, offset)
        while chunk := local.read(65536):
            assert remote.read(len(chunk)) == chunk, mounted
        assert remote.read(1) == b"", mounted


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mount", type=Path)
    parser.add_argument("fixtures", type=Path)
    args = parser.parse_args()
    mount = args.mount.resolve()
    assert os.path.ismount(mount), mount
    assert os.statvfs(mount).f_flag & os.ST_RDONLY
    originals = sorted(args.fixtures.rglob("*"))
    assert any(path.is_file() for path in originals), "fixture directory is empty"
    expected = [path.relative_to(args.fixtures) for path in originals]
    actual = sorted(path.relative_to(mount) for path in mount.rglob("*"))
    assert sorted(expected) == actual, "directory listing differs from fixtures"
    files = []
    for original, relative in zip(originals, expected):
        remote = mount / relative
        if original.is_dir():
            assert stat.S_ISDIR(remote.stat().st_mode), remote
        else:
            assert stat.S_ISREG(remote.stat().st_mode), remote
            files.append((remote, original))
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as executor:
        list(executor.map(lambda pair: verify_file(*pair), files))
    try:
        files[0][0].open("r+b").close()
    except OSError as error:
        assert error.errno == errno.EROFS, error
    else:
        raise AssertionError("mount allowed an existing file to be opened for writing")
    print(f"Verified read-only listing, metadata and concurrent range reads for {len(files)} files")


if __name__ == "__main__":
    main()
