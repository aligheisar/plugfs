package com.plugfs.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager

class PermissionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val accessory = intent.usbAccessory() ?: return
        if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
            val service = Intent(context, PlugFSService::class.java)
                .putExtra(UsbManager.EXTRA_ACCESSORY, accessory)
            context.startForegroundService(service)
        }
    }
    companion object {
        const val ACTION = "com.plugfs.android.USB_PERMISSION"
    }
}
