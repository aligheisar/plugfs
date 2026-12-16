package com.plugfs.android

import android.app.PendingIntent
import android.content.Context
import android.content.Intent

internal object AccessoryPermission {
    fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, PermissionReceiver::class.java).setAction(PermissionReceiver.ACTION),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
    )
}
