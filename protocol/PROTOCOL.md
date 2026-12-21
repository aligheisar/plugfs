# PlugFS protocol specification (draft v2)

**Status:** v2 control codecs and a preliminary HELLO/GOODBYE session are implemented. The existing v1 echo and upload remain available. V2 HELLO and GOODBYE have been exercised through the USB simulator and a physical Motorola phone. Filesystem operation bodies remain for later phases; v2 does not yet expose a filesystem.

## Transport and framing

Both protocol versions use a four-byte unsigned big-endian payload length. V1 keeps its 4096-byte maximum. V2 can negotiate a larger maximum with HELLO. AOA `GET_PROTOCOL` reports the accessory transport version and does not negotiate the application protocol.

### Version selection and migration policy

`plugfs mount` and `plugfs v2-check` set the accessory version string to `2` on a device outside accessory mode. Use these commands with a v2-capable Android app. An already configured accessory is rejected because the host cannot establish its selected version. V1 commands select version `1`. A v2 connection sends HELLO first and closes on handshake failure. A v1 operation requires a separately selected v1 connection.

## V2 binary message envelope

All multibyte integers are unsigned unless a field explicitly says otherwise. Integers use network byte order (big-endian). No padding or alignment is inserted. A frame payload contains exactly one message.

| Offset | Size | Field | Definition |
|---:|---:|---|---|
| 0 | 4 | Magic | ASCII bytes `PFS2` (`50 46 53 32` hex) |
| 4 | 1 | Major | `2` |
| 5 | 1 | Minor | `0` for this draft |
| 6 | 1 | Kind | `0` request, `1` response, `2` event (events reserved; semantics pending) |
| 7 | 1 | Opcode | Operation code from the table below |
| 8 | 8 | Request ID | Correlation ID; zero is reserved for unsolicited events; requests use nonzero IDs |
| 16 | 4 | Body length | Number of bytes following this 20-byte header |
| 20 | variable | Body | Opcode-specific bytes; response errors use the common error body |

The enclosing transport frame length must equal `20 + body_length`. Receivers reject bad magic, unsupported major versions, unknown kinds, truncated headers/bodies, and inconsistent lengths. Version and length rules are specified below. Opcode-specific reserved values must be sent as zero and rejected if nonzero unless that operation defines them.

## Opcode registry

Values are stable within major version 2. Unassigned values are reserved. These are registry assignments, not a claim that operations have been fully specified or implemented.

| Opcode | Name | Direction | Status |
|---:|---|---|---|
| `0x01` | HELLO | request/response | Session negotiation |
| `0x02` | GOODBYE | request/response | Graceful session closure |
| `0x03` | ERROR | response | Common structured error body |
| `0x04` | CANCEL | request/response | Best-effort cancellation |
| `0x10` | LOOKUP | request/response | Read-only storage |
| `0x11` | GETATTR | request/response | Read-only storage |
| `0x12` | OPENDIR | request/response | Read-only storage |
| `0x13` | READDIR | request/response | Read-only storage |
| `0x14` | RELEASEDIR | request/response | Read-only storage |
| `0x20` | OPEN | request/response | Read-only storage |
| `0x21` | READ | request/response | Read-only storage |
| `0x22` | RELEASE | request/response | Read-only storage |
| `0x23` | OPEN_WRITE | request/response | Writable storage |
| `0x30` | CREATE | request/response | Writable storage |
| `0x31` | WRITE | request/response | Writable storage |
| `0x32` | TRUNCATE | request/response | Writable storage |
| `0x33` | FLUSH | request/response | Writable storage |
| `0x34` | FSYNC | request/response | Writable storage |
| `0x35` | SETATTR | request/response | Writable storage |
| `0x36` | MKDIR | request/response | Writable storage |
| `0x37` | RMDIR | request/response | Writable storage |
| `0x38` | UNLINK | request/response | Writable storage |
| `0x39` | RENAME | request/response | Writable storage |
| `0x3a` | STATFS | request/response | Read-only storage |
| `0x3b` | CHECK_WRITE | request/response | Writable storage |
| `0x3c` | RENAME_NOREPLACE | request/response | Writable storage |
| `0x3d` | FSYNCDIR | request/response | Writable storage |
| `0x3e` | CHECK_EXCLUSIVE_WORKSPACE | request/response | Optional read-only storage operation |
| `0x40` | COMPUTER_CHALLENGE | request/response | Optional physical-accessory computer authentication |
| `0x41` | COMPUTER_PROOF | request/response | Optional physical-accessory computer authentication |

The optional computer authentication operations run after HELLO, before
storage approval. COMPUTER_CHALLENGE carries a DER SubjectPublicKeyInfo
encoding of the host's P-256 public key. The success body is a fresh
32-byte nonce. A subsequent challenge replaces the outstanding nonce.
COMPUTER_PROOF carries a DER ECDSA signature with SHA-256 over the ASCII
string `PlugFS computer authentication v2`, a zero byte, and that nonce.
The phone consumes the challenge on the first proof attempt. A valid
proof returns an empty body and binds the public key fingerprint to this
connection. Only an explicitly trusted fingerprint allows unattended
storage approval. The exchange authenticates the computer's key as seen
by Android. Filesystem records travel over the existing USB transport.


CHECK_EXCLUSIVE_WORKSPACE has empty request and success bodies. Success confirms that the
connection is currently authorized for the private workspace. That workspace has a single
authorized storage session and no external writer. A read-only host may use this result to
enable kernel file and directory caching for the current mount. Older peers and shared
document trees return UNSUPPORTED_OPERATION. A revoked workspace returns ACCESS_DENIED.

Successful responses echo the request's opcode and request ID and carry that operation's success body. A failed operation has kind `response`, opcode `ERROR`, and the same request ID. A request using an unknown or unsupported opcode receives `ERROR/UNSUPPORTED_OPERATION` when the request ID can be safely read. Malformed envelopes or control messages close the session; an unknown operation in an established session receives `UNSUPPORTED_OPERATION` when a response can be sent safely.

## Primitive encodings

* `u8`, `u16`, `u32`, and `u64` are fixed-width unsigned integers in big-endian order.
* Strings are encoded as `u32 byte_length` followed by exactly that many UTF-8 bytes. Length counts bytes, not Unicode scalar values. Invalid UTF-8 is an error. NUL is not implicitly terminated; whether individual string fields permit NUL or impose normalization rules is operation-specific and remains to be defined.
* Byte arrays use `u32 byte_length` followed by that many bytes.
* No implicit terminators, padding, native integer widths, or host-endian fields are permitted.

## Structured errors

The `ERROR` body has this fixed prefix followed by an optional message:

| Offset | Size | Field | Definition |
|---:|---:|---|---|
| 0 | 4 | Code | Stable error code |
| 4 | 4 | Detail | Operation-specific detail; zero if unused |
| 8 | 4 | Message length | UTF-8 message byte count |
| 12 | variable | Message | Human-readable diagnostic; may be empty |

| Code | Name | Meaning |
|---:|---|---|
| `0x00000001` | INVALID_ARGUMENT | A field is invalid |
| `0x00000002` | NOT_FOUND | Named object does not exist |
| `0x00000003` | PERMISSION_DENIED | Access is not authorized |
| `0x00000004` | NOT_DIRECTORY | Object is not a directory |
| `0x00000005` | IS_DIRECTORY | Operation requires a regular file |
| `0x00000006` | ALREADY_EXISTS | Name already exists |
| `0x00000007` | UNSUPPORTED_OPERATION | Operation is unavailable |
| `0x00000008` | IO_ERROR | Backend I/O failed |
| `0x00000009` | STALE_HANDLE | Handle is invalid or no longer live |
| `0x0000000a` | NO_SPACE | Storage is full |
| `0x0000000b` | RESOURCE_EXHAUSTED | A resource limit was reached |
| `0x0000000c` | PROTOCOL_ERROR | Message violates the wire contract |
| `0x0000000d` | INTERNAL | Unclassified server failure |
| `0x0000000e` | CANCELLED | Request stopped before completing |
| `0x00000010` | BUSY | A conflicting handle is open |
| `0x00000011` | CROSS_DEVICE | Cross-directory rename is unavailable |
| `0x00000012` | FILE_TOO_LARGE | The backend cannot represent the resulting file size |
| `0x00000013` | DIRECTORY_NOT_EMPTY | The operation requires an empty directory |

Error code assignments are stable within v2. Message text is diagnostic and must not be used for program logic. Error mapping to platform or FUSE errors remains to be specified with operations.

## Handles and 64-bit quantities

File and directory handles are opaque `u64` values scoped to a single live session. Zero is invalid. The peer that creates a handle returns it; the other peer echoes it in subsequent operations. Handles are not paths or persistent identifiers. A released handle must remain invalid for the rest of the session, and all handles become invalid when the session ends. A duplicate release, an unknown handle, or a wrong handle type returns STALE_HANDLE. Allocation must respect the session limit below.

File sizes and offsets use 64-bit fields. Android supports values through
`2^63 - 1`.

## Read-only storage operations

Capability bit 0 (mask `0x00000001`) enables these operations when offered and
the negotiated maximum frame is at least 512 bytes. Other peers retain
control-only behavior. Storage operations require approval for the current
connection and a valid Android folder grant. Root object ID is 1. Object IDs
are stable within the session and invalidated on disconnect.

| Operation | Request | Successful response |
|---|---|---|
| LOOKUP | `u64 parent`, string basename | Metadata |
| GETATTR | `u64 object` | Metadata |
| OPENDIR | `u64 object` | `u64 directory_handle` |
| READDIR | `u64 directory_handle`, `u64 cookie` | `u64 next_cookie`, `u16 count`, then count metadata records |
| RELEASEDIR | `u64 directory_handle` | Empty |
| OPEN | `u64 object` | `u64 file_handle` |
| READ | `u64 file_handle`, `u64 offset`, `u32 length` | Raw bytes, with length given by the message body length |
| RELEASE | `u64 file_handle` | Empty |
| STATFS | Empty | Empty, indicating unknown capacity |

Metadata encodes `u64 object`, `u8 type` (1 file, 2 directory), `u64 size`,
`u64 modified_millis` since the Unix epoch, and a string name. All ones in size
or modification time indicates an unknown value. Basenames are UTF-8 of 1–255
bytes and exclude separators, NUL, and the special names `.` and `..`.

Each open directory has a bounded enumeration snapshot. Cookie zero starts at
the beginning. The continuation after each entry is its one-based index in the
snapshot. A nonzero next cookie equals the supplied cookie plus the number
returned. A zero next cookie means the current page reaches EOF, even if it
contains entries. Pages fit the negotiated frame, and enumeration includes
attributes for each entry. Reopen to observe a new snapshot.

READ lengths range from 1 to the negotiated frame size minus the 20-byte
header. The response may be shorter at EOF and empty at or past EOF. Reads
never advance a shared cursor visible to the client. Providers without
seekable file descriptors return UNSUPPORTED_OPERATION on OPEN. Handle
allocation and release cannot be cancelled once their worker starts.

READ and WRITE operate on the descriptor authorized at open. An external
rename or unlink can leave the original object accessible by that handle.
Opening a replacement requires a fresh provider lookup. The connection and
persisted read grant are checked before and after each operation, and writes
also require the write grant. Ending access invalidates the session.

## Writable storage operations

Capability bit 1 (mask `0x00000002`) requires bit 0 and a negotiated maximum
frame of at least 554 bytes. It indicates protocol support. Android additionally
requires approval for the private PlugFS workspace. Picker-selected SAF trees
are read-only even when a historical write grant still exists. The host can
poll CHECK_WRITE to wait for workspace approval.

| Operation | Request | Successful response |
|---|---|---|
| OPEN_WRITE | `u64 object`, `u8 flags` | `u64 file_handle` |
| CREATE | `u64 parent`, string basename, `u8 flags` | `u64 file_handle`, metadata |
| WRITE | `u64 file_handle`, `u64 offset`, `u32 length`, data | `u32 bytes_written` |
| TRUNCATE | `u64 object`, `u64 size` | Metadata |
| FLUSH | `u64 file_handle` | Empty |
| FSYNC | `u64 file_handle` | Empty |
| SETATTR | `u64 object`, `u64 size`, `u64 file_handle_or_zero` | Metadata |
| MKDIR | `u64 parent`, string basename | Metadata |
| RMDIR | `u64 parent`, string basename | Empty |
| UNLINK | `u64 parent`, string basename | Empty |
| RENAME | `u64 source_parent`, string source, `u64 destination_parent`, string destination | Empty |
| CHECK_WRITE | Empty | Empty |
| RENAME_NOREPLACE | Same as RENAME | Empty |
| FSYNCDIR | `u64 directory_handle` | Empty |

OPEN_WRITE returns a seekable read/write handle. Flag bit 0 enables append
(choose EOF at each WRITE), and bit 1 requests truncation during open. CREATE
creates a new empty regular file and accepts only bit 0. Unknown flag bits
are invalid. WRITE length is 1 through the negotiated frame size minus 40.
A short WRITE acknowledges only the reported prefix, and offsets and sizes
are bounded by the signed 64-bit descriptor range. SETATTR supports size
changes only. A nonzero handle must belong to the supplied object and be
writable. READ and RELEASE use the same bodies for either kind of handle.

Android serializes mutations within a session. MKDIR and CREATE fail on a
name collision. Both backends implement UNLINK for regular files and
RENAME_NOREPLACE fails with ALREADY_EXISTS when the destination exists.
RENAME of a path to itself succeeds if the source exists.

- The private PlugFS workspace uses native nonrecursive deletion and
  same-filesystem rename, including cross-directory moves and atomic
  replacement. Existing file descriptors remain attached to their original
  data after unlink or replacement. Directory removal requires an empty
  directory. Removing or replacing an open directory returns BUSY.
A WRITE reply confirms descriptor acceptance, which can include buffered
data. FLUSH checks the handle and current access. FSYNC on a writable handle
calls descriptor fsync for file data and metadata. To persist a workspace
rename, sync the new file before rename and sync affected parent directories
afterward using FSYNCDIR.
Direct I/O sends writes through to Android before
acknowledging them to the Linux application. When a Linux write spans frames,
it can return the length of the confirmed prefix. There is no rollback for
completed writes or for provider mutations following loss of connectivity.
A missing reply leaves the current operation's result unknown. Hosts must
reconcile by inspecting the folder after reconnecting and must never replay
the operation automatically. Once dispatched, mutating requests cannot be
cancelled.

## Session negotiation and limits

The Linux host is the sole request initiator and Android is the responder. Each transport connection carries at most one session. Before negotiation both peers accept only frames of 20–4096 bytes (the frame length excludes its four-byte prefix). The host sends HELLO as the first and only outstanding request; the responder sends exactly one HELLO response or closes the connection. No filesystem request is allowed until a successful HELLO. A handshake timeout or disconnect closes the connection; implementations use a finite local timeout.

HELLO request and success response have the same fixed 16-byte body, with no trailing bytes:

| Offset | Size | Field |
|---:|---:|---|
| 0 | 1 | Minimum supported minor version |
| 1 | 1 | Maximum supported minor version |
| 2 | 2 | Reserved, zero |
| 4 | 4 | Maximum accepted frame payload in bytes |
| 8 | 4 | Maximum outstanding ordinary requests |
| 12 | 4 | Capability bits |

The request advertises host limits and supported minor range; the response selects one version by setting both minor fields to the selected value, and supplies the effective limits and capability intersection. The server selects the highest common minor version; in this draft both ranges are `0..0`. HELLO headers use major 2 and minor 0; after HELLO all headers use the selected minor. Unknown capability bits in a request are ignored and cleared in the response; a response must not set an unoffered bit. Storage capabilities are defined above.

Current builds support up to 131112 payload bytes, enough for a 128 KiB WRITE
plus 40 bytes of headers. A logical frame can span multiple 16 KiB USB reads.
Phase 8 peers select at most 16379 bytes.

Both advertised limits must be nonzero. The effective frame payload maximum is the minimum of the host advertisement and the responder’s local maximum; it must be at least 64 bytes. The effective outstanding ordinary request limit is the minimum of both advertisements and 64; it must be at least one. The response carries these effective values. A host offering more than 4096 bytes remains compatible with responders that select 4096. These limits apply in both directions after HELLO and include the 20-byte message header but exclude the four-byte transport prefix. Check lengths before allocation, including integer overflow; a frame exceeding the applicable limit terminates the connection. The sender must not exceed the outstanding limit; CANCEL has one separate reserved slot, permitting at most one outstanding CANCEL even when ordinary slots are full. HELLO and GOODBYE are not ordinary requests. A receiver must bound queued data and execution to these limits, reject further ordinary requests with `RESOURCE_EXHAUSTED` when it can safely respond, and close if it cannot safely do so. At most 32 file and directory handles combined may be live per session; attempts to exceed this return `RESOURCE_EXHAUSTED`. The Android backend also caps live object IDs at 8192 per session, including root, and never reuses IDs. Error messages are limited to 256 UTF-8 bytes and must also fit the effective frame limit.

Request IDs are nonzero and strictly increasing in request transmission order for the entire connection, including control requests; never reuse an ID even after completion. The host closes before exhausting IDs. Exactly one terminal response is sent per accepted request unless the transport fails. Responses may arrive out of order. An unknown response ID or duplicate response is a protocol failure and closes the session.

A successful HELLO starts the session. To close gracefully, the host stops issuing requests, waits for all outstanding requests and cancellation responses, then sends GOODBYE with an empty body. The responder releases session resources, returns an empty GOODBYE response, and both sides close the transport. Unexpected disconnect, timeout, malformed control message, or protocol failure closes the transport, fails pending requests locally and releases all session handles. Reconnection starts a fresh handshake; outcomes of requests interrupted by disconnect may be unknown and mutations must not be blindly retried.

### Version incompatibility

A HELLO with an unsupported major, no overlapping minor range, invalid range, invalid limits, or a malformed body does not establish a session. The receiver closes without a response; a future compatible implementation may first send `PROTOCOL_ERROR` if it can safely identify a valid v2 request and frame. An unsupported major is never parsed as a v2 body or answered with a v2 error. A peer receiving an invalid HELLO response closes. No automatic downgrade or v1 retry is permitted on the same connection.

## Cancellation

CANCEL is a request with an eight-byte body containing the `u64` request ID to cancel. It targets an outstanding ordinary request on the same session, never HELLO, GOODBYE, or another CANCEL. Its successful response body is one byte: `0` means cancellation was accepted, `1` means the target was already complete or unknown, and `2` means cancellation was not possible. Other values are invalid. CANCEL has its own unique request ID and terminal response. The responder serializes the decision against the target's completion; its response and the target's terminal response can arrive in either order.

An accepted cancellation means the target will terminate with `ERROR/CANCELLED` and no further effects will be initiated by that request. It does not roll back effects already performed, and is not proof that a mutation had no effect. If completion won the race, the target retains its normal terminal response. The caller must continue to consume the target response even after CANCEL succeeds. If the connection fails first, the target outcome is unknown. A timeout is a local policy, not proof of cancellation; the caller may send CANCEL or close the connection.

## V1 proof-of-concept protocol (currently implemented)

The following describes the existing v1 behavior and is not changed by this draft.

### AOA identity

The host initiates Android Open Accessory negotiation using control requests `GET_PROTOCOL` (vendor request 51), then `SEND_STRING` (52) for string indexes 0 through 5, and `START` (53). PlugFS identifies as:

| Index | Value |
|---|---|
| 0 manufacturer | PlugFS |
| 1 model | PlugFS Host |
| 2 description | PlugFS USB filesystem link |
| 3 version | 1 |
| 4 URI | https://plugfs.dev |
| 5 serial | plugfs-1 |

The AOA protocol version must be at least 1. After START, the device disconnects and re-enumerates in accessory mode (Google VID `0x18d1`; accessory PID commonly `0x2d00`, accessory+ADB `0x2d01`). Hosts should wait for re-enumeration rather than assuming the original handle remains valid. Android's accessory filter advertises matching manufacturer/model strings.

### Framing and echo

Accessory bulk streams carry records as a 4-byte unsigned big-endian payload length followed by exactly that many bytes. Maximum payload is 4096 bytes; zero length and larger frames are invalid. Data frames are binary unless a command explicitly defines UTF-8 text. A client sends `PING` in a single frame; the peer returns the same framed payload.

### Downloads upload

The host starts one file upload with a single metadata frame:

| Offset | Size | Value |
|---|---:|---|
| 0 | 4 | ASCII `PUT1` |
| 4 | 8 | File size, unsigned big-endian |
| 12 | 2 | Filename byte length, unsigned big-endian |
| 14 | variable | UTF-8 basename (1–255 bytes) |

The phone replies with UTF-8 `READY` or `ERR\t<message>`. After `READY`, the host sends file bytes in one or more binary frames, each at most 4096 bytes, then sends UTF-8 `DONE`. The phone writes only a plain filename into `Downloads/PlugFS` through Android MediaStore and replies `OK\t<size>` after publishing the complete file. An error reply starts with `ERR\t`. A disconnect or invalid transfer removes any pending partial file. This command is a narrow file-copy smoke test, not a general filesystem API.

### Versioning

The AOA identity version string and initial PlugFS protocol version are `1`. Future incompatible framing changes must increment the protocol major version and update both implementations. AOA transport version and PlugFS framing version are separate concepts; do not infer framing compatibility from AOA's GET_PROTOCOL value.

## Implementation notes

The decision on v1 retirement remains open. Shared vectors and malformed-message tests cover the defined v2 envelope and control messages. The responder processes up to four ordinary requests concurrently and serializes frames through a bounded writer queue. With a negotiated window of at least two, READ and WRITE together can occupy at most the window minus one, leaving a slot for metadata. A one-slot peer remains supported.

## Debug AOA throughput benchmark

`plugfs raw-bench` selects AOA accessory version string `bench` at
enumeration. The Android debug build accepts this version through the
normal accessory permission and foreground service flow. The release
build rejects it. The benchmark opens no storage session and shares no
filesystem data. V1 and v2 wire messages are unchanged.

Each trial starts with one short OUT transfer. Its 16 bytes are ASCII
`PFB1`, upload MiB (u32 big-endian), download MiB (u32 big-endian), and
Android write chunk size (u32 big-endian). Each direction permits 0 to
1024 MiB and the chunk size is 1 to 16,384 bytes. The device replies with
a short `PFB1` IN transfer, then each nonempty direction streams its
specified byte count independently. The host can vary its USB submit
size independently of the Android write chunk.

The integrity pattern repeats every 16 KiB except for its first four
bytes, which hold the zero-based block index (u32 little-endian). In each
block, byte offset `i` after that index has value
`(13*i + 31*(i >> 8) + salt) & 255`. Salt is 0 for upload and 73 for
download. Receivers verify the complete stream across transfer
boundaries. After reading all requested download bytes and writing all
upload bytes, the host sends a one-byte OUT token with value 1. The
device replies only after verifying the upload and finishing its writes.
The result is `PFB1` followed by reader and writer thread CPU time in
nanoseconds, both u64 big-endian. A command with all three fields zero
gets a final `PFB1` and closes the session without a data phase. The
host skips zero-length IN completions while waiting for nonempty data.
Malformed control, corruption, disconnect or a timed-out bulk request
ends the failed run. Re-enumerate to start a new benchmark session.

The asynchronous option queues bounded, reusable libusb transfers on one
endpoint. Upload uses exactly 16 KiB per queued transfer; download verifies
any fragment size. The result exchange starts after every OUT transfer
has completed or after the host cancels and drains remaining IN requests.
Full duplex uses independent blocking calls.

A second debug accessory version string, `bench-v2`, uses the ordinary
v2 frame codec, HELLO, admission queue, reply writer and GOODBYE. It offers
no storage capabilities. In this accessory mode only, opcode `0x60`
echoes the exact request body with the matching request ID and opcode.
`plugfs framed-bench` varies the HELLO frame and window offers and validates
every echo. Its reported throughput is payload MiB/s **per direction**,
including the application request/reply dependency. The release build
rejects this accessory identity.
