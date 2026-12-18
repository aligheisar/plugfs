package com.plugfs.android

import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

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
}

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
    private var nextHandle = 1L
    private var closed = false

    @Synchronized
    fun stat(id: Long = 1): Metadata = access { metadata(tree.stat(key(id))) }

    @Synchronized
    fun lookup(parent: Long, name: String): Metadata = access {
        require(validName(name)) { "Invalid basename" }
        val matches = entries(parent).filter { it.name == name }.take(2).toList()
        if (matches.size > 1) throw IOException("Ambiguous document name")
        metadata(matches.singleOrNull() ?: throw FileNotFoundException())
    }

    @Synchronized
    fun list(parent: Long): List<Metadata> = access {
        val entries = entries(parent).take(MAX_OBJECTS + 1).toList()
        if (entries.size > MAX_OBJECTS) throw IOException("Directory exceeds enumeration limit")
        val names = entries.groupingBy { it.name }.eachCount()
        entries.filter { names[it.name] == 1 }.map(::metadata)
    }

    @Synchronized
    fun open(id: Long): Long = access {
        if (handles.size >= MAX_HANDLES || nextHandle == Long.MAX_VALUE) throw IOException("Handle limit reached")
        val key = key(id)
        if (tree.stat(key).directory) throw IOException("Expected a file")
        val stream = tree.open(key)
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

    @Synchronized
    fun release(handle: Long) {
        handles.remove(handle)?.stream?.close()
    }

    @Synchronized
    override fun close() {
        closed = true
        handles.values.forEach { runCatching { it.stream.close() } }
        handles.clear()
        objects.clear()
        ids.clear()
    }

    private fun key(id: Long) = objects[id] ?: throw FileNotFoundException()

    private fun entries(parent: Long): Sequence<StorageEntry> {
        val key = key(parent)
        if (!tree.stat(key).directory) throw IOException("Expected a directory")
        return tree.children(key).filter { validName(it.name) }
    }

    private fun metadata(entry: StorageEntry): Metadata {
        val id = ids.getOrPut(entry.key) {
            if (objects.size >= MAX_OBJECTS) throw IOException("Object limit reached")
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
        name.isNotEmpty() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it == '\u0000' }

    private companion object {
        const val MAX_OBJECTS = 8192
        const val MAX_HANDLES = 32
    }
}
