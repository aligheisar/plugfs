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
internal class WorkspaceStorageTree(private val folder: File) : StorageTree {
    override val root = ""
    override val nativeNamespace = true

    init {
        if (!folder.mkdir() && !folder.isDirectory) throw IOException("Could not open private workspace")
    }

    override fun checkGrant() = Unit

    override fun checkWriteGrant() = Unit

    override fun stat(key: String): StorageEntry {
        val file = file(key)
        val stat = syscall { Os.lstat(file.path) }
        val directory = OsConstants.S_ISDIR(stat.st_mode)
        if (!directory && !OsConstants.S_ISREG(stat.st_mode)) throw StorageFailure(7, "Unsupported workspace entry")
        return StorageEntry(key, file.name, directory, if (directory) null else stat.st_size, stat.st_mtime * 1000)
    }

    override fun children(key: String): Sequence<StorageEntry> =
        (file(key).list() ?: throw IOException("Could not list workspace")).asSequence().map { stat(child(key, it)) }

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

    private fun file(key: String): File = if (key.isEmpty()) folder else File(folder, key)
}
