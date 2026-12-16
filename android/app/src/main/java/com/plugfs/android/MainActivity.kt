package com.plugfs.android

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Bundle

class MainActivity : Activity() {
    private val usb by lazy { getSystemService(USB_SERVICE) as UsbManager }
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); handleAccessory(intent) }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); handleAccessory(intent) }
    private fun handleAccessory(intent: Intent?) {
        val accessory = if (intent?.action == UsbManager.ACTION_USB_ACCESSORY_ATTACHED) {
            intent.usbAccessory()
        } else {
            usb.accessoryList?.firstOrNull()
        } ?: return
        if (usb.hasPermission(accessory)) start(accessory) else usb.requestPermission(accessory, AccessoryPermission.pendingIntent(this))
    }
    private fun start(accessory: UsbAccessory) {
        startForegroundService(Intent(this, AccessoryService::class.java).putExtra(UsbManager.EXTRA_ACCESSORY, accessory))
    }
}
