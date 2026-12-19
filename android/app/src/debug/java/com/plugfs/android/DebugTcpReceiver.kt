package com.plugfs.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Debug-build entry point for the emulator's forwarded loopback TCP bridge. */
class DebugTcpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (BuildConfig.DEBUG) {
            context.startForegroundService(Intent(context, PlugFSService::class.java).setAction(PlugFSService.ACTION_DEBUG_TCP)
                .putExtra("protocolVersion", intent.getStringExtra("protocolVersion"))
                .putExtra("adbSocket", intent.getBooleanExtra("adbSocket", false)))
        }
    }
}
