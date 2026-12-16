# PlugFS

PlugFS is a lightweight Android and Linux foundation for USB file access over Android Open Accessory (AOA). This repository is a bootstrapping project: it demonstrates accessory detection, negotiation and framed echo only. It does not mount storage or replace MTP yet.

## Repository

`android/` contains the native Kotlin app; `linux/` contains the Rust CLI; `protocol/` defines the shared wire contract; `packaging/` contains packaging placeholders; `tests/` and `docs/` are for integration material; `.github/workflows/` builds each platform independently.

## Development setup (Arch Linux)

Install JDK 17, Android command-line tools/platform-tools and Android SDK platform 36/build-tools 36.0.0, Rust stable with rustup, and Just. For example, install `jdk17-openjdk android-sdk-cmdline-tools-latest android-platform-tools rustup just` from the appropriate Arch repositories/AUR, then install Rust stable with `rustup toolchain install stable`. The SDK packages can vary by repository; ensure SDK Platform 36 and Build Tools 36.0.0 are installed.

Set `JAVA_HOME=/usr/lib/jvm/java-17-openjdk` and `ANDROID_HOME=$HOME/Android/Sdk` (or your SDK path). Accept Android SDK licenses with `sdkmanager --licenses`. Android dependencies are resolved through the [Myket Maven mirror](https://maven.myket.ir); the Gradle Wrapper uses its documented distribution mirror. If an SDK package is unavailable from your SDK manager, Myket publishes `sdk-archives.csv` for manual package download and installation.

## Build and tests

From the repository root run `just build`, `just test`, `just lint`, `just format` or `just check`. Platform-specific commands include `just build-android`, `just build-linux`, `just test-android`, and `just test-linux`. Android uses the checked-in Gradle Wrapper; Linux uses Cargo.

Install the debug APK on a connected Android 12+ device with `adb install -r android/app/build/outputs/apk/debug/app-debug.apk`. The app appears as PlugFS and launches when an accessory requests the PlugFS AOA identity (see `protocol/PROTOCOL.md`). Grant the accessory permission prompt when shown.

## USB echo

On Linux, build with `just build-linux`, inspect `plugfs devices`, then invoke `plugfs probe` to negotiate AOA. Run `plugfs echo` to exchange the protocol's framed echo payload, or `plugfs put ./file.txt` to copy one file to `Downloads/PlugFS` on the phone. Android may show an accessory permission prompt. Linux USB access generally requires a udev rule for the AOA vendor/product IDs; install the sample under `packaging/udev/` and reconnect the device. Do not run as root for normal operation. Device drivers and host configurations vary; this skeleton is not a robust interactive pairing tool.

## Limitations

There is no filesystem, FUSE/GVfs integration, directory browsing, overwrite UI, cryptography, release signing or automatic reconnection policy. The initial `put` command only writes a single named file into `Downloads/PlugFS`; it does not implement a general file manager. The Linux probe/echo/put commands may require a retry on hosts that delay AOA re-enumeration. Physical hardware behavior is outside CI.
