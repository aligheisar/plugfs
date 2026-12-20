package com.plugfs.android

import android.content.ContentResolver
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

internal class SafStorageTree(
    private val resolver: ContentResolver,
    private val grant: Uri,
) : StorageTree, Closeable {
    override val root = DocumentsContract.getTreeDocumentId(grant)
    private val rootUri = document(root)

    private data class Listing(val key: String, val epoch: Long, val expires: Long, val entries: List<StorageEntry>)
    private var listing: Listing? = null
    private val changes = AtomicLong()
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) {
            changes.incrementAndGet()
        }
    }
    private var observedUri: Uri? = null
    private var observerRegistered = false

    override fun close() {
        if (observerRegistered) resolver.unregisterContentObserver(observer)
        observerRegistered = false
        observedUri = null
        listing = null
    }

    init {
        require(supported(grant))
    }

    override fun checkGrant() {
        if (resolver.persistedUriPermissions.none { it.uri == grant && it.isReadPermission }) {
            throw SecurityException("Folder access was revoked")
        }
    }

    override fun stat(key: String): StorageEntry =
        query(checkedDocument(key)).use { cursor ->
            if (!cursor.moveToFirst()) throw FileNotFoundException()
            cursor.entry()
        }

    override fun children(key: String): Sequence<StorageEntry> = children(key, cached = false)

    fun children(key: String, cached: Boolean): Sequence<StorageEntry> {
        checkedDocument(key)
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(grant, key)
        val now = SystemClock.elapsedRealtime()
        val epoch = changes.get()
        if (cached) listing?.let {
            if (it.key == key && it.epoch == epoch && now < it.expires) return it.entries.asSequence()
        }
        // Close the provider cursor even when the caller consumes only part of the result.
        val entries = query(uri).use { cursor ->
            if (cached) {
                val notificationUri = cursor.notificationUri ?: uri
                if (observedUri != notificationUri) {
                    close()
                    observedUri = notificationUri
                    observerRegistered =
                        runCatching { resolver.registerContentObserver(notificationUri, true, observer) }.isSuccess
                }
            }
            buildList {
                while (cursor.moveToNext()) {
                    if (size >= 8192) throw StorageFailure(11, "Directory exceeds enumeration limit")
                    add(cursor.entry())
                }
            }
        }
        if (cached && changes.get() == epoch) listing = Listing(key, epoch, now + 1000, entries)
        return entries.asSequence()
    }

    override fun open(key: String): InputStream =
        resolver.openInputStream(checkedDocument(key)) ?: throw FileNotFoundException()

    override fun openRandom(key: String): FileInputStream {
        val descriptor = resolver.openFileDescriptor(checkedDocument(key), "r") ?: throw FileNotFoundException()
        try {
            Os.lseek(descriptor.fileDescriptor, 0, OsConstants.SEEK_CUR)
            return ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        } catch (error: ErrnoException) {
            runCatching { descriptor.close() }
            if (error.errno == OsConstants.ESPIPE) throw StorageFailure(7, "File is not seekable")
            throw IOException("Could not check file seekability", error)
        }
    }

    private fun checkedDocument(key: String): Uri {
        val uri = document(key)
        if (key != root && !DocumentsContract.isChildDocument(resolver, rootUri, uri)) {
            throw SecurityException("Document is outside the authorized folder")
        }
        return uri
    }

    private fun document(key: String) = DocumentsContract.buildDocumentUriUsingTree(grant, key)

    private fun query(uri: Uri): Cursor =
        resolver.query(uri, columns, null, null, null) ?: throw IOException("Document provider unavailable")

    private fun Cursor.entry() = StorageEntry(
        key = getString(0),
        name = getString(1),
        directory = getString(2) == Document.MIME_TYPE_DIR,
        size = if (isNull(3)) null else getLong(3).takeIf { it >= 0 },
        modifiedMillis = if (isNull(4)) null else getLong(4).takeIf { it > 0 },
    )

    companion object {
        private val columns = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )

        fun supported(uri: Uri): Boolean =
            uri.scheme == ContentResolver.SCHEME_CONTENT &&
                uri.authority == "com.android.externalstorage.documents" &&
                DocumentsContract.isTreeUri(uri) &&
                uri.pathSegments.size == 2
    }
}
