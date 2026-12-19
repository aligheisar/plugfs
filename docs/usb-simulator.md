# Virtual USB simulator

## Scope and compatibility

The first simulator gate is generic USB/IP enumeration through Linux's
`vhci_hcd`. PlugFS's Android application implements Android Open Accessory
(AOA): the host negotiates AOA on a physical Android USB device, then Android
disconnects and re-enumerates with accessory VID/PID. The current protocol
defines framed `PING` echo and the narrow `PUT1` upload; see
[`protocol/PROTOCOL.md`](../protocol/PROTOCOL.md).

## PlugFS framing in the simulator

The simulated USB accessory is a v1 transport bridge, not a PlugFS protocol
peer. Production Linux code negotiates AOA and uses the accessory bulk IN/OUT
endpoints with the same v1 records as a physical phone: four-byte unsigned
big-endian payload length followed by a nonempty payload of at most 131112 bytes.
The bridge enforces this absolute ceiling. The endpoints enforce the 4096-byte
v1 and pre-HELLO ceiling and the selected v2 limit.
TCP read boundaries and USB transfer boundaries are independent; the bridge
buffers TCP bytes until a complete record is available and returns the framed
bytes from USB IN. It checks the length prefix and rejects zero or oversized
records by closing the bridge client. It does not interpret `PING`, `PUT1`, or
reply to either locally.

The simulator connects this bulk stream to one debug client on loopback TCP
port 45831. The Android emulator's debug service handles the actual v1
application exchange. A missing bridge client does not produce a successful
echo. Disconnect/reset clears buffered and partial bridge data, so an
incomplete record is discarded with that connection.

The simulator does not currently implement v2 HELLO or v2 envelope handling.
The bridge's record-size check alone does not establish protocol compatibility.
The debug bridge selects v1 by default; the `plugfs-debug://v2` debug-only deep link selects v2 explicitly. A v2 simulator mode must
not probe or fall back between versions on the same connection.

Linux `vhci_hcd` is an importing host controller. A device can be supplied by
a server backed by a USB device controller (UDC), or by a purpose-built
USB/IP simulator. The `usbip-vudc` module needs a gadget implementation;
`vhci_hcd` alone does not provide an exported device. Android's emulator is not
a USB/IP server or an AOA gadget.

## Host inspection and implementation (2026-12-17)

On Arch Linux `6.18.63-2-lts`, matching `vhci-hcd`, `usbip-core`, `usbip-host`,
`usbip-vudc`, and `dummy_hcd` modules were available. `vhci_hcd` exposes 16
ports. `sudo -n` works, but an ordinary process cannot write its sysfs attach
file. `/sys/class/udc` is absent, so the kernel gadget route is unavailable.

The `usbip` command was absent. The `usbutils` package was subsequently
installed to provide `lsusb` for integration testing.

The opt-in `linux/src/bin/simulator.rs` executable uses the MIT OR Apache-2.0
[`vusb` Rust library](https://crates.io/crates/vusb) (USB/IP transport and
`vhci_hcd` attachment). Source inspection confirmed that `vusb` models vendor
control requests, custom descriptors and bulk endpoints, and that its
`take_renumeration` hook detaches and re-imports the device using the model's
new descriptors. No fork was needed. The simulator starts as a Samsung-like
Android identity (`04e8:6860`), answers AOA requests 51/52/53, and comes back
as `18d1:2d00` with a vendor-specific interface and bulk endpoints. Its bulk
function waits for a debug TCP client; it never fabricates local echo replies.
A disconnect clears queued and partial bridge data. USB records are buffered in bounded queues of 131116 bytes per direction and passed over loopback TCP port 45831; USB OUT NAKs when the
bounded capacity is full. Build and run it with
`vhci_hcd` loaded:

```sh
cargo build --manifest-path linux/Cargo.toml --features simulator --bin plugfs-sim
sudo linux/target/debug/plugfs-sim
```

The simulator requires Rust 1.95 or later because of `vusb`. The normal
PlugFS CLI and default tests do not enable this dependency. Use
`just build-simulator` and `just test-simulator` for the opt-in simulator.

For the Android emulator bridge, configure emulator reverse forwarding and open
`plugfs-debug://v1` in PlugFS from the emulator Device panel. The debug deep link sends the broadcast
while the app is foregrounded, then the debug-only receiver starts the service:

```sh
adb reverse tcp:45831 tcp:45831
```

`plugfs-sim` is opt-in; the production `plugfs` default and commands do not
change. It now exposes lifecycle commands backed by `vusb`'s per-process Unix
control socket:

```sh
sudo linux/target/debug/plugfs-sim start
sudo linux/target/debug/plugfs-sim status
sudo linux/target/debug/plugfs-sim disconnect
sudo linux/target/debug/plugfs-sim connect
sudo linux/target/debug/plugfs-sim reconnect
sudo linux/target/debug/plugfs-sim stop
```

`start` daemonizes a process and stores a PID beside the default socket in the
system temporary directory. When started with sudo, the path uses `SUDO_UID`,
so follow-up commands should also use sudo to resolve the same socket. Set
`PLUGFS_SIM_SOCKET` before each command to use another instance path. `disconnect`/`connect` issue `unplug` and
`replug`; `reconnect` issues `reset` (fresh model, re-enumerated descriptors).
`stop` sends `quit`, detaches the virtual device and removes the socket and PID
file. The JSON log remains beside them for diagnosis.
SIGINT and SIGTERM also request a graceful detach. SIGKILL and power loss cannot
run process cleanup; inspect `/sys/devices/platform/vhci_hcd.0/status` for a
remaining port and identify its owner before detaching anything manually. Never
detach all VHCI ports indiscriminately, as other USB/IP devices may be in use.
The socket remains a Unix-domain socket with vusb's existing permissions.
The socket and PID file are removed when the simulator exits. `--cycles COUNT`
remains supported. Structured lifecycle messages go to a per-instance JSON log;
vusb provides transfer details via its control protocol and status JSON.

The debug APK has simulator deep links that start the debug receiver while the app
is foregrounded. Both APKs have the PlugFS storage settings launcher.

`tests/simulator-e2e.sh emulator-5554` is an explicit root-assisted integration
script. It rejects every serial not in the `emulator-N` form, checks that adb
recognizes the selected target as an emulator, and requires `lsusb`, a free
VHCI controller and `sudo -n`. The production CLI runs in a private mount
namespace exposing USB device nodes only for VHCI buses, so it cannot open
physical USB peripherals. The script picks an isolated control socket and
unique upload basename, preserves pre-existing reverse mappings, and cleans
up its own upload, simulator process, socket, log and PID file. It runs discovery, AOA
re-enumeration, echo, PUT, udev property/event checks, disconnect/reconnect/reset,
and an interrupted upload whose pending MediaStore row must be deleted. Do not
use it against a physical device.

Validation on this host: the production `plugfs devices` command saw
`04e8:6860`; production `plugfs probe` sent version request 51, all six
identification writes 52, and start request 53, then reported `AOA ready:
18d1:2d00`. The VHCI status table showed an occupied port during the session.
Production `plugfs echo` negotiated again, claimed interface 0 with bulk IN
`0x81` and OUT `0x02`, wrote the 8-byte framed PING and received the matching
response. This experimentally validates both re-enumeration and the existing
host bulk framing against the simulator. The simulator was stopped and VHCI
returned to all-free ports.

The harness verified both identities with `lsusb` and captured udev add and
remove events. `usbip` remains unavailable. `vhci_hcd` status exposes connection
state, not endpoint descriptors; endpoint selection was confirmed by the
production libusb code instead. No physical Android device was used. The Linux
simulator exercises the host-side AOA negotiation and bulk framing; it does
not run Android's accessory service or exercise Android USB permission UI.
No filesystem, FUSE, or gadget was added.

## Remaining verification

`usbip` remains unavailable on this host. The integration script
captures and checks udev add and remove events and accessory properties, and verifies
interrupted-upload cleanup. The simulator attaches locally through `vhci_hcd`;
it does not listen on a USB/IP network port.

## Runtime bridge verification (2026-12-17)

The earlier `AddrInUse` diagnosis was incorrect: no simulator process,
listener, or path existed at `/tmp/plugfs-sim.sock`. The collision was on TCP
port 45831: `adb forward tcp:45831 tcp:45831` owns a host listener on that
address. The simulator now uses `/tmp/plugfs-sim-<pid>.sock`; `vusb` checks a
pre-existing Unix socket for a live listener and removes only a stale socket.
VHCI attachment requires root on this host, so the simulator was run with
`sudo -n`.

The Android 12 AVD connected through `adb reverse`. Production `plugfs echo`
completed through USB/IP AOA, then production `plugfs put` wrote a 36-byte
file. Android logged the MediaStore save, and the file and contents were
verified at `/sdcard/Download/PlugFS/plugfs-e2e.txt`. A 64 MiB PUT also
completed; it was removed after verification. An earlier run exposed a
simulator bug that forwarded OUT frames twice; the duplicate forwarding path
was removed.

Both successful transfers and normal simulator shutdown were verified at that
time. The later guarded integration run below also covers interrupted cleanup.
The bridge does not represent a physical Android USB attach/detach.

The debug transport and `INTERNET` permission are merged from `src/debug`;
the release merged manifest contains neither. `DebugTcpReceiver` is a debug-only
broadcast entry point for the existing headless service. A debug-only deep link keeps the app foreground while sending that broadcast, so Android 12 allows
the receiver to start the service.

## Guarded integration run (2026-12-17)

`tests/simulator-e2e.sh emulator-5554` completed against the current Android 12
AVD after a clean debug rebuild. It verified AOA discovery and re-enumeration,
PING echo, a 60-byte PUT, udev properties and add events, disconnect/reconnect/
reset, and a 256 MiB upload interrupted by controlled simulator shutdown. The
service logged `removed=true` for the pending MediaStore row. The harness removed
the completed test file, reverse mapping, process socket/PID/log and temporary
host files; VHCI returned to free ports. It rejects non-emulator serial names
before it starts the simulator. A later run with `usbutils` installed also
verified both identities with `lsusb`, udev add and remove events, and the
uploaded file's contents byte for byte while the production CLI was isolated
from physical USB device nodes.

For a v2 control-session check, run `PLUGFS_TEST_PROTOCOL=2 tests/simulator-e2e.sh emulator-5554` and open `plugfs-debug://v2` in the emulator when prompted. This exercises HELLO and GOODBYE through the USB/IP bridge; filesystem operations are not yet implemented.
