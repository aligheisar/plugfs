# Phase 07 USB performance

V2 HELLO selects a payload limit up to 16,379 bytes. Adding the four-byte
prefix keeps the largest record one byte below the Android accessory gadget's
16 KiB buffer. That record ends in a short packet on the tested USB link.
The host splits smaller packet-aligned OUT records one byte before the end
so the gadget can finish its read. The Android reader always supplies a full
16 KiB scratch buffer and assembles records independently of USB reads. Both
endpoints reuse their USB buffers and avoid per-chunk logging. The Android
READ response uses the result from storage directly as its message body.

[AOSP accessory gadget implementation](https://android.googlesource.com/kernel/common/+/refs/heads/android15-6.6/drivers/usb/gadget/function/android_f_accessory.c)

## Transfer model

rusb 0.9.4 exposes blocking bulk calls. PlugFS overlaps its IN and OUT calls
and pipelines up to the negotiated request window, with a slot reserved for
metadata when possible. This uses one bulk call per endpoint at a time.
libusb also supports submitting several transfers per endpoint. Using it
through rusb's raw interface would require managing transfer buffers,
callbacks, event handling and cancellation until every transfer finishes.
Keep the existing bounded pipeline for now. A future benchmark can isolate
the benefit of additional queued USB transfers and justify that lifecycle
complexity.

[rusb DeviceHandle](https://docs.rs/rusb/0.9.4/rusb/struct.DeviceHandle.html) ·
[libusb asynchronous I/O](https://libusb.sourceforge.io/api-1.0/group__libusb__asyncio.html)

## Reproduce

Mount a private workspace with `plugfs mount --write --device BUS-PORTS
--max-frame SIZE MOUNT` and approve it on Android. Run
`python3 -u tests/usb-performance.py MOUNT`. The script creates and removes
a unique test directory, checks payloads, and reports sequential throughput,
fsync, random reads, metadata calls and four concurrent readers. Repeat with
4,096, 8,192 and 16,379-byte offers using a fresh accessory connection each
time. The mount log records the selected payload, request window and USB
speed. Use a debuggable build and capture `adb shell dumpsys meminfo
com.plugfs.android` and process CPU time before and after the same workload.

## Results

The Moto g84 5G negotiated USB High Speed (480 Mbit/s), with 512-byte bulk
packets and four request slots. The test used one cable and the private
workspace. Each row represents a 16 MiB sequential copy in each direction,
512 random 4 KiB reads, 512 stat calls and 128 groups of four concurrent
4 KiB reads. Sequential write throughput excludes the separate fsync.
Metadata timing is application-visible FUSE stat latency.

| Payload bytes | Seq. write MiB/s | Seq. read MiB/s | Random read median / p95 ms | Stat median / p95 ms | Concurrent read MiB/s |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 4,096 | 2.49 | 3.25 | 2.744 / 3.719 | 12.844 / 14.776 | 3.64 |
| 8,192 | 4.41 | 4.54 | 1.063 / 2.134 | 7.458 / 17.731 | 6.25 |
| 16,379 | 10.80 | 12.02 | 0.652 / 1.302 | 7.877 / 17.389 | 6.75 |

The 4,096-byte and first 16,379-byte runs preceded the removal of one
Android READ-body copy. A repeat at 16,379 bytes with the final build
measured **7.07 MiB/s write** and **9.03 MiB/s read**, with random-read
median / p95 of 1.493 / 2.008 ms and concurrent reads at 5.94 MiB/s.
The 16,379-byte offer is the default based on sequential throughput on this
phone. The smaller offer remains available through `--max-frame`. The
emulator over USB/IP passed the same integrity and boundary checks with a
2 MiB file and also passed the v1 echo and PUT and v2 pipelined control tests.
Emulator results were used for regression coverage.

On the same phone and cable, a 16 MiB whole-file copy through GIO's MTP
backend measured **17.69 MiB/s to the phone** and **25.87 MiB/s from the
phone** with byte-for-byte verification. MTP used Downloads and PlugFS used
its private workspace, so the numbers describe the two user-visible copy
paths, including their different storage backends.

A second MTP workload on the same connection transferred 32 files of 64 KiB
each. Individual GIO copies took 13.038 s to upload the set and 0.558 s to
download it, with a byte-for-byte comparison of every file. Listing the
directory took 0.079 s. These timings include a GIO invocation for each
copy. A repeat with the Moto g84 5G in MTP mode at a reported 480 Mbit/s
link speed measured 17.33 MiB/s upload and 35.26 MiB/s download for the
16 MiB file. The 32-file batch took 13.196 s to upload, 0.621 s to download
and 0.054 s to list. Both workloads passed byte-for-byte verification.
Additional physical devices and cables still need comparison.

During the final 16,379-byte run, the Linux mount process used about 0.83 s
of CPU and its RSS moved from 8.7 to 9.2 MiB. Android process CPU time rose
by roughly 9 s at the resolution reported by `ps`, and PSS moved from about
77.9 to 77.2 MiB. These are before-and-after samples for the whole bench run.
The charge counter read 2,471,376 µAh both times while USB power was present.
On this phone the battery current and voltage sysfs files were inaccessible
to the ADB shell, and `dumpsys powerstats` returned no rail readings.
A controlled comparison needs a USB power meter or readable device power
telemetry. Keep the screen, charge range, cable and radio state comparable.
Measure an idle interval and a sustained transfer interval, then report both
average power and energy per GiB.
