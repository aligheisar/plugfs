package com.plugfs.android

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files

/** This directory is private to PlugFS and has no writers outside StorageSession. */
internal class WorkspaceStorageTree(
    folder: File,
    private val sharedGrant: (() -> Boolean)? = null,
) : StorageTree {
    private val folder = folder.canonicalFile
    val exclusive = sharedGrant == null
    override val root = ""
    override val nativeNamespace = true

    init {
        if (!this.folder.isDirectory && (!exclusive || !this.folder.mkdir())) throw IOException("Could not open private workspace")
    }

    override fun checkGrant() {
        if (sharedGrant?.invoke() == false) throw SecurityException("All-files access was revoked")
    }

    override fun checkWriteGrant() = checkGrant()

    override fun stat(key: String): StorageEntry {
        val file = file(key)
        val stat = syscall { Os.lstat(file.path) }
        val directory = OsConstants.S_ISDIR(stat.st_mode)
        if (!directory && !OsConstants.S_ISREG(stat.st_mode)) throw StorageFailure(7, "Unsupported workspace entry")
        return StorageEntry(key, file.name, directory, if (directory) null else stat.st_size, stat.st_mtime * 1000)
    }

    override fun children(key: String): Sequence<StorageEntry> =
        (file(key).list() ?: throw IOException("Could not list storage")).asSequence()
            .filter { exclusive || key.isNotEmpty() || !it.equals("Android", ignoreCase = true) }
            .mapNotNull { name ->
                try {
                    stat(child(key, name))
                } catch (error: StorageFailure) {
                    if (exclusive || error.code !in setOf(2L, 3L, 7L)) throw error
                    null
                }
            }

    override fun open(key: String) = openRandom(key)

    override fun openRandom(key: String): FileInputStream = ParcelFileDescriptor.AutoCloseInputStream(
        ParcelFileDescriptor.open(file(key), ParcelFileDescriptor.MODE_READ_ONLY),
    )

    override fun openWrite(key: String) = DescriptorFile(
        ParcelFileDescriptor.open(file(key), ParcelFileDescriptor.MODE_READ_WRITE),
    )

    override fun create(parent: String, name: String, directory: Boolean): StorageEntry {
        val key = child(parent, name)
        val path = file(key).path
        syscall {
            if (directory) Os.mkdir(path, 448)
            else Os.close(Os.open(path, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY, 384))
        }
        return stat(key)
    }

    override fun delete(key: String) {
        try {
            Files.delete(file(key).toPath())
        } catch (_: DirectoryNotEmptyException) {
            throw StorageFailure(19, "Directory is not empty")
        }
    }

    override fun removeDirectory(key: String) = delete(key)

    override fun syncDirectory(key: String) = syscall {
        val fd = Os.open(file(key).path, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }

    override fun move(key: String, parent: String, name: String): StorageEntry {
        val target = child(parent, name)
        syscall { Os.rename(file(key).path, file(target).path) }
        return stat(target)
    }

    private fun child(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"

    private fun file(key: String): File {
        if (key.isEmpty()) return folder
        val path = File(folder, key)
        if (!exclusive) {
            if (key.substringBefore('/').equals("Android", ignoreCase = true)) {
                throw StorageFailure(3, "Android app directories are excluded")
            }
            if (path.canonicalFile != path) throw StorageFailure(7, "Symbolic links are unsupported")
        }
        return path
    }
}
