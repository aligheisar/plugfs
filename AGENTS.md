# Agent guidance

## Architecture

- Android is a headless Kotlin application using platform APIs only. `MainActivity` requests accessory permission and starts a foreground service only after an accessory is attached and permission is granted. The service echoes frames and accepts the narrow `PUT1` upload to `Downloads/PlugFS` through MediaStore.
- Linux is a small Rust CLI. `rusb` handles USB, `clap` parses commands and `tracing` emits logs. Keep USB negotiation and framing compatible with `protocol/PROTOCOL.md`.
- Platform dependencies remain isolated. Do not add a filesystem, FUSE, GVfs, kernel driver, persistent disconnected service or custom cryptography at this stage.

## Conventions and constraints

- Prefer simple, explicit code and standard platform APIs. No Compose, AppCompat or XML layouts.
- Treat USB attach/detach and permission denial as normal conditions; close handles/streams promptly.
- No root requirement for ordinary USB use. Packaging rules should grant access to the appropriate user group.
- The upload endpoint accepts a plain basename and writes only under `Downloads/PlugFS`; do not turn it into arbitrary path access or add broad storage permissions.
- Keep the wire contract versioned and update both implementations together.

## Verification

Use the root Justfile: `just build`, `just test`, `just lint`, `just format`, `just check`, `just clean`. Platform commands are listed in README.md. For Linux also run `cargo run -- --help`, `cargo run -- devices`, `cargo run -- probe`, and `cargo run -- echo`. Hardware echo needs a compatible AOA host and Android device.
