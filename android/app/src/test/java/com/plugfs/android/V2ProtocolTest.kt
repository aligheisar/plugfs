package com.plugfs.android

import java.io.IOException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class V2ProtocolTest {
    @Test fun sessionReturnsUnsupportedOperationForUnknownOpcode() {
        val requests = listOf(helloRequest(1), V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 0x7f, 2, byteArrayOf()))
        val output = runSession(requests)
        val replies = decodeFrames(output)
        assertEquals(listOf(1, 3), replies.map { it.opcode })
        assertEquals(2L, replies[1].requestId)
        assertEquals(7L, V2Protocol.decodeError(replies[1].body).code)
    }

    @Test fun cancellationReturnsAValidResponseAndRejectsZeroTarget() {
        val cancel = V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 4, 2, hex("00 00 00 00 00 00 00 01"))
        val replies = decodeFrames(runSession(listOf(helloRequest(1), cancel)))
        assertEquals(4, replies.last().opcode)
        assertArrayEquals(byteArrayOf(1), replies.last().body)
        assertSessionFails(listOf(helloRequest(1), cancel.copy(body = ByteArray(8))))
    }

    @Test fun sessionRejectsMalformedControlMessagesAndOutOfOrderIds() {
        val invalidHello = helloRequest(1).copy(body = V2Protocol.BodyWriter().apply {
            u8(1); u8(0); u16(0); u32(4096); u32(1); u32(0)
        }.toByteArray())
        assertSessionFails(listOf(invalidHello))
        assertSessionFails(listOf(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 2, 1, byteArrayOf())))
        assertSessionFails(listOf(helloRequest(1), V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 2, 2, byteArrayOf(0))))
        assertSessionFails(listOf(helloRequest(1), V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 0x04, 2, ByteArray(7))))
        assertSessionFails(listOf(helloRequest(1), goodbyeRequest(1)))
    }

    @Test fun sessionAcceptsMaximumUnsignedRequestIdButRejectsFollowingIds() {
        val max = helloRequest(-1L)
        assertSessionFails(listOf(max, goodbyeRequest(1)))
        assertEquals(1, decodeFrames(runSession(listOf(max))).size)
    }

    @Test fun headerMatchesWireLayoutAndRoundTrips() {
        val message = V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 0x10, 0x0102030405060708, byteArrayOf(0xaa.toByte(), 0xbb.toByte()))
        val encoded = V2Protocol.encode(message)
        assertArrayEquals(hex("50 46 53 32 02 00 00 10 01 02 03 04 05 06 07 08 00 00 00 02 aa bb"), encoded)
        assertMessageEquals(message, V2Protocol.decode(encoded))
    }

    @Test fun supportsEmptyResponseAndZeroIdEvent() {
        val response = V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, 2, 1, byteArrayOf())
        assertMessageEquals(response, V2Protocol.decode(V2Protocol.encode(response)))
        val event = V2Protocol.Message(0, V2Protocol.Kind.EVENT, 2, 0, byteArrayOf())
        assertMessageEquals(event, V2Protocol.decode(V2Protocol.encode(event)))
    }

    @Test fun rejectsMalformedEnvelopeAndIds() {
        val valid = V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 1, 1, byteArrayOf()))
        assertDecodeFails(byteArrayOf(1, 2, 3))
        assertDecodeFails(valid.copyOf(19))
        assertDecodeFails(valid.copyOf().also { it[0] = 0 })
        assertDecodeFails(valid.copyOf().also { it[4] = 3 })
        assertDecodeFails(valid.copyOf().also { it[6] = 3 })
        assertDecodeFails(valid.copyOf().also { it[19] = 1 })
        assertDecodeFails(valid.copyOf().also { for (index in 8..15) it[index] = 0 })
        assertDecodeFails(valid + byteArrayOf(1), 20)
        assertDecodeFails(valid.copyOf().also { it[7] = 3; it[6] = 0 })
        assertEncodeFails { V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 1, 0, byteArrayOf())) }
        assertEncodeFails { V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.EVENT, 1, 2, byteArrayOf())) }
        assertEncodeFails { V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 3, 1, byteArrayOf())) }
        assertEncodeFails { V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, 1, 1, ByteArray(V2Protocol.MAX_FRAME_SIZE - V2Protocol.HEADER_SIZE + 1))) }
    }

    @Test fun acceptsNegotiatedLimitsAndRejectsBadPayloadLimitArguments() {
        val payload = V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 1, 1, byteArrayOf()))
        assertDecodeFails(payload, V2Protocol.HEADER_SIZE - 1)
        assertDecodeFails(payload, V2Protocol.MAX_FRAME_SIZE + 1)
        assertEncodeFails { V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 1, 1, byteArrayOf()), 19) }
    }

    @Test fun unsignedPrimitivesAndLengthPrefixedValuesUseBigEndianBytes() {
        val body = V2Protocol.BodyWriter().apply {
            u8(0xff); u16(0x1234); u32(0x89abcdefL); u64(0x0102030405060708)
            string("é"); bytes(byteArrayOf(0, 0xff.toByte()))
        }.toByteArray()
        assertArrayEquals(hex("ff 12 34 89 ab cd ef 01 02 03 04 05 06 07 08 00 00 00 02 c3 a9 00 00 00 02 00 ff"), body)
        val reader = V2Protocol.BodyReader(body)
        assertEquals(255, reader.u8())
        assertEquals(0x1234, reader.u16())
        assertEquals(0x89abcdefL, reader.u32())
        assertEquals(0x0102030405060708L, reader.u64())
        assertEquals("é", reader.string())
        assertArrayEquals(byteArrayOf(0, 0xff.toByte()), reader.bytes())
        reader.requireFinished()
    }

    @Test fun decodesFullUnsignedU32AndU64BitPatterns() {
        val reader = V2Protocol.BodyReader(hex("ff ff ff ff"))
        assertEquals(0xffff_ffffL, reader.u32())
        assertArrayEquals(hex("ff ff ff ff ff ff ff ff"), V2Protocol.encodeU64(-1))
        val u64 = V2Protocol.BodyReader(hex("ff ff ff ff ff ff ff ff"))
        assertEquals(-1L, u64.u64())
    }

    @Test fun sharedVectorsAreConsumed() {
        val vectors = File("../../protocol/v2-vectors.txt").readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(vectors.isNotEmpty())
        for (line in vectors) {
            val fields = line.split('|')
            val valid = fields[1] == "valid"
            val payload = fields[2].chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            if (valid) V2Protocol.decode(payload) else assertDecodeFails(payload)
        }
    }

    @Test fun rejectsTruncatedLengthsInvalidUtf8AndTrailingBytes() {
        assertDecodeFailsBody(hex("00 00 00")) { it.string() }
        assertDecodeFailsBody(hex("00 00 00 02 61")) { it.string() }
        assertDecodeFailsBody(hex("00 00 00 01 ff")) { it.string() }
        assertDecodeFailsBody(hex("00 00 00 01 61 00")) { it.string(); it.requireFinished() }
        assertDecodeFailsBody(hex("00 00 00 00 01")) { it.requireFinished() }
        assertIOException { V2Protocol.decodeString(hex("00 00 00 01 ff")) }
    }

    @Test fun structuredErrorsPreserveUnsignedCodesAndStrictUtf8() {
        val error = V2Protocol.ErrorBody(0xffff_ffffL, 0x12345678, "disk full: 空")
        val encoded = V2Protocol.encodeError(error)
        assertArrayEquals(hex("ff ff ff ff 12 34 56 78 00 00 00 0e 64 69 73 6b 20 66 75 6c 6c 3a 20 e7 a9 ba"), encoded)
        assertEquals(error, V2Protocol.decodeError(encoded))
        assertDecodeFailsError(hex("00 00 00 01 00 00 00 00 00 00 00 01 ff"))
        assertDecodeFailsError(hex("00 00 00 01 00 00 00 00 00 00 00 00 00"))
        assertEncodeFails { V2Protocol.encodeError(V2Protocol.ErrorBody(1, 0, "é".repeat(129))) }
        assertDecodeFailsError(hex("00 00 00 01 00 00 00 00 00 00 01 01"))
        assertEncodeFails { V2Protocol.encodeError(V2Protocol.ErrorBody(-1, 0, "bad")) }
    }

    private fun assertMessageEquals(expected: V2Protocol.Message, actual: V2Protocol.Message) {
        assertEquals(expected.minor, actual.minor)
        assertEquals(expected.kind, actual.kind)
        assertEquals(expected.opcode, actual.opcode)
        assertEquals(expected.requestId, actual.requestId)
        assertArrayEquals(expected.body, actual.body)
    }

    private fun helloRequest(id: Long) = V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 1, id,
        V2Protocol.BodyWriter().apply { u8(0); u8(0); u16(0); u32(4096); u32(1); u32(0) }.toByteArray())

    private fun goodbyeRequest(id: Long) = V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 2, id, byteArrayOf())

    private fun runSession(messages: List<V2Protocol.Message>, waitForReplies: Boolean = true): ByteArray {
        val wire = messages.fold(byteArrayOf()) { acc, message -> acc + frame(V2Protocol.encode(message)) }
        val output = ByteArrayOutputStream()
        val replies = java.util.concurrent.CountDownLatch(messages.size)
        val input = object : ByteArrayInputStream(wire) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(bytes, offset, length)
                if (count < 0 && waitForReplies) check(replies.await(3, java.util.concurrent.TimeUnit.SECONDS))
                return count
            }
        }
        val notifyingOutput = object : java.io.FilterOutputStream(output) {
            override fun flush() { super.flush(); replies.countDown() }
        }
        V2Session().process(input, notifyingOutput) { true }
        return output.toByteArray()
    }

    private fun assertSessionFails(messages: List<V2Protocol.Message>) {
        try { runSession(messages, false); fail("Expected IOException") } catch (_: IOException) { }
    }

    private fun decodeFrames(wire: ByteArray): List<V2Protocol.Message> {
        val result = mutableListOf<V2Protocol.Message>()
        var offset = 0
        while (offset < wire.size) {
            val size = ((wire[offset].toInt() and 0xff) shl 24) or ((wire[offset + 1].toInt() and 0xff) shl 16) or
                ((wire[offset + 2].toInt() and 0xff) shl 8) or (wire[offset + 3].toInt() and 0xff)
            result += V2Protocol.decode(wire.copyOfRange(offset + 4, offset + 4 + size))
            offset += 4 + size
        }
        return result
    }

    private fun frame(payload: ByteArray): ByteArray = byteArrayOf(
        (payload.size ushr 24).toByte(), (payload.size ushr 16).toByte(), (payload.size ushr 8).toByte(), payload.size.toByte(),
    ) + payload

    private fun assertDecodeFails(bytes: ByteArray, limit: Int = V2Protocol.MAX_FRAME_SIZE) = assertIOException { V2Protocol.decode(bytes, limit) }
    private fun assertDecodeFailsError(bytes: ByteArray) = assertIOException { V2Protocol.decodeError(bytes) }
    private fun assertDecodeFailsBody(bytes: ByteArray, read: (V2Protocol.BodyReader) -> Unit) = assertIOException {
        read(V2Protocol.BodyReader(bytes))
    }

    private fun assertIOException(block: () -> Unit) {
        try { block(); fail("Expected IOException") } catch (_: IOException) { }
    }

    private fun assertEncodeFails(block: () -> Unit) {
        try { block(); fail("Expected IllegalArgumentException") } catch (_: IllegalArgumentException) { }
    }

    private fun hex(value: String): ByteArray = value.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()
}
