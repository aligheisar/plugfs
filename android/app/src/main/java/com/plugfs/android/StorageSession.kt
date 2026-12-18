package com.plugfs.android

import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.FileInputStream
import java.nio.ByteBuffer

internal data class StorageEntry(
    val key: String,
    val name: String,
    val directory: Boolean,
    val size: Long?,
    val modifiedMillis: Long?,
)

internal interface StorageTree {
    val root: String
    fun checkGrant()
    fun stat(key: String): StorageEntry
    fun children(key: String): Sequence<StorageEntry>
    fun open(key: String): InputStream
    fun openRandom(key: String): FileInputStream = throw StorageFailure(7, "File is not seekable")
}

internal class StorageFailure(val code: Long, message: String) : IOException(message)

/** IDs are valid only in the issuing session. Provider keys never cross the backend boundary. */
internal class StorageSession(
    private val tree: StorageTree,
    private val authorized: () -> Boolean,
) : Closeable {
    data class Metadata(
        val id: Long,
        val name: String,
        val directory: Boolean,
        val size: Long?,
        val modifiedMillis: Long?,
    )

    private val objects = mutableMapOf(1L to tree.root)
    private val ids = mutableMapOf(tree.root to 1L)
    private data class Handle(val key: String, val stream: InputStream)

    private val handles = mutableMapOf<Long, Handle>()
    private data class Directory(val key: String, val snapshot: List<Metadata>)

    private val directories = mutableMapOf<Long, Directory>()
    private var nextHandle = 1L
    @Volatile private var closed = false

    @Synchronized
    fun stat(id: Long = 1): Metadata = access { metadata(tree.stat(key(id))) }

    @Synchronized
    fun lookup(parent: Long, name: String): Metadata = access {
        require(validName(name)) { "Invalid basename" }
        val matches = entries(parent).filter { it.name == name }.take(2).toList()
        if (matches.size > 1) throw StorageFailure(8, "Ambiguous document name")
        metadata(matches.singleOrNull() ?: throw FileNotFoundException())
    }

    @Synchronized
    fun list(parent: Long): List<Metadata> = access {
        val entries = entries(parent).take(MAX_OBJECTS + 1).toList()
        if (entries.size > MAX_OBJECTS) throw StorageFailure(11, "Directory exceeds enumeration limit")
        val names = entries.groupingBy { it.name }.eachCount()
        val visible = entries.filter { names[it.name] == 1 }
        val newKeys = visible.asSequence().map { it.key }.filterNot(ids::containsKey).distinct().count()
        if (objects.size + newKeys > MAX_OBJECTS) throw StorageFailure(11, "Object limit reached")
        visible.map(::metadata)
    }

    @Synchronized
    fun open(id: Long, random: Boolean = false): Long = access {
        checkHandleLimit()
        val key = key(id)
        if (tree.stat(key).directory) throw StorageFailure(5, "Expected a file")
        val stream = if (random) tree.openRandom(key) else tree.open(key)
        nextHandle++.also { handles[it] = Handle(key, stream) }
    }

    @Synchronized
    fun read(handle: Long, maxBytes: Int): ByteArray = access {
        require(maxBytes in 1..4096)
        val opened = handles[handle] ?: throw FileNotFoundException()
        tree.stat(opened.key)
        val buffer = ByteArray(maxBytes)
        buffer.copyOf(opened.stream.read(buffer).coerceAtLeast(0))
    }

    fun readAt(handle: Long, offset: Long, count: Int): ByteArray = access {
        require(offset >= 0 && count >= 0)
        val opened = synchronized(this) {
            handles[handle] ?: throw StorageFailure(9, "Invalid file handle")
        }
        tree.stat(opened.key)
        val stream = opened.stream as? FileInputStream ?: throw StorageFailure(7, "File is not seekable")
        val buffer = ByteBuffer.allocate(count)
        while (buffer.hasRemaining()) {
            val position = buffer.position()
            if (offset > Long.MAX_VALUE - position) break
            if (stream.channel.read(buffer, offset + position) <= 0) break
        }
        buffer.array().copyOf(buffer.position())
    }

    @Synchronized
    fun openDirectory(id: Long): Long = access {
        checkHandleLimit()
        val directory = Directory(key(id), list(id))
        nextHandle++.also { directories[it] = directory }
    }

    data class DirectoryPage(val next: Long, val entries: List<ByteArray>)

    @Synchronized
    fun readDirectory(handle: Long, cookie: Long, budget: Int, encode: (Metadata) -> ByteArray): DirectoryPage = access {
        val directory = directories[handle] ?: throw StorageFailure(9, "Invalid directory handle")
        tree.stat(directory.key)
        val snapshot = directory.snapshot
        require(cookie in 0..snapshot.size.toLong()) { "Invalid directory cookie" }
        var index = cookie.toInt()
        var remaining = budget
        val entries = mutableListOf<ByteArray>()
        while (index < snapshot.size) {
            val encoded = encode(snapshot[index])
            if (encoded.size > remaining) break
            entries.add(encoded)
            remaining -= encoded.size
            index++
        }
        check(entries.isNotEmpty() || index == snapshot.size)
        DirectoryPage(if (index == snapshot.size) 0 else index.toLong(), entries)
    }

    @Synchronized
    fun releaseWire(handle: Long, directory: Boolean) = access {
        if (directory) {
            if (directories.remove(handle) == null) throw StorageFailure(9, "Invalid directory handle")
        } else {
            val opened = handles.remove(handle) ?: throw StorageFailure(9, "Invalid file handle")
            opened.stream.close()
        }
    }

    @Synchronized
    fun release(handle: Long) {
        handles.remove(handle)?.stream?.close()
    }

    @Synchronized
    override fun close() {
        closed = true
        handles.values.forEach { runCatching { it.stream.close() } }
        handles.clear()
        directories.clear()
        objects.clear()
        ids.clear()
    }

    private fun checkHandleLimit() {
        if (handles.size + directories.size >= MAX_HANDLES || nextHandle == Long.MAX_VALUE) {
            throw StorageFailure(11, "Handle limit reached")
        }
    }

    private fun key(id: Long) = objects[id] ?: throw FileNotFoundException()

    private fun entries(parent: Long): Sequence<StorageEntry> {
        val key = key(parent)
        if (!tree.stat(key).directory) throw StorageFailure(4, "Expected a directory")
        return tree.children(key).filter { validName(it.name) }
    }

    private fun metadata(entry: StorageEntry): Metadata {
        val id = ids.getOrPut(entry.key) {
            if (objects.size >= MAX_OBJECTS) throw StorageFailure(11, "Object limit reached")
            (objects.size + 1L).also { objects[it] = entry.key }
        }
        return Metadata(id, entry.name, entry.directory, entry.size, entry.modifiedMillis)
    }

    private fun <T> access(operation: () -> T): T {
        try {
            checkAccess()
            return operation().also { checkAccess() }
        } catch (error: SecurityException) {
            close()
            throw error
        }
    }

    private fun checkAccess() {
        if (closed || !authorized()) throw SecurityException("Storage session is not authorized")
        tree.checkGrant()
    }

    private fun validName(name: String) =
        name.toByteArray(Charsets.UTF_8).size in 1..255 && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it == '\u0000' }

    private companion object {
        const val MAX_OBJECTS = 8192
        const val MAX_HANDLES = 32
    }
}
