#!/usr/bin/env python3
"""Check that revoking a read-only workspace mount invalidates a warm file."""
import argparse
import errno
import os
import time
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mount", type=Path)
    parser.add_argument("fixture", help="basename of a nonempty file in the workspace")
    args = parser.parse_args()
    if Path(args.fixture).name != args.fixture:
        parser.error("fixture must be a basename")
    if not args.mount.is_mount() or not os.statvfs(args.mount).f_flag & os.ST_RDONLY:
        parser.error("expected a read-only workspace mount")
    with (args.mount / args.fixture).open("rb", buffering=0) as opened:
        initial = os.pread(opened.fileno(), 4096, 0)
        if not initial or os.pread(opened.fileno(), len(initial), 0) != initial:
            raise RuntimeError("expected stable, nonempty fixture data")
        print("Select End USB Access in PlugFS now.", flush=True)
        deadline = time.monotonic() + 30
        while args.mount.is_mount() and time.monotonic() < deadline:
            time.sleep(0.1)
        if args.mount.is_mount():
            raise RuntimeError("revocation did not remove the mount")
        try:
            os.pread(opened.fileno(), len(initial), 0)
        except OSError as error:
            if error.errno not in (errno.EACCES, errno.EIO, errno.ENODEV, errno.ENOTCONN):
                raise
        else:
            raise RuntimeError("revoked file descriptor still readable")
    print("Workspace cache revocation passed.")


if __name__ == "__main__":
    main()
