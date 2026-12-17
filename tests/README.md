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
