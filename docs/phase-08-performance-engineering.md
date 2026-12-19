# Phase 8 performance engineering

Phase 8 measures stock Moto g84 5G firmware on the same host, cable and
port as the fresh MTP baseline. The phone enumerated at USB High Speed
with 512-byte bulk packets. Android reported build
`V1TCS35H.88-16-9` and kernel `5.4.302-moto-gdf665d57288e`.
The host was an Intel Core i5-12400 running Linux `6.18.68-2-lts`.
ADB was used to install the debug APK, switch the phone's USB mode
between experiments and read diagnostics. The benchmark data moved over
AOA or MTP. The emulator was used for regression coverage.

## How to reproduce

```sh
just build
(cd linux && cargo build --release)
linux/target/release/plugfs devices
tests/raw-aoa-performance.sh BUS-PORTS | tee raw.log
```

Install the APK from `android/app/build/outputs/apk/debug/app-debug.apk` and
start each CLI session with the phone outside accessory mode. Use its
actual USB port selector. Approve PlugFS as the accessory handler on the
phone. The raw script tests three directions, Android write / host submit
sizes, host IN and OUT queue depths and control latency. Add `--sustained` for the
256 MiB and 1 GiB profiles. A direct `raw-bench --repeats 1 --profile
1024:0:16384:0 --profile 0:1024:16384:4` is useful as a sustained integrity
check. Per-trial JSON records the handshake RTT, byte-verified rate, Linux
process CPU and peak RSS, and Android reader/writer CPU. The first
handshake can include accessory service startup. Upload time includes
the completion token and Android's integrity acknowledgment. In duplex
mode report the download while it is active and the upload over the
completed trial.

```sh
linux/target/release/plugfs storage-bench --device BUS-PORTS --mib 64
linux/target/release/plugfs mount --device BUS-PORTS --write MOUNT
for rep in 1 2 3 4 5; do python3 -u tests/usb-performance.py MOUNT --mib 64; done
linux/target/release/plugfs unmount MOUNT
```

Use a dedicated empty SAF folder or approve the private workspace. Repeat
with each backend. Storage-bench uses the same v2 request batching,
chunk sizes, storage implementation and fsync operation as the mount
while calling the file operations directly from Linux. It writes and
verifies 128 KiB blocks and removes its unique file after each trial.
After an unexpected unplug, check the selected folder for a leftover
`plugfs-perf-*.bin`. Run the mounted benchmark for sequential fsync,
random I/O, metadata latency and four concurrent readers.

For the framed memory layer, use `plugfs framed-bench --device BUS-PORTS
--mib 16 --window 1` and repeat in a fresh accessory session with
`--window 4`. `--max-frame` sets the v2 payload offer. This mode reports
payload throughput per direction over the entire verified round-trip
workload, with the same byte count in both directions.

To test bounded read pipelining, add `--pipeline-reads` to the mount
command and repeat under the same backend. The mount still uses direct
I/O. It sends at most three positioned subrequests per large read and
consumes their replies in offset order. A short reply discards speculative
replies beyond it and resumes at the first unread byte if needed.
`tests/usb-performance.py --mixed --mib 4 MOUNT` runs independent read
and write calls alongside stat latency measurements. `--small-files`
works in both the FUSE and MTP scripts.

For MTP select File Transfer on the same phone, mount its MTP URI with
GIO and pass the URI of an existing directory to the separate runner.
The runner creates a unique file per trial, immediately downloads it,
checks SHA-256, and removes it. GIO command CPU excludes its GVfs backend.

```sh
gio mount 'mtp://PHONE/'
python3 tests/mtp-performance.py 'mtp://PHONE/Internal%20shared%20storage/Download' --mib 64
```

Unprivileged transfers do not require profiling tools. For host-request
timing, an optional privileged usbmon observation can filter by bus,
address and the accessory endpoint before passing the six metadata fields
to `tests/usbmon-idle.py`. The output is host outstanding-request time.
It cannot distinguish on-wire traffic, USB NAK intervals, or gadget wait
time. Report instrumentation overhead and exclude control transitions
when estimating steady-state coverage. Measure on-wire idle time with a
USB analyzer.

## Implementation and reference behavior

- AOA uses a discovery/control exchange followed by two bulk endpoints.
  Android supplies the accessory app with a permission-scoped descriptor.
  The public Android API describes whole-transfer reads and discards data
  from an undersized read. The benchmark keeps a 16 KiB receive buffer on
  every read. AOSP's referenced gadget clamps individual reads to 16 KiB,
  has four transmit requests, and uses one receive request in the read
  path. Those are source-reference observations. This experiment did not
  establish that the Motorola kernel has the same implementation.
  [AOA](https://source.android.com/docs/core/interaction/accessories/protocol),
  [UsbManager](https://developer.android.com/reference/android/hardware/usb/UsbManager#openAccessory(android.hardware.usb.UsbAccessory)),
  [AOSP accessory gadget](https://android.googlesource.com/kernel/common/+/refs/heads/android15-6.6/drivers/usb/gadget/function/android_f_accessory.c)
- Android 15's reference MTP backend uses FunctionFS and can batch up to
  128 16 KiB AIO buffers. The send and receive file paths overlap the
  endpoint with file I/O. MTP's privileges and access to FunctionFS are
  different from an accessory app's. JNI can change user-space costs for
  copies or descriptor I/O while normal app permissions and gadget
  request handling continue to apply.
  [AOSP MTP source](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/android15-release/media/mtp/MtpFfsHandle.cpp),
  [Android JNI guidance](https://developer.android.com/ndk/guides/jni-tips)
- rusb exposes synchronous bulk operations. The experimental libusb
  queue retains separate buffers until callbacks run, processes transfers
  in submission order, and cancels and drains outstanding transfers
  before returning. It is confined to one direction at a time in the raw benchmark.
  AASDK uses libusb and OpenAuto uses AASDK for Android Auto transport.
  Their transport choices provide examples, with no speed guarantee for
  a third-party app on the Motorola device.
  [rusb](https://docs.rs/rusb/0.9.4/rusb/struct.DeviceHandle.html),
  [libusb asynchronous I/O](https://libusb.sourceforge.io/api-1.0/group__libusb__asyncio.html),
  [AASDK](https://github.com/f1xpl/aasdk), [OpenAuto](https://github.com/f1xpl/openauto)
- PlugFS opens FUSE files in direct-I/O mode and splits large operations
  into v2 requests. Single application operations issue those subrequests
  serially. Several application operations can share a four-slot v2
  window with room for metadata. Direct I/O skips kernel page-cache
  read-ahead. Changing to cached or writeback I/O would require explicit
  invalidation and durability tests, especially for concurrent edits
  from Android.
  [libfuse](https://github.com/libfuse/libfuse),
  [Linux FUSE I/O modes](https://docs.kernel.org/filesystems/fuse/fuse-io.html)

## Physical measurements

All 64 MiB throughput values below are medians of five verified trials.
Parentheses show the observed minimum and maximum. Read means phone to
host. Fresh MTP used Downloads. The initial FUSE trials used app-private
storage and measured write throughput before an explicit fsync.
Paired FUSE tests used debug Linux binaries. The raw and direct v2 tools
used release Linux binaries and a debuggable Android APK.

| Path, 64 MiB | Write MiB/s | Read MiB/s |
| --- | ---: | ---: |
| GIO MTP, shared Downloads | 30.87 (30.32–32.63) | 34.11 (33.74–35.37) |
| Phase 7 code, private FUSE | 8.75 (8.12–12.09) | 8.94 (8.15–10.28) |
| Raw blocking, 4,095-byte chunks | 4.45 (4.37–4.59) | 34.08 (33.66–34.13) |
| Raw blocking, 8,191-byte chunks | 5.47 (5.46–6.30) | 36.06 (31.97–36.19) |
| Raw blocking, 16 KiB, initial verifier | 9.38 (9.31–10.40) | 36.83 (36.59–37.12) |
| Raw blocking full duplex, 16 KiB, initial verifier | 8.33 (8.05–8.54) | 30.23 (29.10–31.27) |
| Raw blocking, 16 KiB, full-block array comparison | 14.22 (12.35–15.71) | |
| Raw blocking, 64 KiB host OUT, same verifier | 14.22 (13.27–15.47) | |
| Raw blocking, 256 KiB host OUT, same verifier | 11.27 (10.95–11.87) | |
| Raw async IN, depth 1 | | 37.09 (36.85–37.14) |
| Raw async IN, depth 2 | | 39.33 (39.25–39.91) |
| Raw async IN, depth 4 | | 42.86 (42.78–42.86) |
| Raw async IN, depth 8 | | 42.49 (41.52–42.60) |
| Raw async IN, depth 16 | | 42.83 (42.71–42.87) |

At 256 MiB the depth-four raw reader sustained 42.87 MiB/s
(42.78–42.90). The 64 KiB raw uploader sustained 11.24 MiB/s
(11.17–13.65). Both figures are medians of five. A separate verified
1 GiB trial per direction measured 42.83 MiB/s down (depth four) and
10.84 MiB/s up (blocking), with Linux peak RSS of 4.49 MiB for the
process. Android's benchmark threads used 13.96 CPU seconds for the
download writer and 57.80 CPU seconds for the upload reader.
Neither the 16 KiB
gadget buffer nor the 16,379-byte v2 payload bounds the length of a logical
stream. The observed raw read plateau at depth four is about 25.6% above
fresh MTP read throughput and applies to this device and workload.
Greater host IN depths provided no repeatable throughput gain.

For the 64 MiB raw uploads, comparing aligned blocks via the array method
reduced Android reader CPU from 4.67 to 2.28 seconds. The wall-rate
median rose from 9.38 to 14.22 MiB/s. Those measurements bracket the
benchmark verifier, which is absent from ordinary filesystem writes.
The separate host-only increase from 16 to 64 KiB lowered Linux CPU
with essentially flat throughput. Increasing to 256 KiB cut host CPU
further while throughput fell. This is evidence against large host
submissions alone as the path to upload parity. An 8-second usbmon
window during 64 KiB host submissions showed 161.6 ms with zero queued
host OUT requests, about 2.0% of the observed span. A nearly always
queued URB can still spend time waiting on the gadget, verifier or
scheduler. It gives no direct measure of idle bus time.

An Android app PSS snapshot during the initial raw matrix was about
79 MiB, with about 10 MiB attributed to Java heap in `dumpsys meminfo`.
The optimized benchmark's Linux process peak RSS was about 4.5–4.7 MiB.
Android's stock policy prevented `simpleperf` from setting
`security.perf_harden`. CPU counters, Android memory snapshots, USB
request traces and code-path inspection provide the profiling evidence
here. PMU sampling, GC/scheduler traces and physical bus analysis are
separate experiments.

### Phase 7 variation

The Phase 7 historical observations compared isolated samples, and the
fresh Phase 8 runs varied within one binary and one attachment. The
five private FUSE repetitions ranged from 8.12 to 12.09 MiB/s write
and 8.15 to 10.28 MiB/s read. Median fsync in that series was 249 ms
(212–290 ms). A single APK modification is insufficient to explain the
historical change. CPU frequency and scheduling, background I/O, cache
state and link request turnover remain hypotheses. A randomized
interleaved rebuild of the two historical variants with device tracing
would be required to attribute a specific cause.

The fresh 64 MiB MTP write result is also substantially above the
historical 16 MiB write result of 17.33 MiB/s. File size, maintenance
activity, software revision and initial state make them different tests.
Both the MTP and FUSE read tests immediately followed writes and represent
warm-path behavior. MTP reports whole-file copy completion. PlugFS
reports explicit fsync separately. The test did not establish equivalent
crash durability.

The first raw duplex experiment reached its data phase but rejected the
completion when an empty USB read preceded it. The host now skips empty
IN completions under a deadline. The repeated raw duplex and async
tests include that correction.

### Production experiment and isolated storage

For one-request batches the Linux host now submits the write and then
receives the response on the same thread. The peer produces its response
after receiving the request in full. This removes one thread creation
and join per isolated request. Multi-request batches still overlap the
two USB endpoints. It also avoids starting a response read after an
isolated send fails. The private FUSE medians moved from 8.75/8.94 to
8.79/9.54 MiB/s write/read. Candidate ranges were 7.86–9.06 MiB/s
write and 8.23–13.18 MiB/s read. The ranges overlap and the results
do not establish a throughput gain. The mounted writable-workspace
smoke test passed, including sparse offsets above 4 GiB, replacement,
truncation, concurrent handles and directory operations.

The exploratory 64 MiB direct v2 run against
`Download/PlugFSPhase8Bench` measured **3.37 MiB/s write and
0.64 MiB/s read**, with 239 ms fsync and verified contents. This was
one complete trial. A six-second usbmon read window transferred 4.22 MB
with an IN request pending for 99% of the interval. The Linux host was
already polling for a response. The SAF implementation checks the
persisted grant before and after each operation and validates child
membership and metadata before each positional read. The per-request
provider path is a concrete implementation difference from private
storage. Its individual binder calls and kernel I/O still need timed
attribution. A safe streaming design must preserve revoked-grant and
out-of-tree behavior before it can reduce the frequency or cost of
provider round trips.

Direct v2 private-storage medians were **9.57 MiB/s write**
(8.88–9.76) and **9.53 MiB/s read** (9.39–9.82), with 222 ms median
fsync. Relative to the private FUSE results, bypassing the FUSE syscall
path did little for reads. This places much of the read gap below FUSE.
It is consistent with the production path issuing and verifying separate
requests for each roughly 16 KiB block.

MTP in the exact same SAF directory measured **29.93 MiB/s write**
(29.66–30.43) and **33.53 MiB/s read** (32.95–34.00).
For five 32-file trials of 64 KiB each, GIO MTP medians were
14.13 s upload, 0.705 s download, and 0.104 s listing. Private PlugFS
FUSE medians were 1.02 s upload, 0.926 s download, and 0.031 s listing.
Both workloads verified every file. The result includes one GIO process
per file on the MTP side and Python file operations on the FUSE side,
with their respective backends. It establishes a user-visible workload
difference under those commands.

### Host OUT queue sweep

These 64 MiB measurements used the same optimized Android verifier and
the same 16 KiB USB submissions in one session. Host CPU is seconds per
trial, excluding AOA setup.

| OUT queue | Write MiB/s median (range) | Linux CPU median |
| --- | ---: | ---: |
| Blocking | 11.99 (11.30–15.99) | 0.080 s |
| 1 | 11.41 (11.07–15.48) | 0.110 s |
| 2 | 11.31 (11.00–11.43) | 0.104 s |
| 4 | 11.31 (11.13–21.08) | 0.073 s |
| 8 | 11.21 (11.11–12.00) | 0.065 s |
| 16 | 11.03 (10.96–11.30) | 0.101 s |

The depth-four run reached 21.08 MiB/s once, with 1.16 seconds of
Android reader CPU against a 3.42-second median for that group.
Every transfer verified its bytes. The fast trial shows that a hard
upload ceiling inferred from the 11–14 MiB/s medians would be wrong.
The repeating fast/slow modes need correlated Android scheduler and
per-stage timing. Queued OUT provides no repeatable throughput gain on
this data. Queue depths are retained in the diagnostic tool.

### Framed v2 and bounded FUSE read pipelining

At 16 MiB per direction and a 16,379-byte v2 payload, the memory-only
echo measured **8.26 MiB/s per direction** (7.69–8.97) with a window
of one and **14.90 MiB/s per direction** (14.07–15.10) with a window
of four. The echo still includes v2 parsing, worker dispatch and framed
responses. Raw full duplex sends count-delimited data continuously with
independent endpoints and a final acknowledgment. Together these
experiments show room to reduce per-block application dependencies.
The production change uses existing READ operations. A production
continuous stream with flow control, cancellation and completion
semantics remains experimental design work.

`mount --pipeline-reads` reached **9.02 MiB/s write** (8.80–9.43)
and **21.27 MiB/s read** (20.91–21.48). All five runs passed
byte-for-byte checks. Median of the five sequential read latency
medians was 5.33 ms per 128 KiB and median of their p95s was 9.26 ms.
Fsync median was 226 ms. The mixed workload with 4 MiB in each
direction gave medians of 7.03 MiB/s write and 12.56 MiB/s read,
with median stat latency 16.73 ms and a median of run p95s of 25.77 ms.
The normal sequential read pipeline preserves response order,
short reads and bounded outstanding requests. It is opt-in. Write
transactions keep their original ordering and error semantics.

### MTP comparison and targets

| 64 MiB verified sequential workload | Write MiB/s | Read MiB/s |
| --- | ---: | ---: |
| GIO MTP, shared Downloads | 30.87 | 34.11 |
| GIO MTP, exact SAF benchmark folder | 29.93 | 33.53 |
| PlugFS private FUSE, Phase 7 re-run | 8.75 | 8.94 |
| PlugFS private FUSE, pipelined reads | 9.02 | 21.27 |
| PlugFS direct v2, shared SAF folder, one exploratory trial | 3.37 | 0.64 |

Five 4 MiB runs through FUSE with read pipelining, using the same
SAF directory as MTP, measured 3.15 MiB/s write (2.66–4.01) and
3.08 MiB/s read (2.95–3.14), with a 54.8 ms median fsync. Same-folder
GIO MTP measured 9.37 MiB/s write (7.09–11.93) and 12.53 MiB/s read
(11.92–17.39) at this size. These rates are workload-specific and the
4 MiB SAF FUSE result cannot isolate pipelining from the different
trial length and the FUSE path in the 64 MiB direct v2 run.

Target A produced a reproducible raw read plateau for this device and
software and found major gains from reducing request serialization.
The write limit and the cause of the historical variation remain open.
Target B was met for mounted sequential reads. Mounted writes remain
below 15 MiB/s. Targets C and D remain unmet for mounted 64 MiB copies.
Raw asynchronous downloads exceeding MTP by more than 10% are
transport measurements. The many-small-files result describes those
two command paths and includes their directory and process overhead.

## Regression coverage and remaining experiments

- `just check`, `just build`, `just test-simulator`, and Android release
  assembly passed. New tests exercise raw byte verification across
  packet and block boundaries, malformed commands, truncated or corrupt
  uploads and scoped asynchronous profile limits.
- Virtual USB v2 negotiation, pipelined control requests, CANCEL and
  GOODBYE passed. The v1 virtual test verified echo, upload and basic
  reconnect. Its interruption fixture finished before simulator
  shutdown, so that run did not verify interruption cleanup. A separate
  deterministic emulator debug-bridge test sent a partial v1 upload and
  observed MediaStore delete the pending entry on EOF.
- The emulator's instrumented SAF test checked authorization,
  enumeration, positional reads, and rejection of a persisted-grant
  revocation while a handle was open. Android unit tests cover short
  writes and an injected disk-full error. No physical volume was
  deliberately filled.
- The physical private-workspace smoke tests passed, including large
  sparse files, random I/O, concurrent handles, truncation,
  replacement, fsync and directory operations. A real gadget
  re-enumeration interrupted a queued 1 GiB download and the host
  exited on libusb's no-device completion. It subsequently negotiated
  AOA again and passed a physical v1 echo.

The data supports testing a negotiated continuous read stream next,
with a small bounded IN queue and measured head-of-line latency. For
writes, complete in-order storage operations and acknowledge the exact
committed range before claiming success. Separately time each SAF
provider operation before changing grant or document checks. A current
exact Motorola gadget source match, real USB bus idle timing, Android
scheduler and allocation traces, matched cold-cache runs, repeated
64 MiB SAF trials, and additional phones and cables remain open.

Trial output and regression logs are in
[`tests/results/phase-08`](../tests/results/phase-08/).
