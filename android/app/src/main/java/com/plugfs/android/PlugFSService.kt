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
import android.os.ParcelFileDescriptor
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.util.Log
import android.net.Uri
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread

class PlugFSService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null
    @Volatile private var descriptor: ParcelFileDescriptor? = null
    @Volatile private var debugSocket: java.net.Socket? = null
    private val handler = Handler(Looper.getMainLooper())
    private var activeAccessory: UsbAccessory? = null
    private val detached = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_ACCESSORY_DETACHED && intent.usbAccessory() == activeAccessory) disconnect()
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerReceiver(detached, IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        startForeground(NOTIFICATION_ID, notification("Connecting"))
        if (intent?.action == ACTION_DISCONNECT) { disconnect(); return START_NOT_STICKY }
        if (intent?.action == ACTION_DEBUG_TCP) {
            if (BuildConfig.DEBUG) startDebugTcpClient()
            else stopIfIdle(startId)
            return START_NOT_STICKY
        }
        val accessory = intent?.usbAccessory()
        val manager = getSystemService(USB_SERVICE) as UsbManager
        if (accessory == null || !manager.hasPermission(accessory)) { stopIfIdle(startId); return START_NOT_STICKY }
        synchronized(this) { if (worker?.isAlive == true) return START_NOT_STICKY }
        val opened = try { manager.openAccessory(accessory) } catch (_: SecurityException) { null }
        if (opened == null) { stopIfIdle(startId); return START_NOT_STICKY }
        descriptor = opened
        activeAccessory = accessory
        Log.i(TAG, "Accessory opened; starting PlugFS protocol loop")
        updateNotification("USB accessory connected")
        running = true
        worker = thread(name = "plugfs-accessory") {
            try {
                processStream(FileInputStream(opened.fileDescriptor), FileOutputStream(opened.fileDescriptor))
            } catch (error: IOException) {
                Log.i(TAG, "Accessory stream closed", error)
            } finally {
                runCatching { opened.close() }
                handler.post { if (descriptor === opened) { descriptor = null; activeAccessory = null; stopSelf() } }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        runCatching { debugSocket?.close() }
        runCatching { descriptor?.close() }
        descriptor = null
        activeAccessory = null
        unregisterReceiver(detached)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun processStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(MAX_FRAME_SIZE + HEADER_SIZE)
        var buffered = 0
        var upload: UploadSession? = null
        try {
            while (running) {
                val count = input.read(buffer, buffered, buffer.size - buffered)
                if (count < 0) {
                    if (buffered != 0) throw IOException("Truncated frame")
                    break
                }
                if (count == 0) continue
                buffered += count
                while (buffered >= HEADER_SIZE) {
                    val size = readFrameLength(buffer)
                    if (size !in 1..MAX_FRAME_SIZE) throw IOException("Invalid frame length: $size")
                    val frameSize = HEADER_SIZE + size
                    if (buffered < frameSize) break
                    upload = handleFrame(buffer.copyOfRange(HEADER_SIZE, frameSize), upload, output)
                    val remaining = buffered - frameSize
                    if (remaining > 0) System.arraycopy(buffer, frameSize, buffer, 0, remaining)
                    buffered = remaining
                }
            }
        } finally { upload?.let(::abortUpload) }
    }

    /** Debug-only local emulator bridge. Linux forwards simulator TCP port 45831 here. */
    @android.annotation.SuppressLint("NewApi")
    private fun startDebugTcpClient() {
        if (!BuildConfig.DEBUG || worker?.isAlive == true) return
        running = true
        updateNotification("Connecting to simulator")
        worker = thread(name = "plugfs-debug-tcp") {
            var socket: java.net.Socket? = null
            try {
                socket = DebugTransport.open()
                debugSocket = socket
                val connected = socket
                Log.i(TAG, "Debug simulator TCP connected")
                processStream(connected.getInputStream(), connected.getOutputStream())
            } catch (error: IOException) {
                Log.i(TAG, "Debug simulator TCP closed", error)
            } finally {
                runCatching { socket?.close() }
                if (debugSocket === socket) debugSocket = null
                handler.post {
                    running = false
                    stopSelf()
                }
            }
        }
    }

    private fun handleFrame(payload: ByteArray, upload: UploadSession?, output: OutputStream): UploadSession? {
        if (upload == null) {
            if (!payload.startsWith(PUT_MAGIC)) {
                Log.i(TAG, "Echoing ${payload.size}-byte frame")
                writeFrame(output, payload)
                return null
            }
            return try {
                val session = beginUpload(payload)
                Log.i(TAG, "Receiving ${session.name} (${session.expectedSize} bytes)")
                updateUploadNotification(session, force = true)
                try { writeFrame(output, READY.toByteArray(StandardCharsets.UTF_8)) } catch (error: IOException) {
                    abortUpload(session)
                    throw error
                }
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
                updateNotification("USB accessory connected")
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
            updateUploadNotification(upload)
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
        val removed = runCatching { contentResolver.delete(upload.uri, null, null) == 1 }.getOrDefault(false)
        Log.i(TAG, "Aborted pending upload ${upload.name}; removed=$removed")
    }

    private fun writeFrame(output: OutputStream, payload: ByteArray) {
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

    private fun disconnect() { running = false; worker?.interrupt(); runCatching { descriptor?.close() }; runCatching { debugSocket?.close() }; stopSelf() }

    private fun stopIfIdle(startId: Int) {
        if (worker?.isAlive != true) stopSelf(startId)
    }

    private fun updateUploadNotification(upload: UploadSession, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && upload.written != upload.expectedSize && now - upload.lastNotificationAt < 1000) return
        upload.lastNotificationAt = now
        val percent = if (upload.expectedSize == 0L) 100 else
            ((upload.written.toDouble() / upload.expectedSize) * 100).toInt().coerceIn(0, 100)
        updateNotification("Receiving ${upload.name} · $percent%", percent)
    }

    private fun updateNotification(text: String, progress: Int? = null) {
        handler.post { if (running) startForeground(NOTIFICATION_ID, notification(text, progress)) }
    }

    private fun notification(text: String, progress: Int? = null): Notification {
        val stop = PendingIntent.getService(this, 0, Intent(this, PlugFSService::class.java).setAction(ACTION_DISCONNECT), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
        .setContentTitle("PlugFS")
        .setContentText(text)
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setProgress(if (progress == null) 0 else 100, progress ?: 0, false)
        .addAction(Notification.Action.Builder(null, "Disconnect", stop).build())
        .build()
    }

    private data class UploadSession(
        val uri: Uri,
        val output: OutputStream,
        val name: String,
        val expectedSize: Long,
        var written: Long = 0,
        var lastNotificationAt: Long = 0,
    )

    companion object {
        const val MAX_FRAME_SIZE = 4096
        private const val HEADER_SIZE = 4
        private const val PUT_HEADER_SIZE = 14
        private const val MAX_NAME_BYTES = 255
        private const val MAX_ERROR_TEXT = 4000
        private const val ACTION_DISCONNECT = "com.plugfs.android.DISCONNECT"
        const val ACTION_DEBUG_TCP = "com.plugfs.android.DEBUG_TCP"
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL = "plugfs-usb"
        private const val TAG = "PlugFS"
        private const val READY = "READY"
        private val PUT_MAGIC = byteArrayOf('P'.code.toByte(), 'U'.code.toByte(), 'T'.code.toByte(), '1'.code.toByte())
        private val DONE = "DONE".toByteArray(StandardCharsets.UTF_8)
    }
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

internal fun readFrameLength(buffer: ByteArray): Int =
    ((buffer[0].toInt() and 0xff) shl 24) or
        ((buffer[1].toInt() and 0xff) shl 16) or
        ((buffer[2].toInt() and 0xff) shl 8) or
        (buffer[3].toInt() and 0xff)
