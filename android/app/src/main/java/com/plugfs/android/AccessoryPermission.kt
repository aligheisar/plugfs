package com.plugfs.android

import android.app.PendingIntent
import android.hardware.usb.UsbManager
import android.content.Context
import android.content.Intent

internal object AccessoryPermission {
    fun pendingIntent(context: Context, accessory: android.hardware.usb.UsbAccessory): PendingIntent = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java)
            .setAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED)
            .putExtra(UsbManager.EXTRA_ACCESSORY, accessory),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
    )
}
