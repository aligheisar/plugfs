#!/usr/bin/env python3
"""Exercise the writable AOA mount using disposable files and a test folder."""
import argparse
import errno
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import uuid


def expect_error(expected, operation):
    try:
        operation()
    except OSError as error:
        assert error.errno == expected, error
    else:
        raise AssertionError(f"Expected {errno.errorcode[expected]}")


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("mount", type=Path)
parser.add_argument("--workspace", action="store_true")
args = parser.parse_args()
mount = args.mount.resolve()
assert subprocess.check_output(
    ["findmnt", "-n", "-o", "FSTYPE", "--mountpoint", mount], text=True
).strip() == "fuse.plugfs", "Expected a mounted PlugFS folder"

tag = uuid.uuid4().hex
payload = bytes(range(256)) * 129
path = mount / f"copy-{tag}.bin"
renamed = mount / f"renamed-{tag}.bin"
temporary = mount / f"save-{tag}.tmp"
directory = mount / f"directory-{tag}"
with tempfile.TemporaryDirectory() as work:
    source = Path(work) / "source"
    destination = Path(work) / "destination"
    source.write_bytes(payload)
    try:
        shutil.copyfile(source, path)
        shutil.copyfile(path, destination)
        assert destination.read_bytes() == payload
        with path.open("r+b", buffering=0) as writer, path.open("rb", buffering=0) as reader:
            position = (1 << 32) + 37
            writer.seek(position)
            assert writer.write(b"sparse") == 6
            os.fsync(writer)
            reader.seek(position - 3)
            assert reader.read(9) == b"\0\0\0sparse"
            assert path.stat().st_size == position + 6
            writer.truncate(128)
            if not args.workspace:
                expect_error(errno.EBUSY, path.unlink)
        assert path.stat().st_size == 128
        with path.open("ab", buffering=0) as writer:
            writer.seek(0)
            assert writer.write(b"append") == 6
        assert path.read_bytes() == payload[:128] + b"append"
        expect_error(errno.EEXIST, lambda: path.open("xb"))
        path.write_bytes(b"edited")
        temporary.write_bytes(b"replacement")
        if args.workspace:
            with path.open("rb", buffering=0) as previous:
                with temporary.open("rb+") as saved:
                    os.fsync(saved)
                temporary.replace(path)
                assert path.read_bytes() == b"replacement"
                assert previous.read() == b"edited"
            directory_fd = os.open(mount, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(directory_fd)
            finally:
                os.close(directory_fd)
            path.rename(renamed)
        else:
            expect_error(errno.EEXIST, lambda: temporary.replace(path))
            assert path.read_bytes() == b"edited"
            temporary.rename(renamed)
        assert renamed.read_bytes() == b"replacement"
        renamed.unlink()
        directory.mkdir()
        (directory / "nested.txt").write_bytes(b"nested")
        if args.workspace:
            expect_error(errno.ENOTEMPTY, directory.rmdir)
            moved = directory.with_suffix(".moved")
            with (directory / "nested.txt").open("rb", buffering=0) as nested:
                directory.rename(moved)
                assert nested.read() == b"nested"
                assert (moved / "nested.txt").read_bytes() == b"nested"
            (moved / "nested.txt").rename(renamed)
            moved.rmdir()
            renamed.unlink()
            assert not directory.exists()
            print("Writable workspace smoke passed")
        else:
            (directory / "nested.txt").unlink()
            expect_error(errno.EOPNOTSUPP, directory.rmdir)
            print(f"Writable mount smoke passed. Remove the empty test folder on Android: {directory.name}")
    finally:
        for entry in (path, renamed, temporary, directory / "nested.txt"):
            entry.unlink(missing_ok=True)
