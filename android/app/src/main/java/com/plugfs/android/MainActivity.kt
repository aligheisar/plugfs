package com.plugfs.android

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper

class MainActivity : Activity() {
    private val usb by lazy { getSystemService(USB_SERVICE) as UsbManager }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG && (intent?.action == Intent.ACTION_MAIN ||
                (intent?.action == Intent.ACTION_VIEW && intent?.data?.scheme == "plugfs-debug" && intent?.data?.host in setOf("v1", "v2")))) {
            val version = if (intent?.data?.host == "v2") "2" else "1"
            sendBroadcast(Intent(PlugFSService.ACTION_DEBUG_TCP).setPackage(packageName).putExtra("protocolVersion", version)
                .putExtra("adbSocket", version == "2" && intent.getBooleanExtra("adbSocket", false)))
            Handler(Looper.getMainLooper()).postDelayed({ finish() }, 1000)
            return
        }
        handleAccessory(intent)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); handleAccessory(intent) }

    private fun handleAccessory(intent: Intent?) {
        val accessory = if (intent?.action == UsbManager.ACTION_USB_ACCESSORY_ATTACHED) {
            intent.usbAccessory()
        } else {
            usb.accessoryList?.firstOrNull()
        } ?: run { finish(); return }
        val requestIntent = intent ?: return
        if (requestIntent.hasExtra(UsbManager.EXTRA_PERMISSION_GRANTED)) {
            if (requestIntent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && usb.hasPermission(accessory)) {
                start(accessory)
                launchNotificationPrompt()
                finish()
            } else finish()
            return
        }
        if (usb.hasPermission(accessory)) {
            start(accessory)
            launchNotificationPrompt()
            finish()
        } else {
            usb.requestPermission(accessory, AccessoryPermission.pendingIntent(this, accessory))
            finish()
        }
    }

    private fun start(accessory: UsbAccessory) {
        startForegroundService(Intent(this, PlugFSService::class.java).putExtra(UsbManager.EXTRA_ACCESSORY, accessory))
    }

    private fun launchNotificationPrompt() {
        startActivity(Intent(this, NotificationPermissionActivity::class.java))
    }
}
