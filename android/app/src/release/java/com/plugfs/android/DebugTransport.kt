package com.plugfs.android

import java.io.IOException

internal object DebugTransport {
    fun open(adbSocket: Boolean): DebugConnection = throw IOException("Debug transport is unavailable")
}
