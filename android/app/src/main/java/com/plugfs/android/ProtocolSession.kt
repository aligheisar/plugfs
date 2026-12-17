package com.plugfs.android

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Platform independent framed stream loop and PlugFS protocol state machine. */
internal class ProtocolSession(
    private val storage: UploadStorage,
    private val events: ProtocolEvents = NoProtocolEvents,
) {
    fun process(input: InputStream, output: OutputStream, isRunning: () -> Boolean) {
        val transport = FrameTransport(input, output)
        var upload: Upload? = null
        try {
            transport.receiveWhile(isRunning) { payload -> upload = handle(payload, upload, transport) }
        } finally { upload?.let(storage::abort) }
    }

    private fun handle(payload: ByteArray, upload: Upload?, transport: FrameTransport): Upload? {
        if (upload == null) {
            if (!payload.startsWith(PUT_MAGIC)) {
                events.onEcho(payload.size)
                transport.writeFrame(payload)
                return null
            }
            return try {
                val session = storage.begin(parseMetadata(payload))
                events.onUploadStarted(session)
                try { transport.writeFrame(READY) } catch (error: IOException) {
                    storage.abort(session)
                    throw error
                }
                session
            } catch (error: IOException) {
                transport.writeFrame(errorFrame(error.message ?: "Unable to create Downloads file"))
                null
            }
        }
        if (upload.written == upload.expectedSize && payload.contentEquals(DONE)) {
            return try {
                storage.finish(upload)
                events.onUploadFinished(upload)
                transport.writeFrame("OK\t${upload.written}".toByteArray(Charsets.UTF_8))
                null
            } catch (error: IOException) {
                storage.abort(upload)
                transport.writeFrame(errorFrame(error.message ?: "Unable to finish Downloads file"))
                null
            }
        }
        return try {
            storage.append(upload, payload)
            events.onUploadProgress(upload)
            upload
        } catch (error: IOException) {
            storage.abort(upload)
            transport.writeFrame(errorFrame(error.message ?: "Invalid file data"))
            null
        }
    }

    companion object {
        const val MAX_FRAME_SIZE = 4096
        private const val MAX_NAME_BYTES = 255
        private const val MAX_ERROR_TEXT = 4000
        private const val PUT_HEADER_SIZE = 14
        private val PUT_MAGIC = "PUT1".toByteArray(Charsets.US_ASCII)
        private val READY = "READY".toByteArray(Charsets.UTF_8)
        private val DONE = "DONE".toByteArray(Charsets.UTF_8)

        private fun parseMetadata(metadata: ByteArray): UploadMetadata {
            if (metadata.size < PUT_HEADER_SIZE) throw IOException("Truncated PUT header")
            val size = java.nio.ByteBuffer.wrap(metadata, 4, 8).order(java.nio.ByteOrder.BIG_ENDIAN).long
            val nameSize = ((metadata[12].toInt() and 0xff) shl 8) or (metadata[13].toInt() and 0xff)
            if (size < 0) throw IOException("Invalid file size")
            if (nameSize !in 1..MAX_NAME_BYTES || metadata.size != PUT_HEADER_SIZE + nameSize) {
                throw IOException("Invalid destination filename")
            }
            val nameBytes = metadata.copyOfRange(PUT_HEADER_SIZE, metadata.size)
            val name = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(nameBytes)).toString()
            if (name.isBlank() || name == "." || name == ".." || name.any {
                    it == '/' || it == '\\' || Character.isISOControl(it)
                }) throw IOException("Only a plain filename is allowed")
            return UploadMetadata(name, size)
        }

        private fun errorFrame(message: String) = ("ERR\t" + message.take(MAX_ERROR_TEXT)).toByteArray(Charsets.UTF_8)
        private fun ByteArray.startsWith(prefix: ByteArray) = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
    }
}

internal data class UploadMetadata(val name: String, val expectedSize: Long)
internal interface Upload {
    val name: String
    val expectedSize: Long
    var written: Long
    var lastNotificationAt: Long
}
internal interface UploadStorage {
    fun begin(metadata: UploadMetadata): Upload
    fun append(upload: Upload, payload: ByteArray)
    fun finish(upload: Upload)
    fun abort(upload: Upload)
}
internal interface ProtocolEvents {
    fun onEcho(size: Int)
    fun onUploadStarted(upload: Upload)
    fun onUploadProgress(upload: Upload)
    fun onUploadFinished(upload: Upload)
}
private object NoProtocolEvents : ProtocolEvents {
    override fun onEcho(size: Int) {}
    override fun onUploadStarted(upload: Upload) {}
    override fun onUploadProgress(upload: Upload) {}
    override fun onUploadFinished(upload: Upload) {}
}
