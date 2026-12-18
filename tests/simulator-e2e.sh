#!/usr/bin/env bash
set -euo pipefail

# Explicitly scoped, privileged vhci_hcd integration run. Requires adb, an
# already-running Android emulator, sudo -n, and plugfs-sim/plugfs built.
SERIAL=${1:?usage: simulator-e2e.sh emulator-5554}
PROTOCOL=${PLUGFS_TEST_PROTOCOL:-1}
[[ "$PROTOCOL" == 1 || "$PROTOCOL" == 2 ]] || { echo "invalid PLUGFS_TEST_PROTOCOL" >&2; exit 2; }
[[ "$SERIAL" =~ ^emulator-[0-9]+$ ]] || { echo "refusing non-emulator serial: $SERIAL" >&2; exit 2; }
ROOT=$(cd "$(dirname "$0")/.." && pwd)
SIM="$ROOT/linux/target/debug/plugfs-sim"
CLI="$ROOT/linux/target/debug/plugfs"
UDEVADM=$(command -v udevadm || true)
LSUSB=$(command -v lsusb || true)
SOCKET="${TMPDIR:-/tmp}/plugfs-sim-$$.sock"
PIDFILE=${SOCKET%.sock}.pid
FORWARD=45831
FORWARD_CREATED=0
NAME="plugfs-sim-e2e-$$.txt"
TMPDIR_TEST=$(mktemp -d "${TMPDIR:-/tmp}/plugfs-sim-e2e.XXXXXX")
TMPFILE="$TMPDIR_TEST/$NAME"
SIM_PID=
SIM_STARTED=0
cleanup() {
    set +e
    if [[ "$FORWARD_CREATED" == 1 ]]; then adb -s "$SERIAL" reverse --remove "tcp:$FORWARD" >/dev/null 2>&1; fi
    adb -s "$SERIAL" shell "rm -f /sdcard/Download/PlugFS/$NAME" >/dev/null 2>&1
    if [[ "$SIM_STARTED" == 1 ]]; then
        if [[ -S "$SOCKET" ]]; then sudo -n env PLUGFS_SIM_SOCKET="$SOCKET" "$SIM" stop >/dev/null 2>&1; fi
        for _ in {1..100}; do [[ ! -S "$SOCKET" ]] && break; sleep .1; done
        if [[ ! -S "$SOCKET" ]]; then
            sudo -n rm -f "${SOCKET%.sock}.log"
        else
            echo "simulator did not stop; inspect $SOCKET and VHCI status" >&2
        fi
    fi
    if [[ -n "${UDEV_PID:-}" ]]; then sudo -n kill "$UDEV_PID" >/dev/null 2>&1; fi
    sudo -n rm -rf -- "$TMPDIR_TEST"
}
trap cleanup EXIT INT TERM

adb -s "$SERIAL" get-state | grep -qx device
adb devices -l | awk -v s="$SERIAL" '$1 == s { print; found=1 } END { exit !found }' | grep -q 'model:sdk_' || {
    echo "selected emulator does not report an Android SDK model: $SERIAL" >&2; exit 2;
}
# Restrict the production CLI's USB device nodes to VHCI buses in a private
# mount namespace. Physical USB devices remain visible to the desktop, but
# cannot be opened by libusb inside the test.
[[ -n "$LSUSB" ]] || { echo "lsusb is required to verify USB isolation; install usbutils" >&2; exit 2; }
"$LSUSB" >/dev/null || { echo "lsusb failed" >&2; exit 2; }
[[ -x "$SIM" && -x "$CLI" ]] || { echo "build Linux binaries first" >&2; exit 2; }
sudo -n modprobe vhci_hcd
sudo -n test -w /sys/devices/platform/vhci_hcd.0/attach
if awk 'NR > 1 && $3 != "004" { busy=1 } END { exit busy }' /sys/devices/platform/vhci_hcd.0/status; then :; else
    echo "refusing simulator E2E: VHCI already has attached devices" >&2; exit 2
fi
run_usb() {
    sudo -n unshare --mount --propagation private bash -eu -c '
        scratch=$1; shift
        mkdir -p "$scratch/buses"
        buses=""
        for path in /sys/devices/platform/vhci_hcd.0/usb*/busnum; do
            [[ -f "$path" ]] || continue
            number=$(printf "%03d" "$(cat "$path")")
            mkdir -p "$scratch/buses/$number"
            mount --bind "/dev/bus/usb/$number" "$scratch/buses/$number"
            buses="$buses $number"
        done
        [[ -n "$buses" ]] || { echo "no VHCI buses found" >&2; exit 1; }
        mount -t tmpfs -o mode=755 tmpfs /dev/bus/usb
        for number in $buses; do
            mkdir -p "/dev/bus/usb/$number"
            mount --bind "$scratch/buses/$number" "/dev/bus/usb/$number"
        done
        exec "$@"
    ' _ "$TMPDIR_TEST" "$CLI" "$@"
}
if [[ -n "$UDEVADM" ]]; then
    sudo -n "$UDEVADM" monitor --kernel --udev --property >"$TMPDIR_TEST/udev.log" 2>&1 &
    UDEV_PID=$!
    sleep .2
fi
printf 'PlugFS simulator integration test %s\n' "$(date -Is)" >"$TMPFILE"

sudo -n env PLUGFS_SIM_SOCKET="$SOCKET" "$SIM" start
SIM_STARTED=1
sudo -n env PLUGFS_SIM_SOCKET="$SOCKET" "$SIM" status
"$LSUSB" -d 04e8:6860 | grep -q '04e8:6860'
SIM_TOPOLOGY=$(sudo -n env PLUGFS_SIM_SOCKET="$SOCKET" "$SIM" status | sed -n 's/.*"busid": "\([^"]*\)".*/\1/p' | head -1)
[[ -n "$SIM_TOPOLOGY" ]] || { echo "simulator topology unavailable" >&2; exit 1; }
run_usb devices
if adb -s "$SERIAL" reverse --list | awk -v p="tcp:$FORWARD" '$2 == p { found=1 } END { exit !found }'; then
    adb -s "$SERIAL" reverse --list | awk -v p="tcp:$FORWARD" '$2 == p && $3 == p { found=1 } END { exit !found }' || { echo "existing reverse mapping has a different destination" >&2; exit 1; }
else
    adb -s "$SERIAL" reverse "tcp:$FORWARD" "tcp:$FORWARD"
    FORWARD_CREATED=1
fi
LOG_MARKER="PLUGFS_E2E_START_$$"
adb -s "$SERIAL" shell log -p i -t PlugFS "$LOG_MARKER"
if [[ "$PROTOCOL" == 2 ]]; then
    echo "Open plugfs-debug://v2 in PlugFS on the emulator; waiting for its debug receiver to connect."
else
    echo "Open plugfs-debug://v1 in PlugFS on the emulator; waiting for its debug receiver to connect."
fi
for _ in {1..600}; do
    if adb -s "$SERIAL" logcat -d -s PlugFS | sed -n "/$LOG_MARKER/,$ p" | grep -q 'Debug simulator TCP connected'; then break; fi
    sleep .1
done
adb -s "$SERIAL" logcat -d -s PlugFS | sed -n "/$LOG_MARKER/,$ p" | grep -q 'Debug simulator TCP connected' || {
    echo "debug TCP receiver did not connect; current AVD package may not include the debug receiver" >&2; exit 1;
}
if [[ "$PROTOCOL" == 2 ]]; then
    run_usb v2-check --device "$SIM_TOPOLOGY"
    echo "v2 simulator integration passed for $SERIAL"
    exit 0
fi
run_usb probe --device "$SIM_TOPOLOGY"
"$LSUSB" -d 18d1:2d00 | grep -q '18d1:2d00'
run_usb echo --device "$SIM_TOPOLOGY"
run_usb put --device "$SIM_TOPOLOGY" "$TMPFILE"
if [[ -n "$UDEVADM" ]]; then
    BUSID=$(sudo -n env PLUGFS_SIM_SOCKET="$SOCKET" "$SIM" status | sed -n 's/.*"busid": "\([^"]*\)".*/\1/p' | head -1)
    sudo -n "$UDEVADM" settle
    sudo -n "$UDEVADM" info --query=property --path="/sys/bus/usb/devices/$BUSID" >"$TMPDIR_TEST/device.properties"
    grep -qx 'ID_VENDOR_ID=18d1' "$TMPDIR_TEST/device.properties"
    grep -qx 'ID_MODEL_ID=2d00' "$TMPDIR_TEST/device.properties"
    grep -q 'ACTION=add' "$TMPDIR_TEST/udev.log"
fi
sudo -n env PLUGFS_SIM_SOCKET="$SOCKET" "$SIM" disconnect
if [[ -n "$UDEVADM" ]]; then
    sudo -n "$UDEVADM" settle
    grep -q 'ACTION=remove' "$TMPDIR_TEST/udev.log"
fi
sudo -n env PLUGFS_SIM_SOCKET="$SOCKET" "$SIM" status
sudo -n env PLUGFS_SIM_SOCKET="$SOCKET" "$SIM" connect
sudo -n env PLUGFS_SIM_SOCKET="$SOCKET" "$SIM" reconnect
run_usb echo --device "$SIM_TOPOLOGY"

# Device log confirms MediaStore publication; unique names allow reliable removal.
adb -s "$SERIAL" logcat -d -s PlugFS | grep -q "Saved $NAME ("
adb -s "$SERIAL" shell cat "/sdcard/Download/PlugFS/$NAME" | cmp - "$TMPFILE"
adb -s "$SERIAL" shell "rm -f /sdcard/Download/PlugFS/$NAME"

# Interrupt a large upload by stopping the simulator bridge after Android has
# created its pending MediaStore row. The service must delete that row on EOF.
dd if=/dev/zero of="$TMPDIR_TEST/plugfs-interrupt.bin" bs=1M count=256 status=none
INTERRUPT_MARKER="PLUGFS_INTERRUPT_START_$$"
adb -s "$SERIAL" shell log -p i -t PlugFS "$INTERRUPT_MARKER"
run_usb put --device "$SIM_TOPOLOGY" "$TMPDIR_TEST/plugfs-interrupt.bin" >"$TMPDIR_TEST/put.log" 2>&1 &
PUT_PID=$!
for _ in {1..100}; do
    if adb -s "$SERIAL" logcat -d -s PlugFS | sed -n "/$INTERRUPT_MARKER/,$ p" | grep -q 'Receiving plugfs-interrupt.bin'; then break; fi
    sleep .05
done
adb -s "$SERIAL" logcat -d -s PlugFS | sed -n "/$INTERRUPT_MARKER/,$ p" | grep -q 'Receiving plugfs-interrupt.bin' || {
    echo "Android did not begin the interruption fixture upload" >&2; exit 1;
}
sudo -n env PLUGFS_SIM_SOCKET="$SOCKET" "$SIM" stop >/dev/null
if wait "$PUT_PID"; then
    echo "large upload finished before the simulator bridge stopped" >&2; exit 1
fi
for _ in {1..100}; do
    if adb -s "$SERIAL" logcat -d -s PlugFS | sed -n "/$INTERRUPT_MARKER/,$ p" | grep -q 'Aborted pending upload plugfs-interrupt.bin; removed=true'; then break; fi
    sleep .05
done
adb -s "$SERIAL" logcat -d -s PlugFS | sed -n "/$INTERRUPT_MARKER/,$ p" | grep -q 'Aborted pending upload plugfs-interrupt.bin; removed=true' || {
    echo "Android did not confirm removal of the interrupted upload" >&2; exit 1;
}
trap - EXIT INT TERM
cleanup
echo "simulator integration passed for $SERIAL"
