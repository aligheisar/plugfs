package com.plugfs.android

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants

internal class DescriptorFile(private val descriptor: ParcelFileDescriptor) : WritableFile {
    private val fd = descriptor.fileDescriptor

    init {
        try {
            syscall { Os.lseek(fd, 0, OsConstants.SEEK_CUR) }
        } catch (error: Exception) {
            runCatching { descriptor.close() }
            throw error
        }
    }

    override fun read(offset: Long, count: Int): ByteArray = syscall {
        val data = ByteArray(count)
        val length = Os.pread(fd, data, 0, count, offset)
        if (length == count) data else data.copyOf(length)
    }

    override fun write(offset: Long, data: ByteArray, append: Boolean): Int = syscall {
        val position = if (append) Os.fstat(fd).st_size else offset
        Os.pwrite(fd, data, 0, data.size, position)
    }

    override fun truncate(size: Long) = syscall { Os.ftruncate(fd, size) }

    override fun sync() = syscall { Os.fsync(fd) }

    override fun close() = descriptor.close()
}

internal inline fun <T> syscall(operation: () -> T): T = try {
    operation()
} catch (error: ErrnoException) {
    val code = when (error.errno) {
        OsConstants.ENOENT -> 2L
        OsConstants.ENOTDIR -> 4L
        OsConstants.EISDIR -> 5L
        OsConstants.EEXIST -> 6L
        OsConstants.ENOTEMPTY -> 19L
        OsConstants.EINVAL -> 1L
        OsConstants.EXDEV -> 17L
        OsConstants.ENOSPC, OsConstants.EDQUOT -> 10L
        OsConstants.EACCES, OsConstants.EPERM, OsConstants.EROFS -> 3L
        OsConstants.ESPIPE, OsConstants.ENOSYS, OsConstants.EOPNOTSUPP -> 7L
        OsConstants.EFBIG, OsConstants.EOVERFLOW -> 18L
        else -> 8L
    }
    throw StorageFailure(code, "Filesystem operation failed")
}
