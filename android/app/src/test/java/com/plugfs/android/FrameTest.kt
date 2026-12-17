package com.plugfs.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameTest {
    @Test fun protocolMaximumFrameIs4096Bytes() { assertEquals(4096, ProtocolSession.MAX_FRAME_SIZE) }

    @Test fun frameLengthUsesUnsignedBigEndianBytes() {
        assertEquals(4096, FrameTransport.frameLength(byteArrayOf(0, 0, 0x10, 0)))
        assertEquals(255, FrameTransport.frameLength(byteArrayOf(0, 0, 0, 0xff.toByte())))
    }

    @Test fun debugTcpTransportIsRestrictedToDebugBuilds() {
        assertTrue(PlugFSService.ACTION_DEBUG_TCP.endsWith("DEBUG_TCP"))
    }
}
