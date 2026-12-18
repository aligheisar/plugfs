package com.plugfs.android

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Framed byte stream for both accessory USB and the debug bridge. */
internal class FrameTransport(private val input: InputStream, private val output: OutputStream) {
    fun receiveWhile(isRunning: () -> Boolean, onFrame: (ByteArray) -> Unit) {
        val buffer = ByteArray(ProtocolSession.MAX_FRAME_SIZE + HEADER_SIZE)
        var buffered = 0
        while (isRunning()) {
            val count = input.read(buffer, buffered, buffer.size - buffered)
            if (count < 0) {
                if (buffered != 0) throw IOException("Truncated frame")
                break
            }
            if (count == 0) continue
            buffered += count
            while (buffered >= HEADER_SIZE) {
                val size = frameLength(buffer)
                if (size !in 1..ProtocolSession.MAX_FRAME_SIZE) throw IOException("Invalid frame length: $size")
                val frameSize = HEADER_SIZE + size
                if (buffered < frameSize) break
                onFrame(buffer.copyOfRange(HEADER_SIZE, frameSize))
                val remaining = buffered - frameSize
                if (remaining > 0) System.arraycopy(buffer, frameSize, buffer, 0, remaining)
                buffered = remaining
            }
        }
    }

    @Synchronized
    fun writeFrame(payload: ByteArray) {
        if (payload.isEmpty() || payload.size > ProtocolSession.MAX_FRAME_SIZE) throw IOException("Invalid response frame")
        val frame = ByteBuffer.allocate(HEADER_SIZE + payload.size)
            .order(ByteOrder.BIG_ENDIAN).putInt(payload.size).put(payload).array()
        output.write(frame)
        output.flush()
    }

    companion object {
        private const val HEADER_SIZE = 4
        fun frameLength(buffer: ByteArray): Int =
            ((buffer[0].toInt() and 0xff) shl 24) or
                ((buffer[1].toInt() and 0xff) shl 16) or
                ((buffer[2].toInt() and 0xff) shl 8) or
                (buffer[3].toInt() and 0xff)
    }
}
