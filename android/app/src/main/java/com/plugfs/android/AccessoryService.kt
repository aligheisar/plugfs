package com.plugfs.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.util.Log
import android.net.Uri
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread

class AccessoryService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val accessory = intent?.usbAccessory()
        val manager = getSystemService(USB_SERVICE) as UsbManager
        if (accessory == null || !manager.hasPermission(accessory)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val descriptor = manager.openAccessory(accessory)
        if (descriptor == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        Log.i(TAG, "Accessory opened; starting PlugFS protocol loop")
        createChannel()
        startForeground(1, notification())
        running = true
        worker = thread(name = "plugfs-accessory") {
            var upload: UploadSession? = null
            try {
                val input = FileInputStream(descriptor.fileDescriptor)
                val output = FileOutputStream(descriptor.fileDescriptor)
                val buffer = ByteArray(MAX_FRAME_SIZE + HEADER_SIZE)
                var buffered = 0
                while (running) {
                    val count = input.read(buffer, buffered, buffer.size - buffered)
                    if (count < 0) break
                    if (count == 0) continue
                    buffered += count
                    while (buffered >= HEADER_SIZE) {
                        val size = readFrameLength(buffer)
                        if (size !in 1..MAX_FRAME_SIZE) throw IOException("Invalid frame length: $size")
                        val frameSize = HEADER_SIZE + size
                        if (buffered < frameSize) break
                        val payload = buffer.copyOfRange(HEADER_SIZE, frameSize)
                        upload = handleFrame(payload, upload, output)
                        val remaining = buffered - frameSize
                        if (remaining > 0) System.arraycopy(buffer, frameSize, buffer, 0, remaining)
                        buffered = remaining
                    }
                }
            } catch (error: IOException) {
                Log.i(TAG, "Accessory stream closed", error)
            } finally {
                upload?.let(::abortUpload)
                descriptor.close()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun handleFrame(payload: ByteArray, upload: UploadSession?, output: FileOutputStream): UploadSession? {
        if (upload == null) {
            if (!payload.startsWith(PUT_MAGIC)) {
                Log.i(TAG, "Echoing ${payload.size}-byte frame")
                writeFrame(output, payload)
                return null
            }
            return try {
                val session = beginUpload(payload)
                Log.i(TAG, "Receiving ${session.name} (${session.expectedSize} bytes)")
                writeFrame(output, READY.toByteArray(StandardCharsets.UTF_8))
                session
            } catch (error: IOException) {
                writeFrame(output, errorFrame(error.message ?: "Unable to create Downloads file"))
                null
            }
        }

        if (upload.written == upload.expectedSize && payload.contentEquals(DONE)) {
            return try {
                finishUpload(upload)
                Log.i(TAG, "Saved ${upload.name} (${upload.written} bytes) to Downloads/PlugFS")
                writeFrame(output, "OK\t${upload.written}".toByteArray(StandardCharsets.UTF_8))
                null
            } catch (error: IOException) {
                abortUpload(upload)
                writeFrame(output, errorFrame(error.message ?: "Unable to finish Downloads file"))
                null
            }
        }

        return try {
            appendUpload(upload, payload)
            upload
        } catch (error: IOException) {
            abortUpload(upload)
            writeFrame(output, errorFrame(error.message ?: "Invalid file data"))
            null
        }
    }

    private fun beginUpload(metadata: ByteArray): UploadSession {
        if (metadata.size < PUT_HEADER_SIZE) throw IOException("Truncated PUT header")
        val header = ByteBuffer.wrap(metadata).order(ByteOrder.BIG_ENDIAN)
        header.position(PUT_MAGIC.size)
        val expectedSize = header.long
        val nameSize = header.short.toInt() and 0xffff
        if (expectedSize < 0) throw IOException("Invalid file size")
        if (nameSize !in 1..MAX_NAME_BYTES || header.remaining() != nameSize) {
            throw IOException("Invalid destination filename")
        }
        val nameBytes = ByteArray(nameSize)
        header.get(nameBytes)
        val name = String(nameBytes, StandardCharsets.UTF_8)
        if (name.isBlank() || name == "." || name == ".." || name.any {
                it == '/' || it == '\\' || Character.isISOControl(it)
            }
        ) {
            throw IOException("Only a plain filename is allowed")
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/PlugFS")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Android could not create the Downloads file")
        val stream = contentResolver.openOutputStream(uri, "w")
        if (stream == null) {
            contentResolver.delete(uri, null, null)
            throw IOException("Android could not open the Downloads file")
        }
        return UploadSession(uri, stream, name, expectedSize)
    }

    private fun appendUpload(upload: UploadSession, payload: ByteArray) {
        if (payload.size.toLong() > upload.expectedSize - upload.written) {
            throw IOException("Received more bytes than the declared file size")
        }
        upload.output.write(payload)
        upload.written += payload.size
    }

    private fun finishUpload(upload: UploadSession) {
        if (upload.written != upload.expectedSize) throw IOException("File transfer ended before all bytes arrived")
        upload.output.flush()
        upload.output.close()
        val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        if (contentResolver.update(upload.uri, published, null, null) != 1) {
            throw IOException("Android could not publish the Downloads file")
        }
    }

    private fun abortUpload(upload: UploadSession) {
        runCatching { upload.output.close() }
        runCatching { contentResolver.delete(upload.uri, null, null) }
    }

    private fun writeFrame(output: FileOutputStream, payload: ByteArray) {
        if (payload.isEmpty() || payload.size > MAX_FRAME_SIZE) throw IOException("Invalid response frame")
        val frame = ByteArray(HEADER_SIZE + payload.size)
        ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN).putInt(payload.size).put(payload)
        output.write(frame)
        output.flush()
    }

    private fun errorFrame(message: String): ByteArray =
        ("ERR\t" + message.take(MAX_ERROR_TEXT)).toByteArray(StandardCharsets.UTF_8)

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "USB connection", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun notification(): Notification = Notification.Builder(this, CHANNEL)
        .setContentTitle("PlugFS")
        .setContentText("USB accessory connected")
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .build()

    private data class UploadSession(
        val uri: Uri,
        val output: OutputStream,
        val name: String,
        val expectedSize: Long,
        var written: Long = 0,
    )

    companion object {
        const val MAX_FRAME_SIZE = 4096
        private const val HEADER_SIZE = 4
        private const val PUT_HEADER_SIZE = 14
        private const val MAX_NAME_BYTES = 255
        private const val MAX_ERROR_TEXT = 4000
        private const val CHANNEL = "plugfs-usb"
        private const val TAG = "PlugFS"
        private const val READY = "READY"
        private val PUT_MAGIC = byteArrayOf('P'.code.toByte(), 'U'.code.toByte(), 'T'.code.toByte(), '1'.code.toByte())
        private val DONE = "DONE".toByteArray(StandardCharsets.UTF_8)
    }
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

private fun readFrameLength(buffer: ByteArray): Int =
    ((buffer[0].toInt() and 0xff) shl 24) or
        ((buffer[1].toInt() and 0xff) shl 16) or
        ((buffer[2].toInt() and 0xff) shl 8) or
        (buffer[3].toInt() and 0xff)
