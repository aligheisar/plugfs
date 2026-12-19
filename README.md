# PlugFS

PlugFS mounts user-authorized Android folders on Linux over USB using Android Open Accessory (AOA) and FUSE.

## Repository

`android/` contains the native Kotlin app; `linux/` contains the Rust CLI; `protocol/` defines the shared wire contract; `packaging/` contains packaging placeholders; `tests/` and `docs/` are for integration material; `.github/workflows/` builds each platform independently.

## Development setup (Arch Linux)

Install JDK 17, Android command-line tools/platform-tools and Android SDK platform 36/build-tools 36.0.0, Rust stable with rustup, and Just. For example, install `jdk17-openjdk android-sdk-cmdline-tools-latest android-platform-tools rustup just` from the appropriate Arch repositories/AUR, then install Rust stable with `rustup toolchain install stable`. The SDK packages can vary by repository; ensure SDK Platform 36 and Build Tools 36.0.0 are installed.

The optional USB simulator needs Rust 1.95 or later. Build it separately with `just build-simulator`; the normal build and tests do not require its newer toolchain. See [the simulator guide](docs/usb-simulator.md).

Set `JAVA_HOME=/usr/lib/jvm/java-17-openjdk` and `ANDROID_HOME=$HOME/Android/Sdk` (or your SDK path). Accept Android SDK licenses with `sdkmanager --licenses`. The Gradle Wrapper uses its documented distribution mirror.

## Build and tests

From the repository root run `just build`, `just test`, `just lint`, `just format` or `just check`. Platform-specific commands include `just build-android`, `just build-linux`, `just test-android`, and `just test-linux`. Android uses the checked-in Gradle Wrapper; Linux uses Cargo.

Install the debug APK on a connected Android 12+ device with `adb install -r android/app/build/outputs/apk/debug/app-debug.apk`. The app appears as PlugFS and launches when an accessory requests the PlugFS AOA identity (see `protocol/PROTOCOL.md`). Grant the accessory permission prompt when shown.

## USB echo

On Linux, build with `just build-linux` and inspect `plugfs devices` for manufacturer, product, and topology. Names come from Linux USB information and may be unavailable or generic in accessory mode; topology is the selector. To negotiate a phone that is not already in accessory mode, explicitly select its topology with `plugfs probe --device 1-2.3` (replace this example with the phone's bus and port path). Only the explicitly selected device receives AOA capability requests. An already connected AOA accessory is selected automatically only when it is the sole accessory; otherwise pass `--device BUS-PORTS`. Run `plugfs echo --device 1-2.3` or `plugfs put --device 1-2.3 ./file.txt` to exchange an echo or upload to `Downloads/PlugFS`. Re-enumeration is matched by USB bus and port path, not transient address. Android may show an accessory permission prompt. Install the sample udev rule under `packaging/udev/` and reconnect the device for ordinary USB access; do not run as root for normal operation. Device drivers and host configurations vary; this skeleton is not a robust interactive pairing tool.

## Limitations

The legacy `put` command writes one named file into `Downloads/PlugFS`. Use the FUSE mount for folder access. The Linux probe/echo/put commands may require a retry on hosts that delay AOA re-enumeration. Physical hardware behavior is outside CI.

## Mount Android storage

Install the Linux FUSE 3 runtime (`fusermount3`) and the PlugFS udev rule.
Choose a folder in the Android app, then start a foreground mount. Use
`plugfs devices` to find the USB bus and port selector when multiple devices
are attached.

```sh
mkdir -p ~/mnt/plugfs
plugfs mount ~/mnt/plugfs --device USB-BUS-PORT
# In another terminal, after approving access on Android:
ls -la ~/mnt/plugfs
plugfs unmount ~/mnt/plugfs
```

Open PlugFS on Android after AOA connects and approve read access for that
connection. The mount command waits up to two minutes for approval.
The mount uses the selected SAF folder and supports range reads on seekable
files. Ownership and permissions are synthesized for the mounting user.
Provider capacity is unavailable. Reopen a directory to refresh its listing.
File reads use FUSE direct I/O so later reads go through Android access checks.
An open file handle continues to refer to its original file after external
renames or deletion. Use **End USB access** to revoke live handles.
Memory mapping requires kernel support for FUSE direct-I/O mappings.
After a USB disconnect, unmount and reconnect for a fresh session.

Pass `--write` to `plugfs mount` for a writable mount, then choose
**Allow read and write access for this USB connection** on Android. If the
button is disabled, choose the folder again to obtain a write grant.

Writable SAF mounts support file creation, copying, offset writes, truncation,
file sync, directory creation, deletion of closed files, and same-directory
file renames to unused names. Saving in place works. Editors that replace an
existing file by renaming a temporary file receive an error and retain the
original file. Remove directories in Android's Files app. The SAF provider
exposes recursive directory deletion, so the mount rejects Linux `rmdir`.
Ownership, permission and timestamp changes are unsupported.

For directory deletion, moves across directories, or editors that save by
atomically replacing a file, choose **Share PlugFS workspace (read and write)**
after starting the writable mount. This shares a dedicated folder in PlugFS's
private app storage. Workspace files persist across connections and are removed
if PlugFS is uninstalled or its app data is cleared. Copy any files you want to
keep out of the workspace before clearing app data.

See the [read-only mount verification guide](tests/README.md) for a terminal
smoke test.


## USB performance

Both peers negotiate the v2 frame size automatically. Use a release Linux build
and add `--pipeline-reads` for large sequential requests. The optional
`mount --debug-bridge` comparison requires the debug APK and USB debugging.
See the [Phase 8.1 report](docs/phase-08.1-performance.md) for measurements,
setup, and limitations.
