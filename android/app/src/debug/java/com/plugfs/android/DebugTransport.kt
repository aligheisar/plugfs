package com.plugfs.android

import java.net.InetSocketAddress
import java.net.Socket

internal object DebugTransport {
    fun open(): Socket {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress("127.0.0.1", 45831), 5000)
            return socket
        } catch (error: Exception) {
            socket.close()
            throw error
        }
    }
}
