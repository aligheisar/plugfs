package com.plugfs.android

import java.io.FileInputStream
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class V2StorageTest {
    @Test
    fun paginatedMetadataPreservesEveryEntryAcrossSmallFrames() {
        val entries = (1..5000).map { StorageEntry("$it", "file-$it", false, it.toLong(), null) }
        val tree = TestTree(entries)
        StorageSession(tree) { true }.use { session ->
            val dispatcher = V2Storage { session }
            val handle = V2Protocol.BodyReader(dispatcher.call(0x12) { u64(1) }.body).u64()
            var cookie = 0L
            val names = mutableListOf<String>()
            do {
                val response = dispatcher.call(0x13) { u64(handle); u64(cookie) }
                assertEquals(0x13, response.opcode)
                assertTrue(V2Protocol.encode(response).size <= 512)
                val page = V2Protocol.BodyReader(response.body)
                cookie = page.u64()
                repeat(page.u16()) {
                    assertTrue(page.u64() > 1)
                    assertEquals(1, page.u8())
                    assertEquals(names.size + 1L, page.u64())
                    assertEquals(-1L, page.u64())
                    names += page.string()
                }
                page.requireFinished()
                if (cookie != 0L) assertEquals(names.size.toLong(), cookie)
            } while (cookie != 0L)
            assertEquals(entries.map { it.name }, names)
            assertEquals(1, tree.enumerations)
            assertEquals(0x14, dispatcher.call(0x14) { u64(handle) }.opcode)
            assertEquals(9L, dispatcher.call(0x13) { u64(handle); u64(0) }.errorCode())
        }
    }

    @Test
    fun readsSeekInBothDirectionsAndRejectRevokedAccess() {
        val bytes = ByteArray(8000) { (it % 239).toByte() }
        val file = Files.createTempFile("plugfs-read", ".tmp").toFile()
        try {
            file.writeBytes(bytes)
            var authorized = false
            val entry = StorageEntry("file", "fixture", false, bytes.size.toLong(), null)
            val tree = object : TestTree(listOf(entry)) {
                override fun openRandom(key: String) = FileInputStream(file)
            }
            StorageSession(tree) { authorized }.use { session ->
                val dispatcher = V2Storage { session }
                assertEquals(3L, dispatcher.call(0x3a).errorCode())
            }
            authorized = true
            StorageSession(tree) { authorized }.use { session ->
                val dispatcher = V2Storage { session }
                val id = V2Protocol.BodyReader(dispatcher.call(0x10) { u64(1); string("fixture") }.body).u64()
                val handle = V2Protocol.BodyReader(dispatcher.call(0x20) { u64(id) }.body).u64()
                for (offset in listOf(7900, 0, 6000, 8000)) {
                    val response = dispatcher.call(0x21) { u64(handle); u64(offset.toLong()); u32(300) }
                    assertEquals(0x21, response.opcode)
                    assertArrayEquals(bytes.copyOfRange(offset, minOf(offset + 300, bytes.size)), response.body)
                }
                assertEquals(1L, dispatcher.call(0x21) { u64(handle); u64(0); u32(493) }.errorCode())
                assertEquals(1L, dispatcher.call(0x22) { u64(handle); u8(0) }.errorCode())
                authorized = false
                assertEquals(3L, dispatcher.call(0x21) { u64(handle); u64(0); u32(1) }.errorCode())
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun positionedReadUsesOpenDescriptorAndRechecksGrantAfterIo() {
        val bytes = ByteArray(128 * 1024) { it.toByte() }
        val file = Files.createTempFile("plugfs-large", ".bin").toFile()
        try {
            file.writeBytes(bytes)
            var checksUntilRevocation = Int.MAX_VALUE
            var opened = false
            val tree = object : TestTree(listOf(StorageEntry("file", "fixture", false, bytes.size.toLong(), null))) {
                override fun checkGrant() {
                    if (--checksUntilRevocation == 0) throw SecurityException()
                }
                override fun stat(key: String): StorageEntry {
                    check(!opened)
                    return super.stat(key)
                }
                override fun openRandom(key: String) = FileInputStream(file).also { opened = true }
            }
            StorageSession(tree) { true }.use { session ->
                val handle = session.open(session.lookup(1, "fixture").id, random = true)
                assertArrayEquals(bytes, session.readAt(handle, 0, bytes.size))
                checksUntilRevocation = 2
                org.junit.Assert.assertThrows(SecurityException::class.java) { session.readAt(handle, 0, bytes.size) }
                org.junit.Assert.assertThrows(SecurityException::class.java) { session.readAt(handle, 0, 1) }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun writeReportsShortIoAndNoSpaceWithoutRepeatingTheOperation() {
        var attempts = 0
        var writeGrant = true
        val tree = object : TestTree(listOf(StorageEntry("file", "fixture", false, 0, null))) {
            override fun checkWriteGrant() {
                if (!writeGrant) throw StorageFailure(3, "Revoked")
            }

            override fun openWrite(key: String) = object : WritableFile {
                override fun read(offset: Long, count: Int) = error("Unexpected read")

                override fun write(offset: Long, data: ByteArray, append: Boolean): Int {
                    assertEquals(1L shl 32, offset)
                    assertArrayEquals(byteArrayOf(1, 2, 3), data)
                    if (++attempts == 1) return 2
                    throw StorageFailure(10, "Disk full")
                }

                override fun truncate(size: Long) = error("Unexpected truncate")
                override fun sync() = Unit
                override fun close() = Unit
            }
        }
        StorageSession(tree, writable = true) { true }.use { session ->
            val dispatcher = V2Storage { session }
            val id = session.lookup(1, "fixture").id
            val handle = V2Protocol.BodyReader(dispatcher.call(0x23, write = true) { u64(id); u8(0) }.body).u64()
            val write: V2Protocol.BodyWriter.() -> Unit = {
                u64(handle)
                u64(1L shl 32)
                u32(3)
                raw(byteArrayOf(1, 2, 3))
            }
            assertEquals(7L, dispatcher.call(0x31, body = write).errorCode())
            assertEquals(1L, dispatcher.call(0x31, write = true) { write(); u8(0) }.errorCode())
            assertEquals(0, attempts)
            val short = dispatcher.call(0x31, write = true, body = write)
            assertEquals(0x31, short.opcode)
            assertEquals(2L, V2Protocol.BodyReader(short.body).u32())
            assertEquals(10L, dispatcher.call(0x31, write = true, body = write).errorCode())
            writeGrant = false
            assertEquals(3L, dispatcher.call(0x31, write = true, body = write).errorCode())
            assertEquals(2, attempts)
            assertEquals(0x11, dispatcher.call(0x11) { u64(id) }.opcode)
        }
    }

    private fun V2Storage.call(opcode: Int, write: Boolean = false, body: V2Protocol.BodyWriter.() -> Unit = {}) =
        execute(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, opcode, 1, V2Protocol.BodyWriter().apply(body).toByteArray()), if (write) 554 else 512, write)

    private fun V2Protocol.Message.errorCode(): Long {
        assertEquals(3, opcode)
        return V2Protocol.decodeError(body).code
    }

    private open class TestTree(private val entries: List<StorageEntry>) : StorageTree {
        override val root = "root"
        var enumerations = 0
            private set

        override fun checkGrant() {}
        override fun stat(key: String) =
            if (key == root) StorageEntry(root, root, true, null, null) else entries.first { it.key == key }

        override fun children(key: String): Sequence<StorageEntry> {
            enumerations++
            return entries.asSequence()
        }

        override fun open(key: String) = openRandom(key)
    }
}
