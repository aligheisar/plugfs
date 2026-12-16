package com.plugfs.android

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameTest {
    @Test fun protocolMaximumFrameIs4096Bytes() { assertEquals(4096, AccessoryService.MAX_FRAME_SIZE) }
}
