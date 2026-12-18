package com.plugfs.android

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class V2ConcurrencyTest {
    @Test fun metadataAndCancellationProgressWhileBulkIsBlocked() {
        val requestInput = PipedInputStream(32768)
        val requests = DataOutputStream(PipedOutputStream(requestInput))
        val responseInput = PipedInputStream(32768)
        val responses = DataInputStream(responseInput)
        val output = PipedOutputStream(responseInput)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        val server = thread {
            try {
                V2Session { request ->
                    if (request.requestId == 2L) {
                        started.countDown()
                        check(release.await(3, TimeUnit.SECONDS))
                    }
                    V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, request.opcode, request.requestId, byteArrayOf())
                }.process(requestInput, output) { true }
            } catch (e: Throwable) { error.set(e) }
        }
        fun send(message: V2Protocol.Message) {
            val bytes = V2Protocol.encode(message)
            requests.writeInt(bytes.size); requests.write(bytes); requests.flush()
        }
        fun read(): V2Protocol.Message {
            val bytes = ByteArray(responses.readInt())
            responses.readFully(bytes)
            return V2Protocol.decode(bytes)
        }
        try {
            send(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 1, 1,
                V2Protocol.BodyWriter().apply { u8(0); u8(0); u16(0); u32(4096); u32(2); u32(0) }.toByteArray()))
            assertEquals(1L, read().requestId)
            send(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 0x21, 2, byteArrayOf()))
            assertTrue(started.await(3, TimeUnit.SECONDS))
            send(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 0x31, 3, byteArrayOf()))
            val rejectedBulk = read()
            assertEquals(3L, rejectedBulk.requestId)
            assertEquals(11L, V2Protocol.decodeError(rejectedBulk.body).code)
            send(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 0x11, 4, byteArrayOf()))
            assertEquals(4L, read().requestId)
            send(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 4, 5, V2Protocol.encodeU64(2)))
            assertArrayEquals(byteArrayOf(0), read().body)
            release.countDown()
            val cancelled = read()
            assertEquals(2L, cancelled.requestId)
            assertEquals(14L, V2Protocol.decodeError(cancelled.body).code)
            send(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 2, 6, byteArrayOf()))
            assertEquals(6L, read().requestId)
        } finally {
            release.countDown(); requests.close(); server.join(5000); output.close(); responses.close()
        }
        assertFalse(server.isAlive)
        error.get()?.let { throw AssertionError(it) }
    }
    @Test fun saturationKeepsCancelAvailableAndDisconnectInterruptsWorker() {
        val input = PipedInputStream(32768)
        val requests = DataOutputStream(PipedOutputStream(input))
        val responseInput = PipedInputStream(32768)
        val responses = DataInputStream(responseInput)
        val output = PipedOutputStream(responseInput)
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val server = thread {
            V2Session { request ->
                started.countDown()
                try { CountDownLatch(1).await() } catch (_: InterruptedException) { interrupted.countDown() }
                V2Protocol.Message(0, V2Protocol.Kind.RESPONSE, request.opcode, request.requestId, byteArrayOf())
            }.process(input, output) { true }
        }
        fun send(op: Int, id: Long, body: ByteArray = byteArrayOf()) {
            val bytes = V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, op, id, body))
            requests.writeInt(bytes.size); requests.write(bytes); requests.flush()
        }
        fun read(): V2Protocol.Message {
            val bytes = ByteArray(responses.readInt()); responses.readFully(bytes)
            return V2Protocol.decode(bytes)
        }
        try {
            send(1, 1, V2Protocol.BodyWriter().apply { u8(0); u8(0); u16(0); u32(4096); u32(1); u32(0) }.toByteArray())
            assertEquals(1L, read().requestId)
            send(0x10, 2)
            assertTrue(started.await(3, TimeUnit.SECONDS))
            send(0x10, 3)
            assertEquals(3, read().opcode)
            send(4, 4, V2Protocol.encodeU64(2))
            assertArrayEquals(byteArrayOf(0), read().body)
            requests.close()
            assertTrue(interrupted.await(3, TimeUnit.SECONDS))
            server.join(3000)
            assertFalse(server.isAlive)
        } finally {
            requests.close(); output.close(); responses.close()
        }
    }

    @Test fun writerFailureUnblocksReaderAndPreservesCause() {
        val input = PipedInputStream()
        val requests = DataOutputStream(PipedOutputStream(input))
        val readerWaiting = CountDownLatch(1)
        val injected = java.io.IOException("USB write failed")
        val error = AtomicReference<Throwable?>()
        val observedInput = object : java.io.FilterInputStream(input) {
            private var received = false
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (received) readerWaiting.countDown()
                return super.read(bytes, offset, length).also { received = it > 0 }
            }
        }
        val output = object : java.io.OutputStream() {
            override fun write(value: Int) {
                check(readerWaiting.await(3, TimeUnit.SECONDS))
                throw injected
            }
        }
        val server = thread {
            try {
                V2Session().process(observedInput, output) { true }
            } catch (failure: Throwable) {
                error.set(failure)
            }
        }
        try {
            val hello = V2Protocol.BodyWriter().apply {
                u8(0); u8(0); u16(0); u32(4096); u32(1); u32(0)
            }.toByteArray()
            val payload = V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, 1, 1, hello))
            requests.write(java.nio.ByteBuffer.allocate(4 + payload.size).putInt(payload.size).put(payload).array())
            requests.flush()
            server.join(5000)
            assertFalse(server.isAlive)
            assertSame(injected, error.get())
        } finally {
            requests.close()
            server.join(1000)
        }
    }

    @Test fun stalledWriterCannotGrowResponseQueue() {
        val wire = java.io.ByteArrayOutputStream()
        val requests = DataOutputStream(wire)
        fun send(opcode: Int, id: Long, body: ByteArray = byteArrayOf()) {
            val payload = V2Protocol.encode(V2Protocol.Message(0, V2Protocol.Kind.REQUEST, opcode, id, body))
            requests.writeInt(payload.size)
            requests.write(payload)
        }
        send(1, 1, V2Protocol.BodyWriter().apply {
            u8(0); u8(0); u16(0); u32(4096); u32(1); u32(0)
        }.toByteArray())
        for (id in 2L..20L) send(0x11, id)
        val stop = CountDownLatch(1)
        val stalled = object : java.io.OutputStream() {
            override fun write(value: Int) {
                check(stop.await(3, TimeUnit.SECONDS))
            }
            override fun close() { stop.countDown() }
        }
        val error = assertThrows(java.io.IOException::class.java) {
            V2Session { request ->
                check(stop.await(3, TimeUnit.SECONDS))
                request.copy(kind = V2Protocol.Kind.RESPONSE)
            }.process(wire.toByteArray().inputStream(), stalled) { true }
        }
        assertEquals("Response queue full", error.message)
    }

}
