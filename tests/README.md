Unit tests live with their native platform projects: `linux/src/main.rs` and `android/app/src/test/`.

For a root-assisted virtual USB integration run, build the debug AVD APK and
Linux binaries with `just build` and `just build-simulator` (the simulator needs
Rust 1.95 or later), boot an Android emulator, then run
`tests/simulator-e2e.sh emulator-5554`. Open PlugFS in the emulator Device panel
when prompted. The script refuses non-emulator serial names, requires `lsusb`
and a free VHCI controller, and runs the production CLI in a private mount
namespace exposing only VHCI USB device nodes. It preserves pre-existing reverse mappings and log history, and
covers AOA discovery/re-enumeration, udev events, echo, PUT, lifecycle commands,
and interrupted upload cleanup. It requires `vhci_hcd` and noninteractive sudo;
see [`docs/usb-simulator.md`](../docs/usb-simulator.md).

Physical-device tests still require a compatible AOA device and suitable USB
permissions.

## Read-only mount smoke test

Copy a fixture tree to a dedicated folder such as `Documents/PlugFSPhase5`
with `adb push`, then select it in PlugFS. Include a text file, a binary file
larger than 64 KiB, and nested entries. For a pagination stress run, include
several thousand small files in one directory. Start `plugfs mount` against
the physical device's USB topology and approve the connection in PlugFS.
For the emulator use the debug v2 bridge and the simulator's USB topology.
Approve that connection independently.

```sh
python3 tests/read-only-mount.py ~/mnt/plugfs /path/to/local/fixtures
plugfs unmount ~/mnt/plugfs
```

The check compares enumeration and file metadata, performs concurrent reads
and out-of-order byte ranges, and checks that opening a file for writing
fails. For desktop checks, open the mount in Dolphin and Nautilus, open a
document, enable thumbnails, and seek forward and backward in a mounted
video. Record each app and device tested.
