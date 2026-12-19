package com.plugfs.android

import java.net.InetSocketAddress
import java.net.Socket

internal object DebugTransport {
    fun open(adbSocket: Boolean): DebugConnection {
        if (adbSocket) {
            val socket = android.net.LocalSocket()
            try {
                socket.connect(android.net.LocalSocketAddress("plugfs-v2"))
                if (socket.peerCredentials.uid != 2000) throw java.io.IOException("Expected Android shell peer")
                return DebugConnection(socket, socket.inputStream, socket.outputStream)
            } catch (error: Exception) {
                socket.close()
                throw error
            }
        }
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress("127.0.0.1", 45831), 5000)
            return DebugConnection(socket, socket.getInputStream(), socket.getOutputStream())
        } catch (error: Exception) {
            socket.close()
            throw error
        }
    }
}
