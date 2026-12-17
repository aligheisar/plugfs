# PlugFS Development Roadmap

> Native Android filesystem access on Linux over USB.

## Vision

PlugFS is a remote filesystem over Android Open Accessory (AOA), not merely a file-transfer tool. Authorized Android storage should be accessible through ordinary Linux applications and file managers, with random-access I/O, concurrent requests, batched metadata, caching, and high-throughput USB communication.

## Target architecture

```text
Linux applications / VFS / Rust FUSE
                |
       PlugFS protocol client
                |
       Session / USB transport
                |
              USB/AOA
                |
       Android transport / session
                |
       Kotlin protocol server
                |
       Authorized storage backend
```

## Phase 00 — Proof of concept

- [x] Rust CLI and Kotlin Android application.
- [x] AOA discovery, negotiation, re-enumeration and bulk communication.
- [x] Four-byte big-endian length framing, 4 KiB payload limit and PING echo.
- [x] Experimental PUT1 upload into Downloads/PlugFS via MediaStore.
- [x] Foreground service, connection and upload notifications.
- [x] Sample udev permission rules.
- [x] USB/IP simulator and debug-only emulator bridge.
- [x] Guarded simulator integration tests; interrupted-upload cleanup documented as passing.
- [x] Validate physical AOA negotiation, permission UI and bidirectional communication.
- [x] Record baseline throughput and latency on real devices.

**Acceptance:** Existing proof of concept works reliably over physical USB.

## Phase 01 — Architecture and refactoring

- [ ] Evaluate 9P2000.L, SFTP and custom binary protocols against FUSE semantics; record the decision.
- [ ] Separate Rust CLI, USB transport, session and protocol codec.
- [ ] Separate Kotlin service lifecycle, transport, protocol and storage backend.
- [ ] Fix the Linux frame reader to retain trailing bytes from coalesced frames.
- [ ] Test fragmented and coalesced frames, partial transfers and timeouts.
- [ ] Fix ambiguous USB device selection and re-enumeration matching.
- [ ] Avoid disrupting unrelated USB devices during discovery.
- [ ] Preserve existing proof-of-concept and simulator tests.

**Acceptance:** Layers are independently testable and existing behavior remains intact.

## Phase 02 — Protocol v2

- [ ] Specify binary headers, magic, version, opcodes, request IDs, lengths, byte order and string encoding.
- [ ] Define structured errors, file/directory handles and 64-bit sizes and offsets.
- [ ] Define handshake, version and capability negotiation, bounded message sizes and session lifecycle.
- [ ] Define cancellation, resource limits and incompatible-version behavior.
- [ ] Implement Rust and Kotlin codecs with shared binary test vectors.
- [ ] Validate malformed messages and unknown operations.
- [ ] Update simulator framing assumptions and define v1 migration or retirement.
- [ ] Update [protocol specification](protocol/PROTOCOL.md).

**Acceptance:** Both implementations exchange identical validated messages with explicit compatibility rules.

## Phase 03 — Concurrent transport

- [ ] Implement independent receive/transmit processing and serialized frame writes.
- [ ] Multiplex multiple outstanding requests and out-of-order responses by request ID.
- [ ] Implement bounded queues, backpressure, timeouts, cancellation and failure propagation.
- [ ] Prevent bulk transfers from starving metadata requests.
- [ ] Replace sequential Android execution with bounded concurrent execution; synchronize shared state.
- [ ] Review simulator's 4 KiB frame and 16 KiB queue limits.
- [ ] Test concurrent traffic, fragmentation, coalescing and disconnects with pending requests.

**Acceptance:** Parallel operations work without corruption, deadlocks or unbounded memory growth.

## Phase 04 — Android filesystem backend

- [ ] Evaluate SAF, MediaStore and all-files access, including distribution restrictions.
- [ ] Select initial backend and user-authorized roots; document unsupported locations.
- [ ] Determine seekability, random-write and metadata capabilities.
- [ ] Implement storage abstraction, secure path resolution, metadata and enumeration.
- [ ] Implement session-scoped object IDs and handle management.
- [ ] Prevent traversal and unauthorized access; handle permission revocation.
- [ ] Define host authorization before exposing storage; clean up handles on disconnect.
- [ ] Preserve headless production service and provide necessary authorization/revocation UI.

**Acceptance:** Authorized storage is exposed through a secure, transport-independent backend.

## Phase 05 — Read-only native filesystem

- [ ] Implement LOOKUP, GETATTR, OPENDIR, READDIR, batched READDIRPLUS or equivalent, RELEASEDIR and STATFS.
- [ ] Implement OPEN, offset-based READ and RELEASE.
- [ ] Define directory pagination and continuation tokens; test thousands of entries.
- [ ] Evaluate Rust FUSE libraries; implement read-only adapter, inode lifecycle and errno mapping.
- [ ] Implement manual mount/unmount and concurrent FUSE requests.
- [ ] Test Dolphin, Nautilus, terminal browsing, document opening, thumbnails and video seeking.

**Acceptance:** Linux can mount and browse Android storage and read byte ranges without copying entire files first.

**Release target:** First usable read-only prototype.

## Phase 06 — Read-write filesystem

- [ ] Implement CREATE, offset-based WRITE, TRUNCATE, FLUSH, supported FSYNC and SETATTR.
- [ ] Support partial I/O, files larger than 4 GiB and multiple open handles.
- [ ] Implement MKDIR, RMDIR, UNLINK and RENAME.
- [ ] Define overwrite, atomicity, write acknowledgement and durability semantics.
- [ ] Handle insufficient storage, conflicts, interrupted writes and unsupported operations.
- [ ] Avoid blindly retrying non-idempotent operations.
- [ ] Enable writable FUSE and test copying both ways, editing, deletion and atomic-save workflows.

**Acceptance:** Ordinary file management works safely within backend capabilities.

## Phase 07 — USB performance

- [ ] Replace fixed 4 KiB application limit with bounded negotiated message sizes across host, Android and simulator.
- [ ] Benchmark transfer sizes; reuse buffers and minimize copies, allocations and per-chunk logging.
- [ ] Evaluate asynchronous libusb transfers and rusb limitations; pipeline transfers where supported.
- [ ] Validate physical AOA read/write boundaries and optimize Android stream processing.
- [ ] Measure negotiated USB speed, sequential throughput, random-read and metadata latency, concurrent I/O, CPU, memory and battery.
- [ ] Compare devices, cables and representative MTP workloads.

**Acceptance:** Performance settings are justified by real hardware measurements, not simulator throughput.

## Phase 08 — Caching and consistency

- [ ] Integrate Linux page cache, metadata and directory caches, and read-ahead.
- [ ] Define cache limits, expiration and consistency guarantees.
- [ ] Investigate Android change notifications; implement reliable invalidation with expiration fallback.
- [ ] Handle external changes and prevent stale writes from overwriting newer data.
- [ ] Invalidate session state on reconnect; defer write-back until durability is established.

**Acceptance:** Responsive browsing without silent consistency failures.

## Phase 09 — Plug-and-play

- [ ] Implement event-driven discovery, user daemon, automatic AOA negotiation, mount and unmount.
- [ ] Improve udev permissions; normal operation must not require root.
- [ ] Implement reconnect policies and multi-device support.
- [ ] Handle Android attach/detach, service restrictions and permission denial/revocation.
- [ ] Improve connection and concurrent progress notifications; preserve disconnect action.
- [ ] Define mount naming/location and evaluate desktop/GVfs integration.

**Acceptance:** Connecting an authorized phone makes storage available automatically.

## Phase 10 — Production hardening

- [ ] Audit host authorization, authentication/encryption requirements, storage boundaries and protocol validation.
- [ ] Audit resource limits, dependencies and licenses; verify debug TCP is excluded from release.
- [ ] Fuzz protocol; stress concurrency, large files/directories, interrupted writes, revocation, reconnect and cache consistency.
- [ ] Extend simulator integration coverage and physical-device compatibility testing.
- [ ] Implement structured session logs, latency and throughput metrics and actionable errors without sensitive file contents.
- [ ] Document unsupported filesystem semantics.

**Acceptance:** Malformed requests, storage failures and disconnects are handled safely.

## Phase 11 — Release

- [ ] Complete Arch Linux packaging, user service and udev installation.
- [ ] Prepare signed Android builds and release artifacts.
- [ ] Publish supported devices, Android versions and benchmarks.
- [ ] Document installation, troubleshooting, security, permissions and protocol compatibility.
- [ ] Release PlugFS v1.0.

## Continuous requirements

Apply security, bounded resource usage, unit tests, shared protocol vectors, simulator regression tests and CI checks throughout every phase. Revalidate physical USB behavior whenever transport changes. Keep architectural decisions documented.

```sh
just build
just test
just lint
just format
just check
just build-simulator
just test-simulator
```

With a running emulator and documented prerequisites:

```sh
tests/simulator-e2e.sh emulator-5554
```

## Open decisions

| Decision | Phase |
|---|---|
| Existing versus custom protocol | 01 |
| Wire format and message limits | 02 |
| Concurrency model | 03 |
| Android storage and authorization model | 04 |
| FUSE library | 05 |
| Write durability | 06 |
| Optimal USB transfer sizes | 07 |
| Cache consistency | 08 |
| Automatic mount policy | 09 |

## Repository references

- [README](README.md)
- [Protocol specification](protocol/PROTOCOL.md)
- [Linux implementation](linux/)
- [Android implementation](android/)
- [Simulator guide](docs/usb-simulator.md)
- [Simulator implementation](linux/src/bin/simulator.rs)
- [Integration tests](tests/simulator-e2e.sh)
- [udev rules](packaging/udev/99-plugfs.rules)
- [Development commands](justfile)

## Definition of success

Accessing Android storage feels like connecting an external drive, within Android's security and filesystem limitations. Prioritize performance, reliability, security and native filesystem behavior over graphical interfaces or additional platforms.

## Review limitations

Repository source and documentation were reviewed; tests were not independently executed. The phase 00 physical USB baseline is recorded in [tests/results/usb-benchmark-moto-g84.txt](tests/results/usb-benchmark-moto-g84.txt). The roadmap is a proposed implementation sequence, not a finalized protocol specification.
