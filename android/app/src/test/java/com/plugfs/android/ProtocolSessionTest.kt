package com.plugfs.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolSessionTest {
    @Test fun v2NegotiatesAndSupportsGoodbyeAndUnknownOpcodeError() {
        val hello = V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 1, 1, V2Protocol.BodyWriter().apply {
            u8(0); u8(0); u16(0); u32(4096); u32(4); u32(0)
        }.toByteArray())
        val unknown = V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 0x7f, 2, byteArrayOf())
        val goodbye = V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 2, 3, byteArrayOf())
        val wire = frame(V2Protocol.encode(hello)) + frame(V2Protocol.encode(unknown)) + frame(V2Protocol.encode(goodbye))
        val output = ByteArrayOutputStream()
        V2Session().process(ByteArrayInputStream(wire), output) { true }
        val replies = payloads(output.toByteArray()).map(V2Protocol::decode)
        assertEquals(listOf(1, 3, 2), replies.map { it.opcode })
        assertEquals(listOf(1L, 2L, 3L), replies.map { it.requestId })
        assertEquals(7L, V2Protocol.decodeError(replies[1].body).code)
        assertEquals(4096L, V2Protocol.BodyReader(replies[0].body).u8().let { V2Protocol.BodyReader(replies[0].body).also { reader -> reader.u8(); reader.u8(); reader.u16() }.u32() })
    }

    @Test fun echoesBinaryFramesAndSupportsSplitReads() {
        val payload = byteArrayOf(0, 0xff.toByte(), 42)
        val wire = frame(payload)
        val output = ByteArrayOutputStream()
        ProtocolSession(MemoryStorage()).process(ChunkedInput(wire, 2), output) { true }
        assertArrayEquals(wire, output.toByteArray())
    }

    @Test fun handlesEveryHeaderAndPayloadByteAsASeparateReadAndCoalescedFrames() {
        val first = frame(byteArrayOf(0, 0xff.toByte(), 42))
        val second = frame("second".toByteArray())
        val output = ByteArrayOutputStream()
        ProtocolSession(MemoryStorage()).process(ChunkedInput(first + second, 1), output) { true }
        assertArrayEquals(first + second, output.toByteArray())
    }

    @Test fun put1PersistsBytesAndReturnsReadyThenOk() {
        val storage = MemoryStorage()
        val output = ByteArrayOutputStream()
        val bytes = frame(metadata("report.bin", 3)) + frame(byteArrayOf(1, 2, 3)) + frame("DONE".toByteArray())
        ProtocolSession(storage).process(ByteArrayInputStream(bytes), output) { true }
        assertEquals("READY", String(payloadAt(output.toByteArray(), 0)))
        assertEquals("OK\t3", String(payloadAt(output.toByteArray(), 1)))
        assertArrayEquals(byteArrayOf(1, 2, 3), storage.saved)
        assertTrue(storage.finished)
        assertFalse(storage.aborted)
    }

    @Test fun rejectsPathLikeUploadNameAndRepliesWithError() {
        val storage = MemoryStorage()
        val output = ByteArrayOutputStream()
        ProtocolSession(storage).process(ByteArrayInputStream(frame(metadata("../escape", 0))), output) { true }
        assertTrue(String(payloadAt(output.toByteArray(), 0)).startsWith("ERR\t"))
        assertFalse(storage.started)
    }

    @Test fun disconnectAbortsPendingUpload() {
        val storage = MemoryStorage()
        val wire = frame(metadata("incomplete.bin", 9))
        ProtocolSession(storage).process(ByteArrayInputStream(wire), ByteArrayOutputStream()) { true }
        assertTrue(storage.aborted)
    }

    @Test fun truncatedFramesFailAndInvalidLengthsAreRejected() {
        assertIOException { ProtocolSession(MemoryStorage()).process(ByteArrayInputStream(byteArrayOf(0, 0)), ByteArrayOutputStream()) { true } }
        assertIOException { ProtocolSession(MemoryStorage()).process(ByteArrayInputStream(byteArrayOf(0, 0, 0, 0)), ByteArrayOutputStream()) { true } }
    }

    @Test fun partialPayloadFailsOnDisconnectAndAbortsAnActiveUpload() {
        val storage = MemoryStorage()
        val wire = frame(metadata("partial.bin", 2)) + byteArrayOf(0, 0, 0, 2, 1)
        assertIOException { ProtocolSession(storage).process(ByteArrayInputStream(wire), ByteArrayOutputStream()) { true } }
        assertTrue(storage.aborted)
        assertFalse(storage.finished)
    }

    @Test fun cleanDisconnectAndRequestedStopAreHandledWithoutSpin() {
        ProtocolSession(MemoryStorage()).process(ByteArrayInputStream(byteArrayOf()), ByteArrayOutputStream()) { true }
        val input = object : InputStream() {
            override fun read(): Int = error("should not read after stop")
        }
        ProtocolSession(MemoryStorage()).process(input, ByteArrayOutputStream()) { false }
    }

    @Test fun zeroLengthReadDoesNotLoseFollowingFrame() {
        val wire = frame("hello".toByteArray())
        val input = object : ByteArrayInputStream(wire) {
            private var zero = true
            override fun read(target: ByteArray, offset: Int, length: Int): Int {
                if (zero) { zero = false; return 0 }
                return super.read(target, offset, length)
            }
        }
        val output = ByteArrayOutputStream()
        ProtocolSession(MemoryStorage()).process(input, output) { output.size() == 0 }
        assertArrayEquals(wire, output.toByteArray())
    }

    private fun assertIOException(block: () -> Unit) {
        try { block(); throw AssertionError("Expected IOException") } catch (_: IOException) { }
    }

    private fun frame(payload: ByteArray): ByteArray = ByteBuffer.allocate(payload.size + 4)
        .order(ByteOrder.BIG_ENDIAN).putInt(payload.size).put(payload).array()

    private fun metadata(name: String, size: Long): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(14 + nameBytes.size).order(ByteOrder.BIG_ENDIAN)
            .put("PUT1".toByteArray(Charsets.US_ASCII)).putLong(size).putShort(nameBytes.size.toShort()).put(nameBytes).array()
    }

    private fun payloadAt(wire: ByteArray, index: Int): ByteArray {
        var offset = 0
        repeat(index) { offset += 4 + ByteBuffer.wrap(wire, offset, 4).order(ByteOrder.BIG_ENDIAN).int }
        val size = ByteBuffer.wrap(wire, offset, 4).order(ByteOrder.BIG_ENDIAN).int
        return wire.copyOfRange(offset + 4, offset + 4 + size)
    }

    private fun payloads(wire: ByteArray): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < wire.size) {
            val size = ByteBuffer.wrap(wire, offset, 4).order(ByteOrder.BIG_ENDIAN).int
            result += wire.copyOfRange(offset + 4, offset + 4 + size)
            offset += 4 + size
        }
        return result
    }

    private class ChunkedInput(private val bytes: ByteArray, private val chunkSize: Int) : ByteArrayInputStream(bytes) {
        override fun read(target: ByteArray, offset: Int, length: Int): Int = super.read(target, offset, minOf(length, chunkSize))
    }

    private class MemoryStorage : UploadStorage {
        var saved = byteArrayOf()
        var started = false
        var finished = false
        var aborted = false
        override fun begin(metadata: UploadMetadata): Upload {
            started = true
            return MemoryUpload(metadata.name, metadata.expectedSize)
        }
        override fun append(upload: Upload, payload: ByteArray) {
            if (payload.size.toLong() > upload.expectedSize - upload.written) throw IOException("too much data")
            saved += payload
            upload.written += payload.size
        }
        override fun finish(upload: Upload) { finished = true }
        override fun abort(upload: Upload) { aborted = true }
    }

    private data class MemoryUpload(
        override val name: String,
        override val expectedSize: Long,
        override var written: Long = 0,
        override var lastNotificationAt: Long = 0,
    ) : Upload
}
