package com.plugfs.android

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicReference

/**
 * V2 responder. Handle changes commit when a worker starts, after which cancellation
 * cannot suppress the response carrying the result.
 */
internal class V2Session(
    private val storage: V2Storage? = null,
    private val execute: (V2Protocol.Message) -> V2Protocol.Message = { request ->
        V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, ERROR, request.requestId,
            V2Protocol.encodeError(V2Protocol.ErrorBody(UNSUPPORTED_OPERATION, 0, "Unsupported operation")))
    },
) {
    fun process(input: InputStream, output: OutputStream, isRunning: () -> Boolean) {
        val transport = FrameTransport(input, output)
        val lock = Any()
        data class Pending(val bulk: Boolean, var cancelled: Boolean = false, var committed: Boolean = false)
        val pending = mutableMapOf<Long, Pending>()
        val failure = AtomicReference<IOException?>(null)
        val workers = ThreadPoolExecutor(MAX_REQUESTS, MAX_REQUESTS, 0, TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(MAX_REQUESTS), ThreadPoolExecutor.AbortPolicy())
        data class Response(val bytes: ByteArray, val written: (() -> Unit)? = null)
        val responses = ArrayBlockingQueue<Response>(MAX_REQUESTS + 2)
        val reader = Thread.currentThread()
        fun fail(error: Exception) {
            val io = if (error is IOException) error else IOException("Session failed", error)
            if (failure.compareAndSet(null, io)) {
                if (Thread.currentThread() !== reader) reader.interrupt()
                runCatching { input.close() }
                runCatching { output.close() }
            }
        }
        val writer = thread(name = "plugfs-v2-writer", isDaemon = true) {
            try {
                while (true) {
                    val response = responses.take()
                    if (response.bytes.isEmpty()) break
                    transport.writeFrame(response.bytes)
                    response.written?.invoke()
                }
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (error: Exception) {
                fail(error)
            }
        }
        var cancelPending = false
        var established = false
        var lastRequestId = 0L
        var hasRequestId = false
        var frameLimit = ProtocolSession.MAX_FRAME_SIZE
        var requestLimit = 1
        var storageEnabled = false
        var writeEnabled = false
        var closed = false
        fun send(message: V2Protocol.Message, written: (() -> Unit)? = null) {
            failure.get()?.let { throw it }
            if (!responses.offer(Response(V2Protocol.encode(message, frameLimit), written))) {
                throw IOException("Response queue full")
            }
        }
        try {
            transport.receiveWhile({ isRunning() && !closed && failure.get() == null }) { payload ->
                failure.get()?.let { throw it }
                if (closed) throw IOException("Frame after GOODBYE")
                if (payload.size > frameLimit) throw IOException("Frame exceeds negotiated limit")
                val message = V2Protocol.decode(payload, frameLimit)
                if (message.kind != V2Protocol.Kind.REQUEST) throw IOException("Expected v2 request")
                if (hasRequestId && java.lang.Long.compareUnsigned(message.requestId, lastRequestId) <= 0) throw IOException("Request IDs must increase")
                lastRequestId = message.requestId
                hasRequestId = true
                when (message.opcode) {
                    HELLO -> {
                        if (established || message.body.size != HELLO_BODY_SIZE) throw IOException("Invalid HELLO")
                        val body = message.body
                        val minMinor = body[0].toInt() and 0xff
                        val maxMinor = body[1].toInt() and 0xff
                        if (minMinor > maxMinor || minMinor > 0 || body[2] != 0.toByte() || body[3] != 0.toByte()) throw IOException("Unsupported HELLO version or reserved value")
                        val peerFrame = readU32(body, 4)
                        val peerRequests = readU32(body, 8)
                        val effectiveFrame = minOf(peerFrame, V2Protocol.MAX_FRAME_SIZE.toLong()).toInt()
                        val effectiveRequests = minOf(peerRequests, MAX_REQUESTS.toLong()).toInt()
                        if (peerFrame == 0L || peerRequests == 0L || effectiveFrame < 64 || effectiveRequests < 1) throw IOException("Invalid HELLO limits")
                        storageEnabled = storage != null && effectiveFrame >= V2Storage.MIN_FRAME &&
                            (readU32(body, 12) and V2Storage.CAPABILITY) != 0L
                        writeEnabled = storageEnabled && effectiveFrame >= V2Storage.MIN_WRITE_FRAME && (readU32(body, 12) and V2Storage.WRITE_CAPABILITY) != 0L
                        frameLimit = effectiveFrame
                        transport.setFrameLimit(effectiveFrame)
                        requestLimit = effectiveRequests
                        send(V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, HELLO, message.requestId,
                            V2Protocol.BodyWriter().apply { u8(0); u8(0); u16(0); u32(effectiveFrame.toLong()); u32(effectiveRequests.toLong()); u32((if (storageEnabled) V2Storage.CAPABILITY else 0) or (if (writeEnabled) V2Storage.WRITE_CAPABILITY else 0)) }.toByteArray()))
                        established = true
                    }
                    GOODBYE -> {
                        if (!established || message.body.isNotEmpty()) throw IOException("Invalid GOODBYE")
                        workers.shutdown()
                        if (!workers.awaitTermination(5, TimeUnit.SECONDS)) throw IOException("Outstanding requests did not finish")
                        synchronized(lock) {
                            if (pending.isNotEmpty() || cancelPending) throw IOException("GOODBYE with outstanding requests")
                            send(V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, GOODBYE, message.requestId, byteArrayOf()))
                        }
                        closed = true
                    }
                    CANCEL -> {
                        if (!established || message.body.size != 8 || message.body.all { it == 0.toByte() }) throw IOException("Invalid CANCEL")
                        val target = V2Protocol.BodyReader(message.body).u64()
                        synchronized(lock) {
                            if (cancelPending) throw IOException("CANCEL already outstanding")
                            cancelPending = true
                            // Completion and cancellation both commit under this lock.
                            val operation = pending[target]
                            val result: Byte = when {
                                operation == null -> 1
                                operation.committed -> 2
                                else -> {
                                    operation.cancelled = true
                                    0
                                }
                            }
                            send(V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, CANCEL, message.requestId, byteArrayOf(result))) {
                                synchronized(lock) { cancelPending = false }
                            }
                        }
                    }
                    else -> {
                        if (!established) throw IOException("HELLO required")
                        val bulk = message.opcode in BULK_OPCODES
                        val admitted = synchronized(lock) {
                            val bulkLimit = maxOf(1, requestLimit - 1)
                            if (pending.size >= requestLimit ||
                                (bulk && pending.values.count { it.bulk } >= bulkLimit)
                            ) false else {
                                pending[message.requestId] = Pending(bulk)
                                true
                            }
                        }
                        if (!admitted) {
                            val body = V2Protocol.encodeError(V2Protocol.ErrorBody(11, 0, "Request limit reached"))
                            send(V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, ERROR, message.requestId, body))
                        } else {
                            workers.execute {
                                try {
                                    val cancelled = synchronized(lock) {
                                        val operation = pending.getValue(message.requestId)
                                        if (!operation.cancelled && storageEnabled && message.opcode in V2Storage.handleChanges) {
                                            operation.committed = true
                                        }
                                        operation.cancelled
                                    }
                                    val response = when {
                                        cancelled -> null
                                        storageEnabled -> checkNotNull(storage).execute(message, frameLimit, writeEnabled)
                                        else -> execute(message)
                                    }
                                    if (response != null &&
                                        (response.kind != V2Protocol.Kind.RESPONSE || response.requestId != message.requestId)
                                    ) throw IOException("Invalid worker response")
                                    synchronized(lock) {
                                        val terminal = if (pending.remove(message.requestId)?.cancelled == true) {
                                            val body = V2Protocol.encodeError(V2Protocol.ErrorBody(14, 0, "Cancelled"))
                                            V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, ERROR, message.requestId, body)
                                        } else {
                                            checkNotNull(response)
                                        }
                                        send(terminal)
                                    }
                                } catch (error: Exception) {
                                    fail(error)
                                }
                            }
                        }
                    }
                }
            }
            failure.get()?.let { throw it }
            if (closed) {
                if (!responses.offer(Response(byteArrayOf()), 5, TimeUnit.SECONDS)) throw IOException("Writer did not drain")
                writer.join(5000)
                if (writer.isAlive) throw IOException("Writer did not stop")
            }
        } catch (error: Exception) {
            fail(error)
            throw failure.get() ?: error
        } finally {
            if (!closed || failure.get() != null || writer.isAlive) {
                runCatching { input.close() }
                runCatching { output.close() }
                workers.shutdownNow()
                writer.interrupt()
            } else {
                workers.shutdown()
            }
        }
        failure.get()?.let { throw it }
    }

    private fun readU32(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xff) shl 24) or ((bytes[offset + 1].toLong() and 0xff) shl 16) or
            ((bytes[offset + 2].toLong() and 0xff) shl 8) or (bytes[offset + 3].toLong() and 0xff)

    companion object {
        private const val HELLO = 0x01
        private const val GOODBYE = 0x02
        private const val ERROR = 0x03
        private const val CANCEL = 0x04
        private const val HELLO_BODY_SIZE = 16
        private const val MAX_REQUESTS = 4
        private val BULK_OPCODES = setOf(0x21, 0x31) // READ and WRITE
        private const val UNSUPPORTED_OPERATION = 7L
    }
}
