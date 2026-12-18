package com.plugfs.android

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

internal class SafStorageTree(
    private val resolver: ContentResolver,
    private val grant: Uri,
) : StorageTree {
    override val root = DocumentsContract.getTreeDocumentId(grant)
    private val rootUri = document(root)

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

    override fun children(key: String): Sequence<StorageEntry> {
        checkedDocument(key)
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(grant, key)
        // Close the provider cursor even when the caller consumes only part of the result.
        return query(uri).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    if (size >= 8192) throw StorageFailure(11, "Directory exceeds enumeration limit")
                    add(cursor.entry())
                }
            }
        }.asSequence()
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

    override fun checkWriteGrant() {
        if (resolver.persistedUriPermissions.none { it.uri == grant && it.isWritePermission }) {
            throw StorageFailure(3, "Folder write access was revoked")
        }
    }

    override fun openWrite(key: String): WritableFile {
        val descriptor = resolver.openFileDescriptor(checkedDocument(key), "rw") ?: throw FileNotFoundException()
        return DescriptorFile(descriptor)
    }

    override fun create(parent: String, name: String, directory: Boolean): StorageEntry {
        val mime = if (directory) Document.MIME_TYPE_DIR else "application/octet-stream"
        val uri = providerCall { DocumentsContract.createDocument(resolver, checkedDocument(parent), mime, name) }
            ?: throw IOException("Provider could not create document")
        try {
            val entry = stat(DocumentsContract.getDocumentId(uri))
            if (entry.name != name || entry.directory != directory) throw StorageFailure(6, "Provider changed requested name")
            return entry
        } catch (error: Exception) {
            // A directory may have gained children outside this session. Never recursively delete it.
            if (!directory) runCatching { delete(DocumentsContract.getDocumentId(uri)) }
            throw error
        }
    }

    override fun delete(key: String) {
        if (!providerCall { DocumentsContract.deleteDocument(resolver, checkedDocument(key)) }) {
            throw IOException("Provider could not delete document")
        }
    }

    override fun rename(key: String, name: String): StorageEntry {
        val uri = providerCall { DocumentsContract.renameDocument(resolver, checkedDocument(key), name) }
            ?: throw IOException("Provider could not rename document")
        return stat(DocumentsContract.getDocumentId(uri))
    }

    private inline fun <T> providerCall(operation: () -> T): T = try {
        operation()
    } catch (error: IllegalStateException) {
        throw IOException("Document provider operation failed", error)
    } catch (_: UnsupportedOperationException) {
        throw StorageFailure(7, "Provider operation unsupported")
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
