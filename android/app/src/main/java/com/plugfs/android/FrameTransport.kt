package com.plugfs.android

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Framed byte stream for both accessory USB and the debug bridge. */
internal class FrameTransport(private val input: InputStream, private val output: OutputStream) {
    @Volatile private var frameLimit = ProtocolSession.MAX_FRAME_SIZE
    private val outgoing = ByteBuffer.allocate(V2Protocol.MAX_FRAME_SIZE + HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)

    fun setFrameLimit(limit: Int) {
        require(limit in 64..V2Protocol.MAX_FRAME_SIZE)
        frameLimit = limit
    }

    fun receiveWhile(isRunning: () -> Boolean, onFrame: (ByteArray) -> Unit) {
        // Keep reads sized for the USB gadget, regardless of partial frames.
        val buffer = ByteArray(USB_BUFFER_SIZE)
        val header = ByteArray(HEADER_SIZE)
        var filled = 0
        var payload: ByteArray? = null
        while (isRunning()) {
            val count = input.read(buffer)
            if (count < 0) {
                if (filled != 0 || payload != null) throw IOException("Truncated frame")
                break
            }
            var offset = 0
            while (offset < count) {
                val frame = payload
                val target = frame ?: header
                val copied = minOf(target.size - filled, count - offset)
                buffer.copyInto(target, filled, offset, offset + copied)
                offset += copied
                filled += copied
                if (filled == target.size) {
                    filled = 0
                    if (frame == null) {
                        val size = frameLength(header)
                        if (size !in 1..frameLimit) throw IOException("Invalid frame length: $size")
                        payload = ByteArray(size)
                    } else {
                        payload = null
                        onFrame(frame)
                    }
                }
            }
        }
    }

    @Synchronized
    fun writeFrame(payload: ByteArray) {
        if (payload.isEmpty() || payload.size > frameLimit) throw IOException("Invalid response frame")
        outgoing.clear()
        outgoing.putInt(payload.size).put(payload)
        output.write(outgoing.array(), 0, outgoing.position())
        output.flush()
    }

    companion object {
        private const val HEADER_SIZE = 4
        private const val USB_BUFFER_SIZE = 16 * 1024
        fun frameLength(buffer: ByteArray): Int =
            ((buffer[0].toInt() and 0xff) shl 24) or
                ((buffer[1].toInt() and 0xff) shl 16) or
                ((buffer[2].toInt() and 0xff) shl 8) or
                (buffer[3].toInt() and 0xff)
    }
}
