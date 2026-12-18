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

    private fun V2Storage.call(opcode: Int, body: V2Protocol.BodyWriter.() -> Unit = {}) =
        execute(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, opcode, 1, V2Protocol.BodyWriter().apply(body).toByteArray()), 512)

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
