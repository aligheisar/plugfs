# Android storage and USB approval

PlugFS uses Android's Storage Access Framework (SAF) for one user-selected,
directory from the system External Storage provider. Open PlugFS,
choose a folder, and confirm the Android picker. When a physical v2 accessory
connection is active, open PlugFS from its notification or launcher and select
**Allow read access for this USB connection**. Choose **Revoke folder access**
to end approval and remove the saved Android grant. Replacing a folder also
ends approval for the active connection. Reconnect before approving the new
folder. A saved folder grant survives app restarts, while USB approval expires
on disconnect, service shutdown, or process death.

Approval applies to the attached accessory connection. AOA accessory fields
do not authenticate the computer. Each new connection starts without storage
approval, and the debug TCP bridge requires its own explicit connection approval.
The bridge is present only in debug builds.

## Backend decision

- **SAF** grants the narrow directory scope needed for lookup, enumeration and
  reading arbitrary document types. This implementation accepts local folders
  exposed by Android's External Storage provider, including selectable SD
  card folders. Cloud providers, app-private directories, Android/data,
  Android/obb, internal storage and reliable SD volume roots, and the Download
  directory itself are outside this scope. [SAF guide](https://developer.android.com/training/data-storage/shared/documents-files)
  · [Android storage restrictions](https://developer.android.com/about/versions/11/privacy/storage)
- **MediaStore** remains the provider for the existing PUT1 upload to
  Downloads/PlugFS. Its collections serve indexed media and app-owned downloads.
  Other apps' Downloads items require SAF, and MediaStore does not provide a
  general user-selected tree. [Shared media storage](https://developer.android.com/training/data-storage/shared/media)
- **All files access** exposes a much broader part of shared storage and
  requires Google Play approval for eligible core functionality. PlugFS uses
  the folder picker and declares no broad storage permission.
  [Google Play policy](https://support.google.com/googleplay/android-developer/answer/10467955)

The backend reports type, display name, optional byte size and optional
modification time. It assigns opaque IDs to provider documents and independent
IDs to open file handles. IDs have session lifetime. Each access checks the
persisted read grant, and document access uses the tree URI and provider
ancestry checks. Lookup accepts one basename per parent ID. Invalid names and
ambiguous provider names are excluded from listings. A session is limited to
8,192 objects and 32 combined file and directory handles. Open directories
hold bounded snapshots and return paged metadata. Files are read at explicit
offsets through seekable descriptors. A provider returning a pipe cannot
serve a filesystem OPEN.
For a writable mount, select **Allow read and write access for this USB
connection** after granting write access in the picker. SAF supports random
writes on seekable descriptors. Its directory operations and replacement
semantics are narrower than those of a native filesystem. [ContentResolver descriptor contract](https://developer.android.com/reference/android/content/ContentResolver#openFileDescriptor(android.net.Uri,%20java.lang.String))

**Share PlugFS workspace (read and write)** authorizes a separate root in
PlugFS's private data directory. This root is managed exclusively by PlugFS,
so native rename can atomically replace an existing file, and directory
removal can require an empty directory. It does not expose any other app
data. No Android storage permission is needed for this root. See the
[writable protocol](../protocol/PROTOCOL.md#writable-storage-operations)
for backend-specific behavior.

## Device smoke test

Build and install the debug app and test APK. On the test device, place
`tests/fixtures/plugfs-copy-smoke.txt` at
`Documents/PlugFSPhase4/fixture.txt` and select that folder in PlugFS.
Run the instrumentation command below. It uses the actual Android provider,
creates an in-process test connection, and revokes the selected grant as
part of the test.

```sh
cd android
./gradlew assembleDebug assembleDebugAndroidTest
adb -s SERIAL install -r app/build/outputs/apk/debug/app-debug.apk
adb -s SERIAL install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s SERIAL shell am instrument -w com.plugfs.android.test/com.plugfs.android.StorageSmoke
```

The expected result is `Phase 4 SAF smoke passed`.
