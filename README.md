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

## Install and uninstall

After building, run these commands from the repository root:

```sh
# Install the CLI, udev rules, systemd user unit, and optional Nemo integration.
# Replace the example ID with the phone's normal USB ID from plugfs devices.
linux/target/debug/plugfs install linux --usb-id 18d1:4e11 --nemo

# Install or update the Android app on a device with USB debugging enabled.
plugfs install android android/app/build/outputs/apk/debug/app-debug.apk --serial SERIAL

# Uninstall the Android app and its private data, including its workspace.
plugfs uninstall android --serial SERIAL

# Stop active automatic mounts and remove the Linux CLI, unit and rules.
plugfs uninstall linux
```

Android commands require `adb` and an authorized device. Use `adb devices`
to find its serial. You can omit `--serial` when ADB has only one target.
Android uninstallation leaves files in shared storage, including prior
uploads in `Downloads/PlugFS`.

The Linux installer defaults to `~/.local/bin`. Use `--bin-dir` to choose
another directory. Run it as your desktop user. It requests `sudo` for the
udev configuration and expects `fusermount3` and a running systemd user
manager. See the [plug-and-play guide](docs/plug-and-play.md) for other
configuration details.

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

Shared folders are mounted read-only. For writes, pass `--write` to
`plugfs mount` and choose **Share PlugFS workspace (read and write)** on Android.
This shares a dedicated folder in PlugFS's
private app storage. Workspace files persist across connections and are removed
if PlugFS is uninstalled or its app data is cleared. Copy any files you want to
keep out of the workspace before clearing app data.

See the [read-only mount verification guide](tests/README.md) for a terminal
smoke test.


See the [plug-and-play guide](docs/plug-and-play.md) to mount approved phones
automatically through a udev-activated user service.

## USB performance

Both peers negotiate the v2 frame size automatically. Use a release Linux build
and add `--pipeline-reads` for large sequential requests. The optional
`mount --debug-bridge` comparison requires the debug APK and USB debugging.
See the [Phase 8.1 report](docs/phase-08.1-performance.md) for measurements,
setup, and limitations.
