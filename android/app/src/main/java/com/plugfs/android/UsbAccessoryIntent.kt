package com.plugfs.android

import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build

@Suppress("DEPRECATION")
internal fun Intent.usbAccessory(): UsbAccessory? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
    } else {
        getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
    }
