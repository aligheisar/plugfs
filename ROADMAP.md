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

- [x] Evaluate 9P2000.L, SFTP and custom binary protocols against FUSE semantics; record the decision.
- [x] Separate Rust CLI, USB transport, session and protocol codec.
- [x] Separate Kotlin service lifecycle, transport, protocol and storage backend.
- [x] Fix the Linux frame reader to retain trailing bytes from coalesced frames.
- [x] Test fragmented and coalesced frames, partial transfers and timeouts.
- [x] Fix ambiguous USB device selection and re-enumeration matching.
- [x] Avoid disrupting unrelated USB devices during discovery.
- [x] Preserve existing proof-of-concept and simulator tests.

**Acceptance:** Layers are independently testable and existing behavior remains intact.

## Phase 02 — Protocol v2

- [x] Specify binary headers, magic, version, opcodes, request IDs, lengths, byte order and string encoding (see [protocol specification](protocol/PROTOCOL.md)).
- [x] Define structured errors, file/directory handles and 64-bit sizes and offsets (see [protocol specification](protocol/PROTOCOL.md)).
- [x] Define handshake, version and capability negotiation, bounded message sizes and session lifecycle (see [protocol specification](protocol/PROTOCOL.md)).
- [x] Define cancellation, resource limits and incompatible-version behavior (see [protocol specification](protocol/PROTOCOL.md)).
- [x] Implement Rust and Kotlin codecs with shared binary test vectors.
- [x] Validate malformed messages and unknown operations.
- [x] Update simulator framing assumptions and define v1 migration or retirement.
- [x] Update [protocol specification](protocol/PROTOCOL.md) with the remaining Phase 02 decisions.

**Acceptance:** Both implementations exchange identical validated messages with explicit compatibility rules.

## Phase 03 — Concurrent transport

- [x] Implement independent receive/transmit processing and serialized frame writes.
- [x] Multiplex multiple outstanding requests and out-of-order responses by request ID.
- [x] Implement bounded queues, backpressure, timeouts, cancellation and failure propagation.
- [x] Prevent bulk transfers from starving metadata requests.
- [x] Replace sequential Android execution with bounded concurrent execution; synchronize shared state.
- [x] Review simulator's 4 KiB frame and 16 KiB queue limits.
- [x] Test concurrent traffic, fragmentation, coalescing and disconnects with pending requests.

The simulator retains its 4096-byte payload cap and separate 16 KiB byte queue per direction. The queue is a transport bound and does not determine the v2 request window. The Linux v2 batch check passed through USB/IP on emulator-5554 and over physical AOA on a Motorola moto g84 5G. Both device runs covered HELLO, pipelined requests, CANCEL for a completed target, and GOODBYE. The Linux transport tests cover fragmented and coalesced replies and EOF with a reply pending. Android tests cover active cancellation, backpressure, a stalled writer, a write failure, and worker interruption on disconnect. The device smoke tests did not inject a live disconnect.

**Acceptance:** Parallel operations work without corruption, deadlocks or unbounded memory growth.

## Phase 04 — Android filesystem backend

- [x] Evaluate SAF, MediaStore and all-files access, including distribution restrictions.
- [x] Select initial backend and user-authorized roots; document unsupported locations.
- [x] Determine seekability, random-write and metadata capabilities.
- [x] Implement storage abstraction, secure path resolution, metadata and enumeration.
- [x] Implement session-scoped object IDs and handle management.
- [x] Prevent traversal and unauthorized access; handle permission revocation.
- [x] Define host authorization before exposing storage; clean up handles on disconnect.
- [x] Preserve headless production service and provide necessary authorization/revocation UI.

See the [Android storage decision and device smoke test](docs/android-storage.md). The SAF smoke test passed on the Android 12 emulator and the Motorola moto g84 5G.

**Acceptance:** Authorized storage is exposed through a secure, transport-independent backend.

## Phase 05 — Read-only native filesystem

- [x] Implement LOOKUP, GETATTR, OPENDIR, READDIR, batched READDIRPLUS or equivalent, RELEASEDIR and STATFS.
- [x] Implement OPEN, offset-based READ and RELEASE.
- [x] Define directory pagination and continuation tokens; test thousands of entries.
- [x] Evaluate Rust FUSE libraries; implement read-only adapter, inode lifecycle and errno mapping.
- [x] Implement manual mount/unmount and concurrent FUSE requests.
- [x] Test Dolphin, Nautilus, terminal browsing, document opening, thumbnails and video seeking.

**Acceptance:** Linux can mount and browse Android storage and read byte ranges without copying entire files first.

**Release target:** First usable read-only prototype.

Phase 05 uses fuser 0.17 for its Linux FUSE bindings, concurrent callbacks,
and support for Rust 1.85 without a build-time libfuse dependency. Polyfuse
offers lower-level asynchronous request handling, which would require more
adapter code for this synchronous USB transport. Inodes use the Android
session's bounded object IDs and expire with the mount.
[fuser documentation](https://docs.rs/fuser/0.17.0)

Mount smoke tests passed on the Android 12 emulator over USB/IP and the Moto
g84 5G over physical AOA. Each run checked 3,100 directory entries, concurrent
offset reads, read-only enforcement, and manual unmount. Nautilus browsed the
emulator mount and Dolphin browsed the phone mount. Poppler opened the PDF,
and FFmpeg tools generated thumbnails and sought the video forward and
backward on both mounts. The final host build passed four concurrent readers,
memory-mapped reads, and revocation of read access on an already-open file on
both the emulator and the physical device.

## Phase 06 — Read-write filesystem

- [x] Implement CREATE, offset-based WRITE, TRUNCATE, FLUSH, supported FSYNC and size-only SETATTR.
- [x] Support partial I/O, files larger than 4 GiB and multiple open handles.
- [x] Implement MKDIR, RMDIR, UNLINK and RENAME. The private workspace supports nonrecursive directory removal and directory moves.
- [x] Define overwrite, atomicity, write acknowledgement and durability semantics.
- [x] Handle insufficient storage, conflicts, interrupted writes and unsupported operations.
- [x] Avoid blindly retrying non-idempotent operations.
- [x] Enable writable FUSE and test copying both ways, editing, deletion and atomic-save workflows.

**Acceptance:** Ordinary file management works safely within backend capabilities.

The SAF writable mount smoke test passed on the Android 12 emulator over
USB/IP and the Moto g84 5G over physical AOA. Each run used a dedicated test
folder and checked copying, writes beyond 4 GiB, simultaneous handles, fsync,
truncation, append, conflict handling and deletion. An attempted replacement
on SAF failed with the original intact. Simulator disconnect testing preserved
confirmed data and returned an I/O error to the writer. Revoking the phone's
folder grant denied further sync on an open handle. A backend unit test
injected a short write and a disk-full error without filling either device.

The private workspace smoke test passed on the emulator first, then on the
Moto g84 5G over physical AOA. It checked the read/write workflow plus atomic
replacement with the original file held open, directory fsync, a directory
rename with an open descendant, cross-directory moves and empty-directory
removal. Removing a nonempty directory failed. A physical USB check also
verified rename-without-replacement for an occupied and a vacant destination.

Atomic replacement, directory removal and directory moves use PlugFS's
private workspace. Picker-selected folders retain the SAF behavior because
the external-storage provider chooses a unique destination on rename and
recursively deletes directories. [AOSP FileSystemProvider](https://android.googlesource.com/platform/frameworks/base/+/master/core/java/com/android/internal/content/FileSystemProvider.java)

See the [write protocol](protocol/PROTOCOL.md#writable-storage-operations) and
[writable mount test](tests/README.md#writable-mount-smoke-test).

## Phase 07 — USB performance

- [x] Replace fixed 4 KiB application limit with bounded negotiated message sizes across host, Android and simulator.
- [x] Benchmark transfer sizes; reuse buffers and minimize copies, allocations and per-chunk logging.
- [x] Evaluate asynchronous libusb transfers and rusb limitations; pipeline transfers where supported.
- [x] Validate physical AOA read/write boundaries and optimize Android stream processing.
- [x] Measure USB link speed, sequential throughput, random-read and metadata latency, concurrent I/O, CPU and memory on the Moto g84 5G.
- [ ] Measure energy use during idle and sustained transfers.
- [ ] Repeat the measurements across additional phones and cables.

See the [Phase 07 hardware results and transfer design](docs/usb-performance.md). Phase 08 extends the MTP comparison and tests asynchronous USB queue depths on the Moto.

**Acceptance:** Performance settings are justified by real hardware measurements, not simulator throughput.

## Phase 08 — Performance engineering and MTP comparison

- [x] Measure verified raw AOA upload, download and full duplex, including sustained 1 GiB transfers in each direction.
- [x] Compare blocking I/O with libusb queue depths 1, 2, 4, 8 and 16. Four queued IN transfers reached the observed read plateau. Queued OUT transfers produced no repeatable throughput gain.
- [x] Measure framed v2 without storage, direct v2 against private and SAF storage, full FUSE, and fresh GIO MTP on the Moto g84 5G.
- [x] Implement and verify opt-in bounded read pipelining with `mount --pipeline-reads`.
- [x] Verify physical disconnect and recovery, emulator SAF revocation and interrupted-upload cleanup, and private-workspace filesystem semantics.
- [ ] Test a negotiated continuous transfer path with bounded buffering, cancellation, and in-order write acknowledgement. Validate throughput, partial I/O, fsync and disconnect behavior before enabling it by default.
- [ ] Profile Android scheduling, isolate the cause of Phase 07 run-to-run variation, and repeat large comparisons with controlled cache and durability conditions.

Five verified 64 MiB trials put private FUSE at **9.02 MiB/s write and 21.27 MiB/s read** with read pipelining, versus **30.87 MiB/s write and 34.11 MiB/s read** for GIO MTP in Downloads. The 1 GiB raw AOA trials reached **10.84 MiB/s write and 42.83 MiB/s read**. These measurements establish read headroom and an observed queue-depth plateau on this phone. A hard AOA throughput limit remains unverified. See the [Phase 08 report and reproduction commands](docs/phase-08-performance-engineering.md).

**Acceptance:** Establish layer-by-layer bottlenecks, then reach 15 MiB/s mounted write and 20 MiB/s mounted read. Use fresh MTP measurements for the parity and 10%-above-MTP targets. Phase 08 met the read threshold. Phase 08.1 met both mounted thresholds on the Moto g84. MTP parity and the 10% stretch target remain open.

## Phase 08.1 — USB performance optimization

- [x] Negotiate v2 frames large enough for a 128 KiB write while preserving compatibility with smaller frame limits.
- [x] Profile SAF provider calls and reuse authorized file descriptors for positioned reads. Recheck connection approval and the persisted grant before and after I/O.
- [x] Compare AOA and a developer-only ADB bridge using the same v2 filesystem core. Keep AOA as the default.
- [ ] Benchmark USB networking (NCM) on an isolated link using the same workload.
- [ ] Verify sustained MTP parity in both directions across phones, with controlled cache and durability conditions.

Five verified 64 MiB trials in the same Moto g84 folder gave these median rates with 128 KiB application calls on PlugFS. FUSE fsync was timed separately.

| Path | Write MiB/s | Read MiB/s |
|---|---:|---:|
| PlugFS over AOA | 15.26 | 20.15 |
| PlugFS over ADB | 14.55 | 14.89 |
| Native MTP via GIO | 30.27 | 34.80 |

With 1 MiB calls and read pipelining, AOA reached 26.32 MiB/s read across three trials. See the [Phase 08.1 report](docs/phase-08.1-performance.md) and [trial logs](tests/results/phase-08.1/).

**Acceptance remains open.** Match or exceed native MTP reads and writes on the same phone, cable and folder without requiring root or USB debugging. Preserve data integrity, cancellation and disconnect recovery.

## Phase 09 — Caching and consistency

- [x] Integrate Linux page cache, metadata and directory caches, and read-ahead.
- [x] Define cache limits, expiration and consistency guarantees.
- [x] Investigate Android change notifications; implement reliable invalidation with expiration fallback.
- [x] Handle external changes and prevent stale writes from overwriting newer data.
- [x] Invalidate session state on reconnect; defer write-back until durability is established.

[Cache policy and verification](docs/cache-consistency.md). Shared SAF folders
are read-only. The private workspace provides exclusive write access.

**Acceptance:** Responsive browsing without silent consistency failures.

## Phase 10 — Plug-and-play

- [x] Activate a per-attachment user service from udev for automatic AOA negotiation, mount and unmount.
- [x] Improve udev permissions; normal operation must not require root.
- [x] Implement reconnect policies and multi-device support.
- [x] Handle Android attach/detach, service restrictions and permission denial/revocation.
- [x] Improve connection and concurrent progress notifications; preserve disconnect action.
- [x] Define mount naming/location and evaluate desktop/GVfs integration.

See the [plug-and-play setup and reconnect policy](docs/plug-and-play.md).
A udev add event starts one user service per selected USB attachment.
The service mounts read-only after Android approval and exits after
unmounting. Verified udev activation, mount, disconnect cleanup, and
process exit on the Android 12 USB/IP emulator and the physical Moto
g84 5G. Prior Phase 10 smoke tests also covered simultaneous mounts,
file reads and progress counters on both targets, plus storage
revocation on the emulator. Android’s system USB permission-denial
dialog was outside these smoke tests.

**Acceptance:** Connecting an authorized phone makes storage available automatically.

## Phase 11 — Production hardening

- [ ] Audit host authorization, authentication/encryption requirements, storage boundaries and protocol validation.
- [ ] Audit resource limits, dependencies and licenses; verify debug TCP is excluded from release.
- [ ] Fuzz protocol; stress concurrency, large files/directories, interrupted writes, revocation, reconnect and cache consistency.
- [ ] Extend simulator integration coverage and physical-device compatibility testing.
- [ ] Implement structured session logs, latency and throughput metrics and actionable errors without sensitive file contents.
- [ ] Document unsupported filesystem semantics.

**Acceptance:** Malformed requests, storage failures and disconnects are handled safely.

## Phase 12 — Release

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
| Existing versus custom protocol | 01 — decided below |
| Wire format and message limits | 02 |
| Concurrency model | 03 |
| Android storage and authorization model | 04 |
| FUSE library | 05 — fuser |
| Write durability | 06 — descriptor fsync for file data and metadata |
| Optimal USB transfer sizes | 07 |
| Continuous transfer protocol and sustained MTP parity | 08, 08.1 |
| Cache consistency | 09 |
| Automatic mount policy | 10 |

## Phase 01 decision: remote filesystem protocol

**Decision (2026-12-17): use a PlugFS-specific, versioned binary request/response protocol over AOA for the planned FUSE filesystem.** Keep its operation model narrow and capability-driven: path lookup and attributes, directory enumeration, open/read/release, then only the mutations the selected Android backend can actually provide. Use request IDs, bounded messages, explicit structured errors, 64-bit offsets/sizes, and session-scoped handles when specifying v2 in Phase 02. This is an architectural choice, not a v2 wire specification.

| Candidate | FUSE fit and operations | Concurrency, metadata and errors | Interoperability and cost |
|---|---|---|---|
| 9P2000.L | Strongest direct fit: its Linux-oriented operation set includes walk, open/create, offset-based read/write, getattr/setattr, readdir, rename, unlink, flush and statfs. | Tagged requests and flush support a natural basis for concurrent RPC; qids/fids model object identity and open handles. Linux errno-style errors and attributes map well, though Android cannot truthfully supply Unix ownership, mode, links or timestamps in every backend. | Existing Linux v9fs client and mature protocol implementations are useful. It still needs an AOA transport adapter and an Android server implementation; 9P's Linux semantics can encourage claiming behavior a SAF/MediaStore provider cannot guarantee. Protocol is little-endian and message size must be negotiated within PlugFS transport bounds. |
| SFTP (SSH File Transfer Protocol) | Useful file management and transfers: open/read/write/close, directory listing, attributes, rename/remove/mkdir and extensions. It is not a FUSE contract; extensions and server/client version differences complicate mapping of inode identity, directory cookies, POSIX semantics and less common operations. | Request IDs allow multiple outstanding operations. Handles and offsets exist; attributes/errors are defined, but extensions and version-specific behavior need negotiation. | Established tools and libraries help for ordinary SSH deployments. SFTP can run over a reliable stream without SSH, but doing so loses standard SSH interoperability and security; embedding SSH adds handshake and key management without yielding direct FUSE compatibility. An Android server must also be implemented or ported. |
| Custom binary RPC | Can be shaped around the exact subset FUSE needs and Android provider capabilities, including explicit unsupported operations and capability negotiation. | Request IDs, cancellation, typed errors, opaque session handles, offsets and bounded concurrency can be designed directly. This shifts responsibility for semantics, compatibility, validation and tooling to PlugFS. | No off-the-shelf mount interoperability; both endpoints and test vectors are ours to maintain. Lowest semantic impedance with AOA framing and Android backend, but requires disciplined versioning, fuzzing and documentation. |

### Why this choice

PlugFS controls both endpoints and uses an already negotiated AOA bulk stream; it does not need to interoperate with generic network file servers. Its Linux side ultimately needs FUSE semantics, but the Android side is not a POSIX filesystem: the current implementation uses MediaStore only to create a pending Downloads item and publish it after upload. Android's Storage Access Framework grants user-selected document/tree access through `content://` providers, whose hierarchy and capabilities belong to each provider; a descriptor can be seekable or pipe-like and provider metadata is not a promise of POSIX inode, mode, ownership, atomic rename, locking or durability semantics. A protocol that advertises every 9P or SFTP operation would therefore misrepresent backend behavior. A custom protocol can explicitly negotiate the subset available and return unsupported or provider errors without inventing filesystem guarantees.

9P2000.L remains the strongest alternative if later implementation evidence shows that broad standard Linux client interoperability outweighs protocol/backend impedance. SFTP is better suited to portable file transfer and administration than to the primary FUSE RPC contract. The custom choice carries the largest long-term compatibility and security burden; keep it small, versioned, bounded, and tested against Linux FUSE operations. Do not copy 9P/SFTP wire formats piecemeal or add custom cryptography. AOA permission/physical access is not equivalent to end-to-end cryptographic authentication; host authorization is required in Phase 04, and authentication and encryption requirements are audited in Phase 11.

### Scope boundary

This decision applies only to the future filesystem protocol. It does not change current v1: AOA negotiation, four-byte big-endian length framing with a 4096-byte payload cap, `PING` echo, and the narrow `PUT1` basename upload to `Downloads/PlugFS` via MediaStore remain as specified in [protocol/PROTOCOL.md](protocol/PROTOCOL.md). No filesystem, FUSE mount, SFTP/SSH stack, or 9P server is implemented by this decision. Phase 02 still owns the actual v2 wire contract; Phase 04 owns Android storage capability selection, and Phase 05/06 own FUSE operation mapping and read/write behavior.

### Sources

- Linux kernel [9P filesystem documentation](https://docs.kernel.org/filesystems/9p.html) and the [diod 9P2000.L protocol description](https://github.com/chaos/diod/blob/master/protocol.md) describe Linux 9P transport options, message negotiation and filesystem operations.
- OpenSSH's [SFTP specifications index](https://www.openssh.org/specs.html) lists SFTP protocol drafts and extensions; the IETF [SSH File Transfer Protocol Internet-Draft](https://datatracker.ietf.org/doc/html/draft-spaghetti-sshm-filexfer) is expired work in progress describing requests and the SSH subsystem relationship. SSH channel flow control is specified in [RFC 4254](https://www.rfc-editor.org/rfc/rfc4254).
- Android's [Storage Access Framework guide](https://developer.android.com/training/data-storage/shared/documents-files) documents user-selected documents/providers and access grants; the [DocumentsProvider guide](https://developer.android.com/guide/topics/providers/document-provider) defines provider-mediated hierarchy and operations; [shared media storage guidance](https://developer.android.com/training/data-storage/shared/media) documents MediaStore access behavior.

## Repository references

- [README](README.md)
- [Protocol specification](protocol/PROTOCOL.md)
- [Linux implementation](linux/)
- [Android implementation](android/)
- [Simulator guide](docs/usb-simulator.md)
- [Simulator implementation](linux/src/bin/simulator.rs)
- [Integration tests](tests/simulator-e2e.sh)
- [udev rules](packaging/udev/70-plugfs.rules)
- [Development commands](justfile)

## Definition of success

Accessing Android storage feels like connecting an external drive, within Android's security and filesystem limitations. Prioritize performance, reliability, security and native filesystem behavior over graphical interfaces or additional platforms.

## Review limitations

The [Phase 00 physical USB baseline](tests/results/usb-benchmark-moto-g84.txt) and the [Phase 08 performance report](docs/phase-08-performance-engineering.md) record the tested hardware, procedures and results. The Phase 08 measurements cover one phone and USB setup. Broader hardware validation remains open.
