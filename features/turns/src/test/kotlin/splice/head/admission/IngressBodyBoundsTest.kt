// NEW: how long and how large a request body may be after its headers were admitted: the read-idle bound and the
// chunked body that is charged as it grows. Real HTTP/1 over a socket, the ingress charge read from the heap ledger.
package splice.head.admission

import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.io.readString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.failure.HeadVoice
import splice.core.memory.HeapBudget
import splice.core.memory.HeapWeights
import splice.http.ingress.HeapIngress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val CLOSE_WAIT_SECONDS = 15L

class IngressBodyBoundsTest {
    private val testServer = HeapIngressTestServer()

    private fun chunk(size: Int) = "${size.toString(16)}\r\n${"x".repeat(size)}\r\n"

    @Test
    fun `several small chunked bodies at once are each charged near their real size`() = runBlocking {
        val heap = HeapBudget(Long.MAX_VALUE, budgetBytes = 8L * 1024 * 1024)
        val reading = CountDownLatch(8)
        val server =
            testServer(
                HeapIngress(heap, { 4 * 1024 * 1024 }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null))),
            ) {
                routing {
                    post("/") {
                        val body = call.receiveChannel()
                        if (body.awaitContent()) reading.countDown()
                        call.respondText(body.readRemaining().readString())
                    }
                }
            }
        server.start(false)
        val sockets = mutableListOf<Socket>()
        try {
            val port = server.engine.resolvedConnectors().single().port
            repeat(8) {
                val socket = Socket("127.0.0.1", port)
                sockets += socket
                socket.getOutputStream().write(
                    ("POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n" + chunk(100))
                        .toByteArray(),
                )
                socket.getOutputStream().flush()
            }
            val allHeld = 8L * (HeapWeights.CONNECTION_BYTES + HeapWeights.ingress(128 * 1024L))
            assertTrue(reading.await(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS), "every route is reading its first chunk")
            val charged = heap.limitBytes - heap.available.value
            // Eight cap-sized charges would be about 208 MB each against an 8 MiB budget: none would be admitted.
            val realSize = 8L * (HeapWeights.CONNECTION_BYTES + HeapWeights.ingress(100))
            assertTrue(charged >= realSize, "eight bodies held in part charged $charged bytes, less than arrived")
            assertTrue(charged <= allHeld, "eight small chunked bodies charged $charged bytes, not near their size")
        } finally {
            sockets.forEach { it.close() }
            server.stop(0, 1000)
        }
    }

    @Test
    fun `a chunked body past the cap is refused mid-body and returns its charge`() = runBlocking {
        val heap = HeapBudget(Long.MAX_VALUE, budgetBytes = 4L * 1024 * 1024)
        val ingress = HeapIngress(heap, { 32 * 1024 }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null)))
        val reply = chunkedReply(heap, ingress, chunk(16 * 1024) + chunk(40 * 1024))
        assertTrue(reply.startsWith("HTTP/1.1 413"), reply)
        assertTrue(reply.contains("[splice] This request is larger than the 32 KB splice accepts."), reply)
        assertTrue(reply.contains("Connection: close", ignoreCase = true), reply)
        assertEquals(heap.limitBytes, heap.available.value)
    }

    @Test
    fun `a chunked body that meets a full heap is refused mid-body and returns its charge`() = runBlocking {
        val heap = HeapBudget(Long.MAX_VALUE, budgetBytes = 2L * 1024 * 1024)
        requireNotNull(heap.reserve(1024L * 1024)).use {
            val ingress =
                HeapIngress(heap, { 1024 * 1024 }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null)))
            val reply = wholeBodyReply(heap, ingress, 200 * 1024)
            assertTrue(reply.startsWith("HTTP/1.1 529"), reply)
            assertTrue(reply.contains("overloaded_error"), reply)
        }
        assertEquals(heap.limitBytes, heap.available.value)
    }

    // A declared length is judged at the headers; a chunked body met only the byte cap, so it could pass the memory one
    // request may take, and a large one was refused as busy for as long as the request share was smaller than it.
    @Test
    fun `a chunked body meets the limits a declared one does`() = runBlocking {
        val heap = HeapBudget(256L * 1024 * 1024)
        val voice = AdmissionErrorBody(HeadVoice("splice", loginCommand = null))
        val limited = HeapIngress(heap, { 1024 * 1024 }, voice, { 1024L * 1024 }, bodies = heap.requests)
        val refused = wholeBodyReply(heap, limited, 256 * 1024)
        assertTrue(refused.startsWith("HTTP/1.1 413"), refused)
        assertTrue(refused.contains("more memory than splice can give one request"), refused)

        val large = 12 * 1024 * 1024
        assertTrue(HeapWeights.request(large.toLong()) > heap.requests.limitBytes, "heavier than the share")
        val roomy = HeapIngress(heap, { 32 * 1024 * 1024 }, voice, bodies = heap.requests)
        val admitted = wholeBodyReply(heap, roomy, large)
        assertTrue(admitted.startsWith("HTTP/1.1 200") && admitted.endsWith("$large"), admitted.take(500))

        assertEquals(heap.limitBytes, heap.available.value)
        requireNotNull(heap.requests.reserve(heap.requests.limitBytes)) { "the request share has all its room back" }
            .close()
    }

    /** What a server behind [ingress] answers a whole chunked body of [size] bytes. */
    private suspend fun wholeBodyReply(heap: HeapBudget, ingress: HeapIngress, size: Int): String =
        chunkedReply(heap, ingress, chunk(size) + "0\r\n\r\n", header = "Connection: close\r\n")

    /** What a server behind [ingress] answers a request that sends [chunks], read to the connection's close, once the
     *  request's charge is back in [heap] with the server still up. The route answers the length it read. */
    private suspend fun chunkedReply(
        heap: HeapBudget,
        ingress: HeapIngress,
        chunks: String,
        header: String = "",
    ): String {
        val room = heap.available.value
        val server = testServer(ingress) {
            routing { post("/") { call.respondText(call.receiveText().length.toString()) } }
        }
        server.start(false)
        try {
            val reply = Socket("127.0.0.1", server.engine.resolvedConnectors().single().port).use { socket ->
                socket.soTimeout = CLOSE_WAIT_SECONDS.toInt() * 1000
                val head = "POST / HTTP/1.1\r\nHost: localhost\r\n${header}Transfer-Encoding: chunked\r\n\r\n"
                socket.getOutputStream().write((head + chunks).toByteArray())
                socket.getOutputStream().flush()
                socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            }
            withTimeout(CLOSE_WAIT_SECONDS * 1000) { while (heap.available.value != room) yield() }
            return reply
        } finally {
            server.stop(0, 1000)
        }
    }

    @Test
    fun `a body that stalls after its headers is closed at the read bound and returns its charge`() = runBlocking {
        val heap = HeapBudget(Long.MAX_VALUE, budgetBytes = 256 * 1024)
        val server =
            testServer(
                HeapIngress(heap, {
                    32 * 1024
                }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null)), readIdleMs = { 300L }),
            ) {
                routing { post("/") { call.respondText(call.receiveText()) } }
            }
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = CLOSE_WAIT_SECONDS.toInt() * 1000
                socket.getOutputStream().write(
                    "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 100\r\n\r\npartial".toByteArray(),
                )
                socket.getOutputStream().flush()
                // The client sends nothing more. Only the server's own bound can end this read, with its EOF.
                assertEquals(-1, socket.getInputStream().read(), "the stalled body's connection must be closed")
            }
            withTimeout(CLOSE_WAIT_SECONDS * 1000) { while (heap.available.value != heap.limitBytes) yield() }
        } finally {
            server.stop(0, 1000)
        }
        assertEquals(heap.limitBytes, heap.available.value, "every charge of the stalled request is returned")
    }
}
