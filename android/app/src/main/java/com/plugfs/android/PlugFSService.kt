package com.plugfs.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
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
import android.os.IBinder
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class PlugFSService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null
    @Volatile private var descriptor: ParcelFileDescriptor? = null
    @Volatile private var debugSocket: java.io.Closeable? = null
    private val handler = Handler(Looper.getMainLooper())
    private var storageConnection: StorageAccess.Connection? = null
    private var activeAccessory: UsbAccessory? = null
    private val usb by lazy { getSystemService(USB_SERVICE) as UsbManager }
    private val detached = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val accessory = activeAccessory ?: return
            if (intent.action == UsbManager.ACTION_USB_ACCESSORY_DETACHED &&
                intent.usbAccessory() == accessory && usb.accessoryList?.contains(accessory) != true
            ) disconnect()
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerReceiver(detached, IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) { disconnect(); return START_NOT_STICKY }
        if (worker?.isAlive == true) return START_NOT_STICKY
        createChannel()
        startForeground(NOTIFICATION_ID, notification("Connecting"))
        if (intent?.action == ACTION_DEBUG_TCP) {
            if (BuildConfig.DEBUG) startDebugClient(intent.getStringExtra("protocolVersion") ?: "1", intent.getBooleanExtra("adbSocket", false))
            else stopIfIdle(startId)
            return START_NOT_STICKY
        }
        val accessory = intent?.usbAccessory()
        if (accessory == null || !usb.hasPermission(accessory) || usb.accessoryList?.contains(accessory) != true) { stopIfIdle(startId); return START_NOT_STICKY }
        val opened = try { usb.openAccessory(accessory) } catch (_: SecurityException) { null }
        if (opened == null) { stopIfIdle(startId); return START_NOT_STICKY }
        descriptor = opened
        activeAccessory = accessory
        Log.i(TAG, "Accessory opened; starting PlugFS protocol loop")
        updateNotification("USB accessory connected")
        running = true
        val connection = if (accessory.version == "2") StorageAccess.begin() else null
        storageConnection = connection
        worker = thread(name = "plugfs-accessory") {
            try {
                val input = FileInputStream(opened.fileDescriptor)
                val output = FileOutputStream(opened.fileDescriptor)
                val version = protocolVersion(accessory)
                when (version) {
                    "bench" -> RawBenchmark.run(input, output, { running }, { runCatching { opened.close() } })
                    "bench-v2" -> RawBenchmark.framed(input, output) { running }
                    else -> processStream(input, output, version, connection, pairComputer = true)
                }
            } catch (error: IOException) {
                Log.i(TAG, "Accessory stream closed", error)
            } finally {
                runCatching { opened.close() }
                connection?.let { StorageAccess.end(it)?.close() }
                handler.post { if (descriptor === opened) { descriptor = null; activeAccessory = null; stopSelf() } }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        endStorageAccess()
        worker?.interrupt()
        runCatching { debugSocket?.close() }
        runCatching { descriptor?.close() }
        descriptor = null
        activeAccessory = null
        unregisterReceiver(detached)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private val protocol by lazy {
        ProtocolSession(MediaStoreUploadStorage(this), object : ProtocolEvents {
            override fun onEcho(size: Int) { Log.i(TAG, "Echoing $size-byte frame") }
            override fun onUploadStarted(upload: Upload) {
                Log.i(TAG, "Receiving ${upload.name} (${upload.expectedSize} bytes)")
                updateUploadNotification(upload, force = true)
            }
            override fun onUploadProgress(upload: Upload) = updateUploadNotification(upload)
            override fun onUploadFinished(upload: Upload) {
                Log.i(TAG, "Saved ${upload.name} (${upload.written} bytes) to Downloads/PlugFS")
                updateNotification("USB accessory connected")
            }
        })
    }

    private fun processStream(
        input: InputStream,
        output: OutputStream,
        version: String,
        connection: StorageAccess.Connection?,
        pairComputer: Boolean = false,
    ) {
        if (version != "2" || connection == null) {
            protocol.process(input, output) { running }
            return
        }
        val read = AtomicLong()
        val written = AtomicLong()
        val status = object : Runnable {
            private var lastText: String? = null

            override fun run() {
                if (!running || storageConnection !== connection) return
                val text = if (connection.session == null) {
                    "Open PlugFS to approve storage access"
                } else {
                    "USB connected · Read ${formatBytes(read.get())} · Wrote ${formatBytes(written.get())}"
                }
                if (text != lastText) {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
                    lastText = text
                }
                handler.postDelayed(this, 1000)
            }
        }
        handler.post(status)
        try {
            val storage = V2Storage({ received, sent ->
                read.addAndGet(received.toLong())
                written.addAndGet(sent.toLong())
            }, if (pairComputer) ComputerPairing(this, connection) else null) { connection.session }
            V2Session(storage).process(input, output) { running }
        } finally {
            handler.removeCallbacks(status)
        }
    }

    private fun formatBytes(bytes: Long): String =
        android.text.format.Formatter.formatShortFileSize(this, bytes)

    private fun protocolVersion(accessory: UsbAccessory): String =
        when (val version = accessory.version) {
            "1" -> "1"
            "2" -> "2"
            "bench", "bench-v2" -> if (BuildConfig.DEBUG) version else throw IOException("Raw benchmark requires a debug build")
            else -> throw IOException("Unsupported accessory protocol version")
        }

    /** Debug-only simulator or ADB reverse bridge. */
    @android.annotation.SuppressLint("NewApi")
    private fun startDebugClient(version: String, adbSocket: Boolean) {
        if (!BuildConfig.DEBUG || worker?.isAlive == true) return
        running = true
        updateNotification("Connecting to debug bridge")
        val connection = if (version == "2") StorageAccess.begin() else null
        storageConnection = connection
        worker = thread(name = "plugfs-debug-tcp") {
            var socket: java.io.Closeable? = null
            try {
                val connected = DebugTransport.open(adbSocket)
                socket = connected.socket
                debugSocket = socket
                Log.i(TAG, if (adbSocket) "ADB bridge connected" else "Debug simulator TCP connected")
                processStream(connected.input, connected.output, version, connection)
            } catch (error: IOException) {
                Log.i(TAG, "Debug bridge closed", error)
            } finally {
                runCatching { socket?.close() }
                if (debugSocket === socket) debugSocket = null
                connection?.let { StorageAccess.end(it)?.close() }
                handler.post {
                    running = false
                    stopSelf()
                }
            }
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "USB connection", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun endStorageAccess() {
        val session = storageConnection?.let(StorageAccess::end)
        storageConnection = null
        if (session != null) thread(name = "plugfs-storage-close") { session.close() }
    }

    private fun disconnect() { running = false; endStorageAccess(); worker?.interrupt(); runCatching { descriptor?.close() }; runCatching { debugSocket?.close() }; stopSelf() }

    private fun stopIfIdle(startId: Int) {
        if (worker?.isAlive != true) stopSelf(startId)
    }

    private fun updateUploadNotification(upload: Upload, force: Boolean = false) {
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
        val settings = PendingIntent.getActivity(this, 0, Intent(this, StorageActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
        .setContentIntent(settings)
        .setContentTitle("PlugFS")
        .setContentText(text)
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setProgress(if (progress == null) 0 else 100, progress ?: 0, false)
        .addAction(Notification.Action.Builder(null, "Disconnect", stop).build())
        .build()
    }

    companion object {
        const val MAX_FRAME_SIZE = ProtocolSession.MAX_FRAME_SIZE
        private const val ACTION_DISCONNECT = "com.plugfs.android.DISCONNECT"
        const val ACTION_DEBUG_TCP = "com.plugfs.android.DEBUG_TCP"
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL = "plugfs-usb"
        private const val TAG = "PlugFS"
    }
}
