package com.plugfs.android

import java.io.FileNotFoundException
import java.io.IOException

internal class V2Storage(
    private val transferred: (read: Int, written: Int) -> Unit = { _, _ -> },
    private val pairing: ComputerPairing? = null,
    private val session: () -> StorageSession?,
) {
    fun execute(request: V2Protocol.Message, frameLimit: Int, writeEnabled: Boolean = false): V2Protocol.Message {
        val opcode = request.opcode
        val budget = frameLimit - V2Protocol.HEADER_SIZE
        return try {
            if (pairing != null && opcode in setOf(ComputerPairing.CHALLENGE, ComputerPairing.PROOF)) {
                val body = if (opcode == ComputerPairing.CHALLENGE) pairing.challenge(request.body) else pairing.verify(request.body)
                return response(request, opcode, body)
            }
            if (opcode !in operations) throw StorageFailure(7, "Unsupported operation")
            if (opcode in writeOperations && !writeEnabled) throw StorageFailure(7, "Write capability was not negotiated")
            val input = V2Protocol.BodyReader(request.body)
            val storage = session() ?: throw SecurityException()
            if (opcode == 0x21) {
                val handle = input.validated { id() }
                val offset = input.validated { u64() }
                val count = input.validated { u32() }
                input.finish()
                require(count in 1..budget.toLong())
                val data = storage.readAt(handle, offset, count.toInt())
                transferred(data.size, 0)
                return response(request, opcode, data)
            }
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
                0x22 -> storage.releaseWire(input.singleId(), directory = false)
                0x23 -> {
                    val id = input.validated { id() }
                    val flags = input.flags(3)
                    input.finish()
                    output.u64(storage.openWrite(id, flags and 1 != 0, flags and 2 != 0))
                }
                0x30, 0x36 -> {
                    val parent = input.validated { id() }
                    val name = input.validated { string() }
                    val append = opcode == 0x30 && input.flags(1) != 0
                    input.finish()
                    val (entry, handle) = storage.create(parent, name, opcode == 0x36, append)
                    if (handle != null) output.u64(handle)
                    output.raw(encode(entry))
                }
                0x31 -> {
                    val handle = input.validated { id() }
                    val offset = input.validated { u64() }
                    val count = input.validated { u32() }
                    require(count in 1..(budget - 20).toLong())
                    val data = input.validated { raw(count.toInt()) }
                    input.finish()
                    val written = storage.write(handle, offset, data)
                    transferred(0, written)
                    output.u32(written.toLong())
                }
                0x32, 0x35 -> {
                    val id = input.validated { id() }
                    val size = input.validated { u64() }
                    val handle = if (opcode == 0x35) input.validated { u64() } else 0
                    require(handle >= 0)
                    input.finish()
                    output.raw(encode(storage.resize(id, size, handle)))
                }
                0x33, 0x34 -> storage.flush(input.singleId(), opcode == 0x34)
                0x37, 0x38 -> {
                    val parent = input.validated { id() }
                    val name = input.validated { string() }
                    input.finish()
                    storage.remove(parent, name, opcode == 0x37)
                }
                0x3d -> storage.syncDirectory(input.singleId())
                0x39, 0x3c -> {
                    val parent = input.validated { id() }
                    val name = input.validated { string() }
                    val destination = input.validated { id() }
                    val newName = input.validated { string() }
                    input.finish()
                    storage.rename(parent, name, destination, newName, noReplace = opcode == 0x3c)
                }
                0x3b -> {
                    input.finish()
                    storage.checkWritable()
                }
                0x3e -> {
                    input.finish()
                    storage.checkExclusiveWorkspace()
                }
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

    private fun V2Protocol.BodyReader.flags(mask: Int) = validated { u8().also { require(it and mask == it) } }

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
        const val WRITE_CAPABILITY = 2L
        const val MIN_FRAME = 512
        const val MIN_WRITE_FRAME = 554
        private val writeOperations = (0x30..0x39).toSet() + setOf(0x23, 0x3b, 0x3c, 0x3d)
        private val operations = writeOperations + setOf(0x10, 0x11, 0x12, 0x13, 0x14, 0x20, 0x21, 0x22, 0x3a, 0x3e)
        val handleChanges = writeOperations + setOf(0x12, 0x14, 0x20, 0x22)
    }
}
