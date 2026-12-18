package com.plugfs.android

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import java.io.FileNotFoundException

/** Uses a real picker grant, so it can also run on a stock phone. */
class StorageSmoke : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        val status = runCatching { verify() }.fold(
            onSuccess = {
                result.putString("stream", "SAF authorization, enumeration and random-read smoke passed\n")
                -1
            },
            onFailure = {
                result.putString("stream", it.stackTraceToString())
                0
            },
        )
        finish(status, result)
    }

    private fun verify() {
        val context = targetContext
        val folder = checkNotNull(StorageAccess.folder(context)) { "Select Documents/PlugFSPhase4 first" }
        check(android.provider.DocumentsContract.getTreeDocumentId(folder).endsWith(":Documents/PlugFSPhase4"))
        val connection = StorageAccess.begin()
        try {
            check(!connection.authorized && connection.session == null)
            check(StorageAccess.approve(context, connection, folder))
            val storage = checkNotNull(connection.session)
            check(storage.stat().directory)
            check(runCatching { storage.lookup(1, "../fixture.txt") }.exceptionOrNull() is IllegalArgumentException)
            val file = storage.lookup(1, "fixture.txt")
            check(storage.list(1).single { it.name == "fixture.txt" } == file)
            check(storage.stat(file.id) == file)
            check(file.size == 128L)
            val handle = storage.open(file.id)
            val contents = storage.read(handle, 4096)
            check(contents.size == 128)
            check(storage.read(handle, 4096).isEmpty())
            storage.release(handle)
            check(runCatching { storage.read(handle, 4096) }.exceptionOrNull() is FileNotFoundException)
            val random = storage.open(file.id, random = true)
            check(storage.readAt(random, 120, 32).contentEquals(contents.copyOfRange(120, 128)))
            check(storage.readAt(random, 5, 23).contentEquals(contents.copyOfRange(5, 28)))
            check(storage.readAt(random, 1L shl 32, 32).isEmpty())
            storage.releaseWire(random, directory = false)
            val revokedHandle = storage.open(file.id)
            context.contentResolver.releasePersistableUriPermission(folder, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            check(runCatching { storage.read(revokedHandle, 4096) }.exceptionOrNull() is SecurityException)
            check(runCatching { storage.stat() }.exceptionOrNull() is SecurityException)
        } finally {
            StorageAccess.end(connection)?.close()
        }
        check(!connection.authorized && StorageAccess.current == null)
    }
}
