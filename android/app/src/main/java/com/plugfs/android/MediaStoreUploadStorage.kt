package com.plugfs.android

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.IOException
import java.io.OutputStream

/** Upload backend limited to pending files in Downloads/PlugFS. */
internal class MediaStoreUploadStorage(private val context: Context) : UploadStorage {
    override fun begin(metadata: UploadMetadata): Upload {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, metadata.name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/PlugFS")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Android could not create the Downloads file")
        val stream = context.contentResolver.openOutputStream(uri, "w")
        if (stream == null) {
            context.contentResolver.delete(uri, null, null)
            throw IOException("Android could not open the Downloads file")
        }
        return MediaStoreUpload(uri, stream, metadata.name, metadata.expectedSize)
    }

    override fun append(upload: Upload, payload: ByteArray) {
        val session = upload.asMediaStoreUpload()
        if (payload.size.toLong() > session.expectedSize - session.written) {
            throw IOException("Received more bytes than the declared file size")
        }
        session.output.write(payload)
        session.written += payload.size
    }

    override fun finish(upload: Upload) {
        val session = upload.asMediaStoreUpload()
        if (session.written != session.expectedSize) throw IOException("File transfer ended before all bytes arrived")
        session.output.flush()
        session.output.close()
        val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        if (context.contentResolver.update(session.uri, published, null, null) != 1) {
            throw IOException("Android could not publish the Downloads file")
        }
    }

    override fun abort(upload: Upload) {
        val session = upload.asMediaStoreUpload()
        runCatching { session.output.close() }
        val removed = runCatching { context.contentResolver.delete(session.uri, null, null) == 1 }.getOrDefault(false)
        android.util.Log.i("PlugFS", "Aborted pending upload ${session.name}; removed=$removed")
    }

    private fun Upload.asMediaStoreUpload(): MediaStoreUpload =
        this as? MediaStoreUpload ?: throw IllegalArgumentException("Upload belongs to a different storage backend")

    private data class MediaStoreUpload(
        val uri: Uri,
        val output: OutputStream,
        override val name: String,
        override val expectedSize: Long,
        override var written: Long = 0,
        override var lastNotificationAt: Long = 0,
    ) : Upload
}
