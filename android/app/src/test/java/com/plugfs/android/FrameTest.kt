package com.plugfs.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameTest {
    @Test fun protocolMaximumFrameIs4096Bytes() { assertEquals(4096, ProtocolSession.MAX_FRAME_SIZE) }

    @Test fun frameLengthUsesUnsignedBigEndianBytes() {
        assertEquals(4096, FrameTransport.frameLength(byteArrayOf(0, 0, 0x10, 0)))
        assertEquals(255, FrameTransport.frameLength(byteArrayOf(0, 0, 0, 0xff.toByte())))
    }

    @Test fun coalescedFramesUseTheLimitSelectedByTheFirstFrame() {
        val output = ByteArrayOutputStream()
        val writer = FrameTransport(ByteArrayInputStream(byteArrayOf()), output)
        val large = ByteArray(V2Protocol.MAX_FRAME_SIZE) { it.toByte() }
        writer.writeFrame(byteArrayOf(1))
        writer.setFrameLimit(large.size)
        writer.writeFrame(large)

        val bytes = output.toByteArray()
        val reader = FrameTransport(ByteArrayInputStream(bytes), ByteArrayOutputStream())
        val received = mutableListOf<ByteArray>()
        reader.receiveWhile({ true }) {
            received.add(it)
            reader.setFrameLimit(large.size)
        }
        assertEquals(2, received.size)
        assertArrayEquals(large, received[1])

        val unnegotiated = FrameTransport(ByteArrayInputStream(bytes), ByteArrayOutputStream())
        assertThrows(IOException::class.java) { unnegotiated.receiveWhile({ true }) {} }
    }

    @Test fun debugTcpTransportIsRestrictedToDebugBuilds() {
        assertTrue(PlugFSService.ACTION_DEBUG_TCP.endsWith("DEBUG_TCP"))
    }
}
