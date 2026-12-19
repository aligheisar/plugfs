#!/usr/bin/env python3
"""Verify pending MediaStore cleanup after v1 debug transport EOF."""

import argparse
import socket
import struct
import subprocess
import time
import uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", help="Android emulator serial")
    args = parser.parse_args()
    if not args.serial.startswith("emulator-"):
        parser.error("this test requires an Android emulator")
    adb = ["adb", "-s", args.serial]
    port = "tcp:45831"
    mappings = subprocess.check_output([*adb, "reverse", "--list"], text=True).splitlines()
    if any(len(line.split()) >= 2 and line.split()[1] == port for line in mappings):
        parser.error(f"{port} is already forwarded; use an idle emulator bridge")
    name = f"plugfs-interrupt-{uuid.uuid4()}.bin"
    path = name.encode("ascii")

    def frame(payload):
        return struct.pack(">I", len(payload)) + payload

    with socket.socket() as listener:
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind(("127.0.0.1", 45831))
        listener.settimeout(45)
        listener.listen(1)
        subprocess.run([*adb, "reverse", port, port], check=True)
        try:
            print("Open plugfs-debug://v1 in PlugFS on the emulator.", flush=True)
            connection, _ = listener.accept()
            with connection:
                connection.settimeout(5)
                connection.sendall(frame(struct.pack(">4sQH", b"PUT1", 65536, len(path)) + path))
                with connection.makefile("rb") as reader:
                    if reader.read(9) != frame(b"READY"):
                        raise RuntimeError("The Android service did not open a pending upload")
                connection.sendall(frame(b"partial payload"))
                connection.shutdown(socket.SHUT_WR)
            expected = f"Aborted pending upload {name}; removed=true"
            until = time.monotonic() + 10
            while time.monotonic() < until:
                logs = subprocess.check_output([*adb, "logcat", "-d", "-s", "PlugFS"], text=True)
                if expected in logs:
                    print("Partial upload EOF removed the pending MediaStore entry.")
                    return
                time.sleep(0.25)
            raise RuntimeError("No confirmation that MediaStore removed the pending entry")
        finally:
            subprocess.run([*adb, "reverse", "--remove", port], check=True)


if __name__ == "__main__":
    main()
