# Mount cache consistency

Read-only Linux mounts cache positive lookup and attribute replies for one second.
After a successful CHECK_EXCLUSIVE_WORKSPACE, the kernel can also cache file data
and directory reads in its reclaimable caches. File opens use normal FUSE cache
invalidation at open, and read-ahead is capped at 128 KiB when the kernel supports
that limit. The workspace is app-private and has one authorized session. The host
checks authorization every second. After a failed check it invalidates cached
inodes before unmounting, including files still open on Linux.
A disconnect can take up to the poll interval plus the transport failure detection
time to surface. Each new mount starts with a fresh kernel cache and session IDs.

SAF file data uses direct I/O. For read-only SAF directory opens, Android caches
one listing of up to 8,192 records for at most one second. A ContentObserver on the
URI advertised by the cursor invalidates the listing on a delivered event. The
child-documents URI is the fallback when the cursor supplies no notification URI.
Android providers control which [directory notifications](https://developer.android.com/reference/android/provider/DocumentsProvider#queryChildDocuments(java.lang.String,%20java.lang.String[],%20java.lang.String)) they send. The expiration
also applies if registration fails or the provider misses a change. An already
open directory keeps its bounded snapshot so enumeration cookies remain stable.
Fresh lookups and attribute requests use provider queries.

Writable mounts use the app-private workspace, direct I/O, and zero kernel
metadata TTL. Writes go through to the Android descriptor. FSYNC retains its
durability semantics. Shared SAF folders remain read-only, so PlugFS cannot
overwrite changes from another Android app. Future all-files access would
broaden which shared files PlugFS can reach. Concurrent writers would still
need a separate consistency policy.

## Verification

The Android 12 emulator passed v2 simulator negotiation, read-only workspace
reads, open-descriptor revocation, writable workspace smoke tests, and external SAF create/delete refresh.
Approving a shared SAF folder did not authorize a writable mount.

The Moto G84 5G passed writable workspace smoke over physical AOA, reconnect
with a new read-only mount, a 256 KiB fixture comparison, and
open-descriptor revocation. These checks cover one physical device.
