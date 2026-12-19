# Phase 8.1 USB performance report

**MTP parity remains open.** On the Moto g84, mounted PlugFS reached
15.26 MiB/s write and 20.15 MiB/s read at 128 KiB per system call.
Native File Transfer through GIO reached 30.27 and 34.80 MiB/s. PlugFS
achieved 50% and 58% of those rates. With 1 MiB application calls and
pipelining, reads reached 26.32 MiB/s (76%). Keep AOA as the default.

## Test conditions and interpretation

The December 19, 2026 run used the physically attached Moto g84 5G,
Linux 6.18.68-2-lts, one cable on port 1-3, USB High Speed and 512-byte
AOA packets. The Motorola build fingerprint reported V1TCS35H.88-16-9
and kernel 5.4.302-moto-gdf665d57288e. Release and display properties
also reported 17 and CP2A.260605.016, inconsistent with the fingerprint.
Treat these as same-device results without inferring an exact Android
version from those properties. Linux used a release CLI and Android a
debug APK. ADB was already enabled for installation, switching modes
and diagnostics. The standard path uses the accessory endpoints and
requires no debugging setting. Debugging-disabled operation was not
separately timed.

All new storage trials used internal shared storage in Download/PlugFS.
Each wrote a unique 64 MiB file and immediately read and verified it.
GIO and uncompressed ADB copies include command startup and file
creation/close, with SHA-256 checked after download. FUSE used direct
I/O, a writable handle, byte comparisons inside the read timer, and
separate fsync timing before reading. FUSE timers exclude creation,
close and unlink. Including fsync reduces the default-size AOA write
median to 14.30 MiB/s. The copy tools do not expose comparable
durability guarantees. Runs were grouped by variant, without cache
eviction, randomization or thermal control. Treat small differences
as inconclusive. The [trial logs](../tests/results/phase-08.1/) give
individual rates and latencies.

## Measured results

Values are medians in MiB/s with observed extrema. Five trials per row
except the three 1 MiB trials. All mounted tests enabled --pipeline-reads.

| Path | Write | Read | Median fsync, ms | Log |
|---|---:|---:|---:|---|
| GIO MTP | 30.27 (29.84–30.89) | 34.80 (34.37–36.27) | — | [MTP](../tests/results/phase-08.1/mtp.jsonl) |
| AOA, enlarged frames, full per-read stat | 15.15 (12.90–15.17) | 6.03 (5.83–7.04) | 271 | [First build](../tests/results/phase-08.1/aoa.log) |
| AOA, document ID projection | 15.07 (13.88–16.65) | 5.84 (5.69–6.73) | 271 | [Discarded](../tests/results/phase-08.1/id-only.log) |
| AOA, open descriptor | 15.26 (14.11–16.78) | 20.15 (19.34–22.18) | 281 | [Selected](../tests/results/phase-08.1/descriptor.log) |
| Same AOA build, 1 MiB calls | 14.83 (12.57–14.94) | 26.32 (25.96–26.66) | 239 | [Large calls](../tests/results/phase-08.1/big-io.log) |
| PlugFS v2 over ADB reverse | 14.55 (11.70–15.73) | 14.89 (14.86–15.29) | 279 | [Bridge](../tests/results/phase-08.1/bridge.log) |
| ADB push/pull -Z, bypasses PlugFS | 38.39 (38.04–38.63) | 40.83 (40.36–41.22) | — | [Control](../tests/results/phase-08.1/adb.jsonl) |

[Phase 8](phase-08-performance-engineering.md) measured 3.15 write and
3.08 read for five 4 MiB SAF FUSE trials. The new [4 MiB smoke run](../tests/results/phase-08.1/random.log)
gave 14.91 and 21.43, with 4.03 ms median random 4 KiB reads and
48.87 ms median stat. This is a single sample. Phase 8's 64 MiB
SAF result (3.37/0.64) was one direct v2 run. Its 9.02/21.27 FUSE
result used private storage, and its matched-folder MTP was 29.93/33.53.
There is no five-run 64 MiB pre-change SAF mount baseline. The strongest
controlled storage result here is the **3.34× read gain** over the
first enlarged-frame build. The historical write improvement cannot
be assigned solely to framing.

## What changed and why

* HELLO now negotiates up to 131112 bytes, enough for a 128 KiB WRITE
  and both headers. The previous 16379 limit required nine sequential
  WRITE transactions for the same block. V1 and pre-HELLO stay at
  4096. Old peers negotiate down. Android still consumes 16 KiB USB
  reads and assembles bounded records. The simulator queues now fit
  the new maximum. No deferred writes, writeback cache or changes to
  acknowledgment order were introduced.
* Three verified 16 MiB window-four echo runs per offer measured
  [13.40](../tests/results/phase-08.1/framed-old.log) versus
  [16.79](../tests/results/phase-08.1/framed.log) MiB/s per direction.
  Median host CPU fell from 89 to 51 ms. Peak RSS increased from
  4904 to 5896 KiB. These are simultaneous echo rates.
  The four-request limit bounds payloads to about 512 KiB per set of
  four full frames, with extra copies and queues on both peers.
  AOA mount high-water RSS was 7172 KiB and Android PSS was 79596 KiB
  in a snapshot. The bridge showed 6472 and 81745 KiB respectively.
  These process snapshots do not isolate USB allocations or device CPU.
* The [on-device profile](../tests/results/phase-08.1/provider.log)
  measured 101 samples per stage on one warm file. Median full SAF
  stat was 16.71 ms **including** the child check. The child check
  alone took 13.55 ms. Persisted read and write grant checks took
  0.57 and 0.56 ms each. A verified 128 KiB pread took 0.40 ms.
  Narrowing the cursor projection kept the dominant check and provided
  no benefit. That experiment was removed.
* Positioned READ now uses the descriptor acquired after validating
  containment at OPEN, matching WRITE. Full reads avoid an extra
  array copy. Each operation still checks live approval and the read
  grant before and after I/O. Mutations check write access. Namespace
  operations retain provider validation. **An externally renamed, moved
  or unlinked file can remain readable through an existing descriptor**
  until release, revocation or disconnect. A new path cannot be opened
  through that handle. Users should end access to invalidate handles.
  Explicit flush still validates the document and can report a missing
  file. No all-files permission is requested.
* Linux now accepts a batch transport interface beneath one filesystem
  client. Both adapters share v2 negotiation, request IDs, response
  validation, storage authorization and FUSE. Android reuses V2Session.
  The optional debug bridge uses a shell-peer-checked local socket.
  TCP loopback on the phone timed out twice despite an installed reverse
  mapping. The local socket worked. The Linux listener is loopback-only
  and accepts one unauthenticated local peer. Use a trusted development
  host and remove the mapping afterwards.

## Transport decision and limits

[AOA](https://developer.android.com/reference/android/hardware/usb/UsbManager)
requires accessory support and Android approval. It won the mounted
comparison. Phase 8 measured 42.86 MiB/s raw queued reads but typically
11–14 MiB/s verified raw uploads. Increasing OUT queue depth did not
consistently help. The present write path still waits for a committed
range before advancing. Raw numbers do not establish an absolute ceiling.

[ADB](https://developer.android.com/tools/adb) requires Developer Options,
USB debugging and an authorized host. Its sync service beat MTP but
the v2 bridge did not. Keep it as a developer comparison. Native MTP
remains the stock copy control. It does not expose PlugFS handles,
ordered offset writes, cancellation or fsync through the existing v2
protocol. The system MTP implementation has different gadget access
as detailed in Phase 8.

The phone's tethering configuration listed NCM interfaces. A USB network
prototype would need user-enabled tethering, a host interface, explicit
peer authentication, binding to the USB link and disconnect handling.
[Android tethering](https://developer.android.com/reference/android/net/TetheringManager)
can involve provisioning. Apps targeting Android 17 also need to account
for [local network permissions](https://developer.android.com/privacy-and-security/local-network-permission).
No network listener or sharing was enabled on the user's phone. **NCM
throughput is unknown.** Custom gadget functions were excluded because
the app has no ordinary public API to configure them. Private storage
changes the target directory. [All-files access](https://developer.android.com/training/data-storage/manage-all-files)
expands access beyond the selected folder and was unnecessary to
eliminate the repeated query.

## Reproduction

Build with `just build` and `(cd linux && cargo build --release)`. Install the
debug APK, choose Download/PlugFS with the picker and start outside AOA.
Replace the port and MTP URI with the actual device. Run each mode
separately. Approve access on the phone for each mount.

```sh
P=linux/target/release/plugfs
mkdir -p /tmp/plug81
# File Transfer mode, after mounting the phone with GIO
python3 tests/mtp-performance.py 'mtp://PHONE/Internal%20shared%20storage/Download/PlugFS'
# AOA, leave running in a separate terminal
$P mount --device 1-3 --write --pipeline-reads /tmp/plug81
# From the other terminal, after approval
for i in 1 2 3 4 5; do python3 -u tests/usb-performance.py /tmp/plug81 --mib 64 --sequential-only; done
# Repeat three times with --block-kib 1024 for the larger application calls
$P unmount /tmp/plug81
# Start each framed run in a fresh accessory session, also try --max-frame 16379
$P framed-bench --device 1-3 --mib 16 --window 4 --repeats 3
```

For the developer comparison use one physical USB debugging device.
Start the mount in a separate terminal, launch the debug activity, then
open PlugFS to approve and repeat the same five mounted trials.

```sh
python3 tests/adb-performance.py
adb -d reverse --no-rebind localabstract:plugfs-v2 tcp:45831
linux/target/release/plugfs mount --debug-bridge --write --pipeline-reads /tmp/plug81
# Another terminal
adb -d shell am start -a android.intent.action.VIEW -d plugfs-debug://v2 --ez adbSocket true com.plugfs.android
adb -d shell am start -n com.plugfs.android/.StorageActivity
# After testing
linux/target/release/plugfs unmount /tmp/plug81
adb -d reverse --remove localabstract:plugfs-v2
```

Run the isolated provider profile without an active mount and with the
same folder selected. It creates and removes a unique test file.

```sh
(cd android && ./gradlew assembleDebugAndroidTest)
adb -d install -r android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -d shell am instrument -w -e profile true com.plugfs.android.test/com.plugfs.android.StorageSmoke
```

## Verification and next experiments

Build, check, simulator unit tests and release assembly passed. The
physical writable smoke covered sparse offsets above 4 GiB, truncate,
append, sync, conflicting rename and directory restrictions. Random,
concurrent and packet-boundary checks passed. Physical v2 HELLO, CANCEL
and GOODBYE passed. Re-enumeration followed by selected v1 probe and
echo succeeded. Unselected probe and echo correctly required a selector
before accessory mode. Tests cover partial replies, oversized records,
revocation during a read and simulator disconnect cleanup. A physical
unplug mid-write, disk-full on hardware and a second phone remain untested.

Next, measure NCM on an isolated USB network, then compare the same v2
workload with AOA. Profile time waiting for gadget OUT completions versus
Android CPU. Test a bounded ordered upload stream with a committed-prefix
acknowledgment, explicit short-write handling and interruption tests.
For reads, compare queued IN with larger FUSE requests while monitoring
metadata p95. Repeat interleaved old/new SAF mounts and cold-cache copies
on multiple devices before generalizing.
