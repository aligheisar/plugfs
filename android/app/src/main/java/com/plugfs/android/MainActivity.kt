package com.plugfs.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast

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
        try {
            when {
                intent?.hasExtra(UsbManager.EXTRA_PERMISSION_GRANTED) == true &&
                    !intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) ->
                    Toast.makeText(this, "PlugFS USB permission denied", Toast.LENGTH_SHORT).show()
                usb.hasPermission(accessory) -> {
                    startForegroundService(Intent(this, PlugFSService::class.java).putExtra(UsbManager.EXTRA_ACCESSORY, accessory))
                    launchNotificationPrompt()
                }
                usb.accessoryList?.contains(accessory) == true ->
                    usb.requestPermission(accessory, AccessoryPermission.pendingIntent(this, accessory))
            }
        } catch (error: IllegalStateException) {
            Log.i("PlugFS", "USB service start unavailable", error)
        } catch (error: SecurityException) {
            Log.i("PlugFS", "USB permission unavailable", error)
        } finally {
            finish()
        }
    }

    private fun launchNotificationPrompt() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            startActivity(Intent(this, NotificationPermissionActivity::class.java))
        }
    }
}
