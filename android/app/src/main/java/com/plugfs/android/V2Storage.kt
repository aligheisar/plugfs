package com.plugfs.android

import java.io.FileNotFoundException
import java.io.IOException

internal class V2Storage(private val session: () -> StorageSession?) {
    fun execute(request: V2Protocol.Message, frameLimit: Int): V2Protocol.Message {
        val opcode = request.opcode
        val budget = frameLimit - V2Protocol.HEADER_SIZE
        return try {
            if (opcode !in operations) throw StorageFailure(7, "Unsupported operation")
            val input = V2Protocol.BodyReader(request.body)
            val storage = session() ?: throw SecurityException()
            val output = V2Protocol.BodyWriter()
            when (opcode) {
                0x10 -> {
                    val parent = input.validated { id() }
                    val name = input.validated { string() }
                    input.finish()
                    output.raw(encode(storage.lookup(parent, name)))
                }
                0x11 -> output.raw(encode(storage.stat(input.singleId())))
                0x12 -> output.u64(storage.openDirectory(input.singleId()))
                0x13 -> {
                    val handle = input.validated { id() }
                    val cookie = input.validated { u64() }
                    input.finish()
                    val page = storage.readDirectory(handle, cookie, budget - 10, ::encode)
                    output.u64(page.next)
                    output.u16(page.entries.size)
                    page.entries.forEach(output::raw)
                }
                0x14 -> storage.releaseWire(input.singleId(), directory = true)
                0x20 -> output.u64(storage.open(input.singleId(), random = true))
                0x21 -> {
                    val handle = input.validated { id() }
                    val offset = input.validated { u64() }
                    val count = input.validated { u32() }
                    input.finish()
                    require(count in 1..budget.toLong())
                    output.raw(storage.readAt(handle, offset, count.toInt()))
                }
                0x22 -> storage.releaseWire(input.singleId(), directory = false)
                0x3a -> {
                    input.finish()
                    storage.stat()
                }
            }
            response(request, opcode, output.toByteArray())
        } catch (_: SecurityException) {
            error(request, 3, "Storage access denied")
        } catch (_: FileNotFoundException) {
            error(request, 2, "Document not found")
        } catch (_: IllegalArgumentException) {
            error(request, 1, "Invalid operation body")
        } catch (failure: StorageFailure) {
            error(request, failure.code, failure.message.orEmpty())
        } catch (_: IOException) {
            error(request, 8, "Storage I/O failed")
        }
    }

    private fun encode(metadata: StorageSession.Metadata): ByteArray {
        val name = V2Protocol.encodeString(metadata.name)
        if (name.size !in 5..259) throw StorageFailure(8, "Invalid provider document name")
        return V2Protocol.BodyWriter().apply {
            u64(metadata.id)
            u8(if (metadata.directory) 2 else 1)
            u64(metadata.size ?: -1)
            u64(metadata.modifiedMillis ?: -1)
            raw(name)
        }.toByteArray()
    }

    private fun V2Protocol.BodyReader.id(): Long = u64().also { require(it > 0) }
    private fun V2Protocol.BodyReader.singleId(): Long = validated { id().also { requireFinished() } }
    private fun V2Protocol.BodyReader.finish() = validated { requireFinished() }

    private inline fun <T> V2Protocol.BodyReader.validated(block: V2Protocol.BodyReader.() -> T): T =
        try {
            block()
        } catch (error: IOException) {
            throw IllegalArgumentException(error)
        }

    private fun error(request: V2Protocol.Message, code: Long, message: String) =
        response(request, 3, V2Protocol.encodeError(V2Protocol.ErrorBody(code, 0, message)))

    private fun response(request: V2Protocol.Message, opcode: Int, body: ByteArray) =
        V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, opcode, request.requestId, body)

    companion object {
        const val CAPABILITY = 1L
        const val MIN_FRAME = 512
        private val operations = setOf(0x10, 0x11, 0x12, 0x13, 0x14, 0x20, 0x21, 0x22, 0x3a)
        val handleChanges = setOf(0x12, 0x14, 0x20, 0x22)
    }
}
