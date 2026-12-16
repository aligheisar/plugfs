package com.plugfs.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager

class PermissionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val accessory = intent.usbAccessory() ?: return
        if (intent.action == ACTION && intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
            context.startForegroundService(Intent(context, AccessoryService::class.java).putExtra(UsbManager.EXTRA_ACCESSORY, accessory))
        }
    }
    companion object { const val ACTION = "com.plugfs.android.USB_PERMISSION" }
}
