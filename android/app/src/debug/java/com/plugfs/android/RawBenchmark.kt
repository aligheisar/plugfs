package com.plugfs.android

import android.os.Debug
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/** Debug-only, bounded AOA stream with a byte-for-byte check in each direction. */
internal object RawBenchmark {
    private const val BLOCK = 16 * 1024
    private const val MIB = 1024L * 1024
    private const val MAGIC = 0x50464231 // PFB1

    fun framed(input: InputStream, output: OutputStream, running: () -> Boolean) {
        V2Session(execute = { request ->
            if (request.opcode != 0x60) throw IOException("Invalid framed benchmark opcode")
            request.copy(kind = V2Protocol.Kind.RESPONSE)
        }).process(input, output, running)
    }

    fun run(
        input: InputStream,
        output: OutputStream,
        running: () -> Boolean,
        abort: () -> Unit,
        cpuTime: () -> Long = Debug::threadCpuTimeNanos,
    ) {
        val receive = ByteArray(BLOCK)
        while (running()) {
            val count = input.read(receive)
            if (count < 0) return
            val header = ByteBuffer.wrap(receive)
            if (count != 16 || header.int != MAGIC) throw IOException("Invalid raw benchmark header")
            val upload = header.int
            val download = header.int
            val chunk = header.int
            val response = ByteBuffer.allocate(20).putInt(MAGIC)
            if (upload == 0 && download == 0 && chunk == 0) {
                output.write(response.array(), 0, 4)
                return
            }
            if (upload !in 0..1024 || download !in 0..1024 || chunk !in 1..BLOCK) {
                throw IOException("Invalid raw benchmark limits")
            }

            output.write(response.array(), 0, 4)
            var writerCpu = 0L
            var writerError: IOException? = null
            val writer = if (download != 0) thread(name = "plugfs-raw-writer") {
                val started = cpuTime()
                try {
                    send(output, download * MIB, chunk, running)
                } catch (error: IOException) {
                    writerError = error
                    abort()
                } finally {
                    writerCpu = cpuTime() - started
                }
            } else null

            val started = cpuTime()
            try {
                verify(input, receive, upload * MIB, running)
            } catch (error: IOException) {
                abort()
                throw error
            } finally {
                try {
                    writer?.join()
                } catch (error: InterruptedException) {
                    abort()
                    Thread.currentThread().interrupt()
                    throw IOException("Raw benchmark interrupted", error)
                }
            }
            val readerCpu = cpuTime() - started
            writerError?.let { throw it }
            // The finish token keeps the result separate from the last raw IN bytes.
            if (input.read(receive) != 1 || receive[0] != 1.toByte()) {
                throw IOException("Missing raw benchmark finish token")
            }
            response.putLong(readerCpu).putLong(writerCpu)
            output.write(response.array())
        }
    }

    private fun send(output: OutputStream, length: Long, chunk: Int, running: () -> Boolean) {
        val data = pattern(download = true)
        var block = 0
        var left = length
        while (left > 0) {
            if (!running()) throw IOException("Raw benchmark stopped")
            stamp(data, block++)
            var offset = 0
            while (offset < BLOCK) {
                val count = minOf(chunk, BLOCK - offset)
                output.write(data, offset, count)
                offset += count
            }
            left -= BLOCK
        }
    }

    private fun verify(input: InputStream, receive: ByteArray, length: Long, running: () -> Boolean) {
        val expected = pattern(download = false)
        val actual = ByteBuffer.wrap(receive)
        val pattern = ByteBuffer.wrap(expected)
        var offset = 0L
        while (offset < length) {
            if (!running()) throw IOException("Raw benchmark stopped")
            val count = input.read(receive)
            if (count <= 0 || count > length - offset) throw IOException("Truncated or oversized raw stream")
            var position = 0
            while (position < count) {
                val inBlock = (offset % BLOCK).toInt()
                if (inBlock == 0) stamp(expected, (offset / BLOCK).toInt())
                val step = minOf(count - position, BLOCK - inBlock)
                actual.clear().position(position).limit(position + step)
                pattern.clear().position(inBlock).limit(inBlock + step)
                val matches = if (step == BLOCK) receive.contentEquals(expected) else actual == pattern
                if (!matches) throw IOException("Raw upload data mismatch at offset $offset")
                position += step
                offset += step
            }
        }
    }

    private fun pattern(download: Boolean) = ByteArray(BLOCK) { i ->
        (i * 13 + (i ushr 8) * 31 + if (download) 73 else 0).toByte()
    }

    private fun stamp(data: ByteArray, block: Int) {
        for (i in 0..3) data[i] = (block ushr (8 * i)).toByte()
    }
}
