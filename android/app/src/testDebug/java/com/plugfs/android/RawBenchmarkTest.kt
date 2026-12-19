package com.plugfs.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

class RawBenchmarkTest {
    @Test
    fun verifiesUploadAndReturnsCompletion() {
        val payload = upload()
        val out = ByteArrayOutputStream()
        RawBenchmark.run(accessory(command(1, 0) + payload + byteArrayOf(1)), out, { true }, {
            throw AssertionError("Unexpected abort")
        }, { 0L })
        assertEquals(24, out.size())
        assertArrayEquals("PFB1PFB1".toByteArray(), out.toByteArray().copyOf(8))
    }

    @Test
    fun abortsOnCorruptionAndPartialUpload() {
        val corrupted = upload().apply { this[16384] = 0 }
        for (payload in listOf(corrupted, upload().copyOf(16383))) {
            var aborted = false
            val out = ByteArrayOutputStream()
            assertThrows(IOException::class.java) {
                RawBenchmark.run(accessory(command(1, 0) + payload), out, { true }, {
                    aborted = true
                }, { 0L })
            }
            assertTrue(aborted)
            assertArrayEquals("PFB1".toByteArray(), out.toByteArray())
        }
    }

    @Test
    fun rejectsMalformedCommandWithoutSendingData() {
        val out = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            RawBenchmark.run(ByteArrayInputStream(command(0, 1025)), out, { true }, {}, { 0L })
        }
        assertEquals(0, out.size())
    }

    private fun accessory(bytes: ByteArray) = object : ByteArrayInputStream(bytes) {
        override fun read(buffer: ByteArray): Int = read(buffer, 0, if (pos == 0) 16 else buffer.size)
    }

    private fun command(up: Int, down: Int): ByteArray =
        ByteBuffer.allocate(16).put("PFB1".toByteArray()).putInt(up).putInt(down).putInt(16384).array()

    private fun upload() = ByteArray(1024 * 1024) { offset ->
        val i = offset % 16384
        if (i < 4) ((offset / 16384) ushr (8 * i)).toByte()
        else (i * 13 + (i ushr 8) * 31).toByte()
    }
}
