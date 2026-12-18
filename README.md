# PlugFS

PlugFS is a lightweight Android and Linux foundation for USB file access over Android Open Accessory (AOA). This repository is a bootstrapping project: it demonstrates accessory detection, negotiation and framed echo only. It does not mount storage or replace MTP yet.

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

There is no filesystem, FUSE/GVfs integration, directory browsing, overwrite UI, cryptography, release signing or automatic reconnection policy. The initial `put` command only writes a single named file into `Downloads/PlugFS`; it does not implement a general file manager. The Linux probe/echo/put commands may require a retry on hosts that delay AOA re-enumeration. Physical hardware behavior is outside CI.

## Mount Android storage read-only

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
Memory mapping requires kernel support for FUSE direct-I/O mappings.
After a USB disconnect, unmount and reconnect for a fresh session.

See the [read-only mount verification guide](tests/README.md) for a terminal
smoke test.
