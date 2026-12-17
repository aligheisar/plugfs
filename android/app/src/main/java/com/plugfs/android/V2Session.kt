package com.plugfs.android

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Minimal v2 control session. Android is the responder; unsupported operations fail explicitly. */
internal class V2Session {
    fun process(input: InputStream, output: OutputStream, isRunning: () -> Boolean) {
        val transport = FrameTransport(input, output)
        var established = false
        var lastRequestId = 0L
        var hasRequestId = false
        var frameLimit = V2Protocol.MAX_FRAME_SIZE
        var closed = false
        transport.receiveWhile({ isRunning() && !closed }) { payload ->
            if (closed) throw IOException("Frame after GOODBYE")
            if (payload.size > frameLimit) throw IOException("Frame exceeds negotiated limit")
            val message = V2Protocol.decode(payload)
            if (message.kind != V2Protocol.Kind.REQUEST) throw IOException("Expected v2 request")
            if (hasRequestId && java.lang.Long.compareUnsigned(message.requestId, lastRequestId) <= 0) {
                throw IOException("Request IDs must increase")
            }
            lastRequestId = message.requestId
            hasRequestId = true
            when (message.opcode) {
                HELLO -> {
                    if (established || message.body.size != HELLO_BODY_SIZE) throw IOException("Invalid HELLO")
                    val body = message.body
                    val minMinor = body[0].toInt() and 0xff
                    val maxMinor = body[1].toInt() and 0xff
                    if (minMinor > maxMinor || minMinor > 0 || body[2] != 0.toByte() || body[3] != 0.toByte()) {
                        throw IOException("Unsupported HELLO version or reserved value")
                    }
                    val peerFrame = readU32(body, 4)
                    val peerRequests = readU32(body, 8)
                    val caps = readU32(body, 12)
                    val effectiveFrame = minOf(peerFrame, V2Protocol.MAX_FRAME_SIZE.toLong()).toInt()
                    val effectiveRequests = minOf(peerRequests, 1L).toInt()
                    if (peerFrame == 0L || peerRequests == 0L || effectiveFrame < 64 || effectiveRequests < 1) {
                        throw IOException("Invalid HELLO limits")
                    }
                    transport.writeFrame(V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, HELLO, message.requestId,
                        V2Protocol.BodyWriter().apply { u8(0); u8(0); u16(0); u32(effectiveFrame.toLong()); u32(effectiveRequests.toLong()); u32(caps and 0L) }.toByteArray()), effectiveFrame))
                    frameLimit = effectiveFrame
                    established = true
                }
                GOODBYE -> {
                    if (!established || message.body.isNotEmpty()) throw IOException("Invalid GOODBYE")
                    transport.writeFrame(V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, GOODBYE, message.requestId, byteArrayOf())))
                    closed = true
                }
                0x04 -> {
                    if (!established || message.body.size != 8 || message.body.all { it == 0.toByte() }) {
                        throw IOException("Invalid CANCEL")
                    }
                    transport.writeFrame(V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, 0x04, message.requestId, byteArrayOf(1)), frameLimit))
                }
                else -> {
                    if (!established) throw IOException("HELLO required")
                    val body = V2Protocol.encodeError(V2Protocol.ErrorBody(UNSUPPORTED_OPERATION, 0, "Unsupported operation"))
                    transport.writeFrame(V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, ERROR, message.requestId, body), frameLimit))
                }
            }
        }
    }

    private fun readU32(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xff) shl 24) or ((bytes[offset + 1].toLong() and 0xff) shl 16) or
            ((bytes[offset + 2].toLong() and 0xff) shl 8) or (bytes[offset + 3].toLong() and 0xff)

    companion object {
        private const val HELLO = 0x01
        private const val GOODBYE = 0x02
        private const val ERROR = 0x03
        private const val HELLO_BODY_SIZE = 16
        private const val UNSUPPORTED_OPERATION = 7L
    }
}
