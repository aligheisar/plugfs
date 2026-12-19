package com.plugfs.android

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** Payload codec for the draft v2 envelope. Transport framing and session negotiation remain separate. */
internal object V2Protocol {
    const val HEADER_SIZE = 20
    const val MAX_FRAME_SIZE = 128 * 1024 + 40
    const val MAX_ERROR_MESSAGE_BYTES = 256
    private val MAGIC = byteArrayOf(0x50, 0x46, 0x53, 0x32)

    enum class Kind(val wire: Int) { REQUEST(0), RESPONSE(1), EVENT(2) }

    data class Message(
        val minor: Int,
        val kind: Kind,
        val opcode: Int,
        val requestId: Long,
        val body: ByteArray,
    )

    data class ErrorBody(val code: Long, val detail: Long, val message: String)

    fun encode(message: Message, maxPayloadSize: Int = MAX_FRAME_SIZE): ByteArray {
        validateByte(message.minor, "minor version")
        validateByte(message.opcode, "opcode")
        if (message.kind == Kind.EVENT) require(message.requestId == 0L) { "event request ID must be zero" }
        if (message.kind != Kind.EVENT) require(message.requestId != 0L) { "request ID must be nonzero" }
        if (message.kind == Kind.REQUEST) require(message.opcode != 0x03) { "ERROR is a response opcode" }
        require(message.minor == 0) { "unsupported minor version" }
        require(message.body.size <= Int.MAX_VALUE - HEADER_SIZE) { "body is too large" }
        val size = HEADER_SIZE + message.body.size
        require(maxPayloadSize in HEADER_SIZE..MAX_FRAME_SIZE && size <= maxPayloadSize) { "message exceeds payload limit" }
        return ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
            .put(MAGIC).put(2).put(message.minor.toByte()).put(message.kind.wire.toByte()).put(message.opcode.toByte())
            .putLong(message.requestId).putInt(message.body.size).put(message.body).array()
    }

    @Throws(IOException::class)
    fun decode(payload: ByteArray, maxPayloadSize: Int = MAX_FRAME_SIZE): Message {
        if (maxPayloadSize !in HEADER_SIZE..MAX_FRAME_SIZE || payload.size !in HEADER_SIZE..maxPayloadSize) {
            throw IOException("Invalid v2 payload size")
        }
        val input = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        for (byte in MAGIC) if (input.get() != byte) throw IOException("Invalid v2 magic")
        val major = input.get().toInt() and 0xff
        if (major != 2) throw IOException("Unsupported v2 major version")
        val minor = input.get().toInt() and 0xff
        val kindValue = input.get().toInt() and 0xff
        val kind = Kind.values().firstOrNull { it.wire == kindValue } ?: throw IOException("Unknown v2 message kind")
        val opcode = input.get().toInt() and 0xff
        val requestId = input.long
        if (minor != 0) throw IOException("Unsupported minor version")
        val bodyLength = input.int
        if (bodyLength < 0 || bodyLength != payload.size - HEADER_SIZE) throw IOException("Inconsistent v2 body length")
        if (kind != Kind.EVENT && requestId == 0L) throw IOException("Request ID must be nonzero")
        if (kind == Kind.EVENT && requestId != 0L) throw IOException("Event request ID must be zero")
        if (kind == Kind.REQUEST && opcode == 0x03) throw IOException("ERROR is a response opcode")
        return Message(minor, kind, opcode, requestId, payload.copyOfRange(HEADER_SIZE, payload.size))
    }

    fun encodeError(error: ErrorBody): ByteArray {
        validateU32(error.code, "error code")
        validateU32(error.detail, "error detail")
        val text = encodeUtf8(error.message)
        require(text.size <= MAX_ERROR_MESSAGE_BYTES) { "error message exceeds 256 UTF-8 bytes" }
        return ByteBuffer.allocate(12 + text.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(error.code.toInt()).putInt(error.detail.toInt()).putInt(text.size).put(text).array()
    }

    @Throws(IOException::class)
    fun decodeError(body: ByteArray): ErrorBody {
        if (body.size < 12) throw IOException("Truncated error body")
        val input = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN)
        val code = input.int.toLong() and 0xffff_ffffL
        val detail = input.int.toLong() and 0xffff_ffffL
        val length = input.int
        if (length < 0 || length > MAX_ERROR_MESSAGE_BYTES || length != body.size - 12) throw IOException("Invalid error message length")
        return ErrorBody(code, detail, decodeUtf8(body.copyOfRange(12, body.size)))
    }

    fun encodeU8(value: Int): ByteArray {
        require(value in 0..0xff) { "u8 out of range" }
        return byteArrayOf(value.toByte())
    }

    fun encodeU16(value: Int): ByteArray {
        require(value in 0..0xffff) { "u16 out of range" }
        return ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(value.toShort()).array()
    }

    fun encodeU32(value: Long): ByteArray {
        validateU32(value, "u32")
        return ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value.toInt()).array()
    }

    fun encodeU64(value: Long): ByteArray {
        return ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(value).array()
    }

    fun encodeString(value: String): ByteArray = encodeLengthPrefixed(encodeUtf8(value))
    fun encodeBytes(value: ByteArray): ByteArray = encodeLengthPrefixed(value)

    @Throws(IOException::class)
    fun decodeString(bytes: ByteArray): String {
        val (value, end) = readLengthPrefixed(bytes, 0)
        if (end != bytes.size) throw IOException("Trailing bytes after string")
        return decodeUtf8(value)
    }

    @Throws(IOException::class)
    fun decodeBytes(bytes: ByteArray): ByteArray {
        val (value, end) = readLengthPrefixed(bytes, 0)
        if (end != bytes.size) throw IOException("Trailing bytes after byte array")
        return value
    }

    /** Cursor for composing and reading operation bodies using the primitive encodings. */
    class BodyWriter {
        private val output = ByteArrayOutputStream()
        fun u8(value: Int) { output.write(encodeU8(value)) }
        fun u16(value: Int) { output.write(encodeU16(value)) }
        fun u32(value: Long) { output.write(encodeU32(value)) }
        fun u64(value: Long) { output.write(encodeU64(value)) }
        fun string(value: String) { output.write(encodeString(value)) }
        fun bytes(value: ByteArray) { output.write(encodeBytes(value)) }
        fun raw(value: ByteArray) { output.write(value) }
        fun toByteArray(): ByteArray = output.toByteArray()
    }

    class BodyReader(private val input: ByteArray) {
        private var position = 0
        @Throws(IOException::class) fun u8(): Int = read(1).single().toInt() and 0xff
        @Throws(IOException::class) fun u16(): Int = ByteBuffer.wrap(read(2)).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xffff
        @Throws(IOException::class) fun u32(): Long = ByteBuffer.wrap(read(4)).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffff_ffffL
        @Throws(IOException::class) fun u64(): Long {
            return ByteBuffer.wrap(read(8)).order(ByteOrder.BIG_ENDIAN).long
        }
        @Throws(IOException::class) fun string(): String = decodeUtf8(lengthPrefixed())
        @Throws(IOException::class) fun bytes(): ByteArray = lengthPrefixed()
        @Throws(IOException::class) fun raw(length: Int): ByteArray = read(length)
        fun requireFinished() { if (position != input.size) throw IOException("Trailing bytes in body") }
        private fun lengthPrefixed(): ByteArray {
            val length = u32()
            if (length > Int.MAX_VALUE) throw IOException("Length exceeds implementation limit")
            return read(length.toInt())
        }
        private fun read(length: Int): ByteArray {
            if (length < 0 || length > input.size - position) throw IOException("Truncated body")
            return input.copyOfRange(position, position + length).also { position += length }
        }
    }

    private fun encodeLengthPrefixed(bytes: ByteArray): ByteArray {
        if (bytes.size < 0) throw IllegalArgumentException("Length out of range")
        return ByteBuffer.allocate(4 + bytes.size).order(ByteOrder.BIG_ENDIAN).putInt(bytes.size).put(bytes).array()
    }

    @Throws(IOException::class)
    private fun readLengthPrefixed(bytes: ByteArray, offset: Int): Pair<ByteArray, Int> {
        if (bytes.size - offset < 4) throw IOException("Truncated length prefix")
        val length = ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.BIG_ENDIAN).int
        if (length < 0 || length != bytes.size - offset - 4) throw IOException("Invalid length-prefixed value")
        return bytes.copyOfRange(offset + 4, bytes.size) to bytes.size
    }

    private fun encodeUtf8(value: String): ByteArray = try {
        val buffer = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value))
        ByteArray(buffer.remaining()).also(buffer::get)
    } catch (error: CharacterCodingException) { throw IllegalArgumentException("Invalid UTF-8 string", error) }

    @Throws(IOException::class)
    private fun decodeUtf8(bytes: ByteArray): String = try {
        StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (error: CharacterCodingException) { throw IOException("Invalid UTF-8", error) }

    private fun validateByte(value: Int, name: String) { require(value in 0..0xff) { "$name out of range" } }
    private fun validateU32(value: Long, name: String) { require(value in 0..0xffff_ffffL) { "$name out of range" } }
}
