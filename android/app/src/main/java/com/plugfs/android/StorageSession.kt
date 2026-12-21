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
    val nativeNamespace: Boolean get() = false
    fun syncDirectory(key: String): Unit = throw StorageFailure(7, "Directory sync unsupported")
    fun removeDirectory(key: String): Unit = throw StorageFailure(7, "Provider deletion of directories is recursive")
    fun move(key: String, parent: String, name: String): StorageEntry = throw StorageFailure(7, "Move unsupported")
    fun checkWriteGrant(): Unit = throw StorageFailure(7, "Read-only backend")
    fun openWrite(key: String): WritableFile = throw StorageFailure(7, "Read-only backend")
    fun create(parent: String, name: String, directory: Boolean): StorageEntry = throw StorageFailure(7, "Read-only backend")
    fun delete(key: String): Unit = throw StorageFailure(7, "Read-only backend")
    fun rename(key: String, name: String): StorageEntry = throw StorageFailure(7, "Read-only backend")
    fun checkGrant()
    fun stat(key: String): StorageEntry
    fun children(key: String): Sequence<StorageEntry>
    fun open(key: String): InputStream
    fun openRandom(key: String): FileInputStream = throw StorageFailure(7, "File is not seekable")
}

internal interface WritableFile : Closeable {
    fun read(offset: Long, count: Int): ByteArray
    fun write(offset: Long, data: ByteArray, append: Boolean): Int
    fun truncate(size: Long)
    fun sync()
}

internal class StorageFailure(val code: Long, message: String) : IOException(message)

/** IDs are valid only in the issuing session. Provider keys never cross the backend boundary. */
internal class StorageSession(
    private val tree: StorageTree,
    private val writable: Boolean = false,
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
    private data class Handle(var key: String, val stream: Closeable, val append: Boolean = false)

    private val handles = mutableMapOf<Long, Handle>()
    private data class Directory(var key: String, val snapshot: List<Metadata>)

    private val directories = mutableMapOf<Long, Directory>()
    private var nextObject = 2L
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
    fun list(parent: Long, cache: Boolean = false): List<Metadata> = access {
        val entries = entries(parent, cache).take(MAX_OBJECTS + 1).toList()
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
        buffer.copyOf((opened.stream as InputStream).read(buffer).coerceAtLeast(0))
    }

    fun readAt(handle: Long, offset: Long, count: Int): ByteArray = access {
        require(offset >= 0 && count >= 0)
        val opened = synchronized(this) {
            handles[handle] ?: throw StorageFailure(9, "Invalid file handle")
        }
        // As with WRITE, use only the descriptor authorized at OPEN. access()
        // rechecks the connection and persisted grant on every operation.
        (opened.stream as? WritableFile)?.let { return@access it.read(offset, count) }
        val stream = opened.stream as? FileInputStream ?: throw StorageFailure(7, "File is not seekable")
        val buffer = ByteBuffer.allocate(count)
        while (buffer.hasRemaining()) {
            val position = buffer.position()
            if (offset > Long.MAX_VALUE - position) break
            if (stream.channel.read(buffer, offset + position) <= 0) break
        }
        if (buffer.hasRemaining()) buffer.array().copyOf(buffer.position()) else buffer.array()
    }

    fun checkExclusiveWorkspace() = access {
        if (tree !is WorkspaceStorageTree || !tree.exclusive) throw StorageFailure(7, "Backend can have external writers")
    }

    @Synchronized
    fun checkWritable() = access { requireWrite() }

    @Synchronized
    fun openWrite(id: Long, append: Boolean, truncate: Boolean): Long = access {
        requireWrite()
        checkHandleLimit()
        val key = key(id)
        if (tree.stat(key).directory) throw StorageFailure(5, "Expected a file")
        val file = tree.openWrite(key)
        try {
            if (truncate) file.truncate(0)
            nextHandle++.also { handles[it] = Handle(key, file, append) }
        } catch (error: Exception) {
            runCatching { file.close() }
            throw error
        }
    }

    @Synchronized
    fun create(parent: Long, name: String, directory: Boolean, append: Boolean): Pair<Metadata, Long?> = access {
        requireWrite()
        requireAbsent(parent, name)
        if (objects.size >= MAX_OBJECTS) throw StorageFailure(11, "Object limit reached")
        if (!directory) checkHandleLimit()
        val entry = tree.create(key(parent), name, directory)
        val handle = if (directory) null else try {
            nextHandle++.also { handles[it] = Handle(entry.key, tree.openWrite(entry.key), append) }
        } catch (error: Exception) {
            runCatching { tree.delete(entry.key) }
            throw error
        }
        metadata(entry) to handle
    }

    @Synchronized
    fun write(handle: Long, offset: Long, bytes: ByteArray): Int = access {
        requireWrite()
        require(offset >= 0 && offset <= Long.MAX_VALUE - bytes.size)
        val opened = fileHandle(handle)
        writableFile(opened).write(offset, bytes, opened.append)
    }

    @Synchronized
    fun resize(id: Long, size: Long, handle: Long = 0): Metadata = access {
        requireWrite()
        require(size >= 0)
        val key = key(id)
        if (tree.stat(key).directory) throw StorageFailure(5, "Expected a file")
        if (handle == 0L) {
            tree.openWrite(key).use { it.truncate(size) }
        } else {
            val opened = fileHandle(handle)
            if (opened.key != key) throw StorageFailure(9, "Handle does not belong to file")
            writableFile(opened).truncate(size)
        }
        metadata(tree.stat(key))
    }

    @Synchronized
    fun flush(handle: Long, sync: Boolean) = access {
        val opened = fileHandle(handle)
        if (!tree.nativeNamespace) tree.stat(opened.key)
        if (opened.stream is WritableFile) {
            requireWrite()
            if (sync) opened.stream.sync()
        }
    }

    @Synchronized
    fun remove(parent: Long, name: String, directory: Boolean) = access {
        requireWrite()
        val entry = lookup(parent, name)
        if (entry.directory != directory) throw StorageFailure(if (directory) 4 else 5, "Wrong document type")
        val key = key(entry.id)
        if (!tree.nativeNamespace || directory) requireClosed(key)
        if (directory) tree.removeDirectory(key) else tree.delete(key)
        if (tree.nativeNamespace && !directory) detachHandles(key)
        objects.remove(entry.id)
        ids.remove(key)
        Unit
    }

    @Synchronized
    fun rename(parent: Long, name: String, destination: Long, newName: String, noReplace: Boolean = false) = access {
        requireWrite()
        require(validName(newName)) { "Invalid basename" }
        val entry = lookup(parent, name)
        if (parent == destination && name == newName && !noReplace) return@access
        val oldKey = key(entry.id)
        val result = if (tree.nativeNamespace) {
            val existing = entries(destination).firstOrNull { it.name == newName }
            if (existing != null && noReplace) throw StorageFailure(6, "Name already exists")
            if (existing?.directory == true) requireClosed(existing.key)
            tree.move(oldKey, key(destination), newName).also {
                if (existing != null) {
                    ids.remove(existing.key)?.let(objects::remove)
                    detachHandles(existing.key)
                }
                moveKeys(oldKey, it.key)
            }
        } else {
            if (parent != destination) throw StorageFailure(17, "Cross-directory rename unsupported")
            requireAbsent(destination, newName)
            if (entry.directory) throw StorageFailure(7, "Directory rename unsupported")
            requireClosed(oldKey)
            tree.rename(oldKey, newName).also {
                ids.remove(it.key)?.let(objects::remove)
                moveKeys(oldKey, it.key)
            }
        }
        if (result.name != newName) throw StorageFailure(6, "Provider changed requested name")
    }

    private fun detachHandles(key: String) {
        // Empty is the workspace root, which can never be an open file.
        handles.values.filter { it.key == key }.forEach { it.key = tree.root }
    }

    private fun moveKeys(source: String, destination: String) {
        fun moved(key: String) =
            if (key == source || (tree.nativeNamespace && key.startsWith("$source/"))) {
                destination + key.removePrefix(source)
            } else {
                key
            }

        val affected = ids.keys.filter { moved(it) != it }
        for (old in affected) {
            val id = ids.remove(old) ?: continue
            val new = moved(old)
            ids[new] = id
            objects[id] = new
        }
        handles.values.forEach { it.key = moved(it.key) }
        directories.values.forEach { it.key = moved(it.key) }
    }

    private fun requireAbsent(parent: Long, name: String) {
        require(validName(name)) { "Invalid basename" }
        if (entries(parent).any { it.name == name }) throw StorageFailure(6, "Name already exists")
    }

    private fun requireWrite() {
        if (!writable) throw StorageFailure(3, "Write access was not approved")
        // A revoked write grant must not terminate an otherwise readable session.
        tree.checkWriteGrant()
    }

    private fun fileHandle(handle: Long): Handle = handles[handle] ?: throw StorageFailure(9, "Invalid file handle")

    private fun writableFile(handle: Handle): WritableFile =
        handle.stream as? WritableFile ?: throw StorageFailure(9, "Handle is read-only")

    private fun requireClosed(key: String) {
        if (handles.values.any { it.key == key }) throw StorageFailure(16, "Document is open")
    }

    @Synchronized
    fun openDirectory(id: Long): Long = access {
        checkHandleLimit()
        val directory = Directory(key(id), list(id, cache = !writable))
        nextHandle++.also { directories[it] = directory }
    }

    @Synchronized
    fun syncDirectory(handle: Long) = access {
        requireWrite()
        val directory = directories[handle] ?: throw StorageFailure(9, "Invalid directory handle")
        tree.syncDirectory(directory.key)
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
        (tree as? SafStorageTree)?.close()
    }

    private fun checkHandleLimit() {
        if (handles.size + directories.size >= MAX_HANDLES || nextHandle == Long.MAX_VALUE) {
            throw StorageFailure(11, "Handle limit reached")
        }
    }

    private fun key(id: Long) = objects[id] ?: throw FileNotFoundException()

    private fun entries(parent: Long, cache: Boolean = false): Sequence<StorageEntry> {
        val key = key(parent)
        if (!tree.stat(key).directory) throw StorageFailure(4, "Expected a directory")
        val children = if (cache && tree is SafStorageTree) tree.children(key, cached = true) else tree.children(key)
        return children.filter { validName(it.name) }
    }

    private fun metadata(entry: StorageEntry): Metadata {
        val id = ids.getOrPut(entry.key) {
            if (objects.size >= MAX_OBJECTS) throw StorageFailure(11, "Object limit reached")
            (nextObject++).also { objects[it] = entry.key }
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
