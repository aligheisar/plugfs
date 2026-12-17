package com.plugfs.android

import java.io.IOException
import java.net.Socket

internal object DebugTransport {
    fun open(): Socket = throw IOException("Debug transport is unavailable")
}
