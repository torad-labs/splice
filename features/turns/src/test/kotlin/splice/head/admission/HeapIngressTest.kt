// NEW: real HTTP/1 ingress controls, including refusals before continue and ordered SSE tails.
package splice.head.admission

import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.netty.channel.Channel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.failure.HeadVoice
import splice.core.memory.HeapBudget
import splice.core.memory.HeapWeights
import splice.http.ingress.HeapIngress
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class HeapIngressTest {
    private val testServer = HeapIngressTestServer()

    private fun heldServer(
        ingress: HeapIngress,
        streaming: CompletableDeferred<Unit>,
        finishStream: CompletableDeferred<Unit>,
    ) = testServer(ingress) {
        routing {
            get("/held") {
                call.respondTextWriter {
                    write("first-response-start\n")
                    flush()
                    streaming.complete(Unit)
                    finishStream.await()
                    write("first-response-end\n")
                }
            }
            post("/next") { call.respondText(call.receiveText()) }
        }
    }

    private fun readReply(socket: Socket): CompletableFuture<String> = CompletableFuture.supplyAsync {
        socket.getInputStream().readBytes().toString(Charsets.UTF_8)
    }

    @Test
    fun `listener stop closes an open connection even when transport registration has ended`() = runBlocking {
        val heap = HeapBudget(Long.MAX_VALUE, budgetBytes = 128 * 1024)
        val channel = CompletableFuture<Channel>()
        val server =
            testServer(
                HeapIngress(heap, { 32 * 1024 }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null))),
                channel,
            ) {
                routing { post("/") { error("the idle socket must not enter routing") } }
            }
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            Socket("127.0.0.1", port).use {
                val accepted = channel.get(5, TimeUnit.SECONDS)
                assertEquals(heap.limitBytes - splice.core.memory.HeapWeights.CONNECTION_BYTES, heap.available.value)
                // A retired I/O registration must not erase the listener's physical-socket ownership.
                accepted.deregister().syncUninterruptibly()
                assertTrue(accepted.isOpen)
                server.stop(0, 1000)
                assertFalse(accepted.isOpen, "stop must close its accepted socket, not only the event loop")
                assertEquals(heap.limitBytes, heap.available.value)
            }
        } finally {
            server.stop(0, 1000)
        }
    }

    @Test
    fun `large concurrent senders receive complete overload replies without a body read`() = runBlocking {
        val bytes = ByteArray(32 * 1024 * 1024)
        val heap = HeapBudget(Long.MAX_VALUE, splice.core.memory.HeapWeights.request(bytes.size.toLong()) + 1024 * 1024)
        val hold = checkNotNull(heap.reserve(heap.limitBytes - 128 * 1024))
        val server =
            testServer(
                HeapIngress(heap, { bytes.size }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null))),
            ) {
                routing { post("/") { error("an overloaded body must not enter routing") } }
            }
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().use { client ->
                val publisher = HttpRequest.BodyPublishers.fromPublisher(
                    HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(bytes) },
                    bytes.size.toLong(),
                )
                val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/"))
                    .POST(publisher).build()
                val answers = List(16) { client.sendAsync(request, HttpResponse.BodyHandlers.ofString()) }
                CompletableFuture.allOf(*answers.toTypedArray()).get(30, TimeUnit.SECONDS)
                answers.forEach { answer ->
                    val response = answer.get()
                    assertEquals(529, response.statusCode())
                    assertTrue(response.body().contains("overloaded_error"))
                }
            }
        } finally {
            server.stop(0, 1000)
            hold.close()
        }
    }

    @Test
    fun `a materialization budget raised while the listener runs admits the next request it refused`() = runBlocking {
        // The OTHER live ceiling this guard reads per request: the gate's own, which the daemon derives from
        // materializationHeapBytes. The body is well under the byte cap, so only the materialization arm can refuse
        // it. Its 413 says the request needs more memory than splice gives one request, and the same listener carries
        // the body once the limit moves.
        val heap = HeapBudget(Long.MAX_VALUE, budgetBytes = 8 * 1024 * 1024)
        val body = "x".repeat(64)
        val weight = HeapWeights.request(body.length.toLong())
        var limit = weight - 1
        val server =
            testServer(
                HeapIngress(heap, { 1024 }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null)), { limit }),
            ) {
                routing { post("/") { call.respondText(call.receiveText()) } }
            }
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/"))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().use { client ->
                val refused = client.send(request, HttpResponse.BodyHandlers.ofString())
                assertEquals(413, refused.statusCode(), refused.body())
                assertTrue(refused.body().contains(UNFIT_LINE), refused.body())

                limit = weight

                val admitted = client.send(request, HttpResponse.BodyHandlers.ofString())
                assertEquals(200, admitted.statusCode(), admitted.body())
                assertEquals(body, admitted.body(), "the raised budget let the same body through the same listener")
            }
        } finally {
            server.stop(0, 1000)
        }
    }

    @Test
    fun `a cap raised while the listener runs admits the next request the old cap refused`() = runBlocking {
        // The operator's knob reaching the guard in front of Ktor, which is the half that used to need a restart: the
        // SAME listener refuses a body at 8 bytes and then carries it once the cap is raised, with nothing rebuilt.
        var cap = 8
        val heap = HeapBudget(Long.MAX_VALUE, budgetBytes = 8 * 1024 * 1024)
        val server =
            testServer(HeapIngress(heap, { cap }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null)))) {
                routing { post("/") { call.respondText(call.receiveText()) } }
            }
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val body = "x".repeat(64)
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/"))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().use { client ->
                val refused = client.send(request, HttpResponse.BodyHandlers.ofString())
                assertEquals(413, refused.statusCode(), refused.body())
                val said = "[splice] This request is 64 bytes, more than the 8 bytes splice accepts."
                assertTrue(refused.body().contains(said), refused.body())

                cap = 1024
                val admitted = client.send(request, HttpResponse.BodyHandlers.ofString())
                assertEquals(200, admitted.statusCode(), admitted.body())
                assertEquals(body, admitted.body(), "the raised cap let the same body through the same listener")
            }
        } finally {
            server.stop(0, 1000)
        }
    }

    @Test
    fun `an empty call still has to reserve its request metadata`() = runBlocking {
        val heap = HeapBudget(1024 * 1024, 64 * 1024 + 1024)
        val server =
            testServer(HeapIngress(heap, { 1024 }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null)))) {
                routing { post("/") { call.respondText("must not allocate an uncharged call") } }
            }
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5000
                socket.getOutputStream().write(
                    "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        .toByteArray(),
                )
                val reply = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
                assertTrue(reply.startsWith("HTTP/1.1 413"), reply)
                assertTrue(reply.contains(UNFIT_LINE), reply)
                assertFalse(reply.contains("retry"), reply)
            }
        } finally {
            server.stop(0, 1000)
        }
    }

    @Test
    fun `a declared refused body receives overload before any continue or body read`() = runBlocking {
        val heap = HeapBudget(2 * 1024 * 1024, 384 * 1024)
        val hold = requireNotNull(heap.reserve(heap.limitBytes))
        val ingress = HeapIngress(heap, { 32 * 1024 }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null)))
        val server = testServer(ingress) {
            routing { post("/") { error("a refused body must not enter routing") } }
        }
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5000
                socket.getOutputStream().write(
                    "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 32768\r\nExpect: 100-continue\r\n\r\n"
                        .toByteArray(),
                )
                val reply = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
                assertTrue(reply.startsWith("HTTP/1.1 529"), reply)
                assertFalse(reply.contains("100 Continue"), reply)
                assertTrue(reply.contains("overloaded_error"), reply)
            }
        } finally {
            server.stop(0, 1000)
            hold.close()
        }
        assertEquals(heap.limitBytes, heap.available.value)
    }

    @Test
    fun `an unfit chunked body gets a permanent limit without waiting for its final chunk`() = runBlocking {
        val heap = HeapBudget(1024 * 1024, 128 * 1024)
        val ingress = HeapIngress(heap, { 32 * 1024 }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null)))
        val server = testServer(ingress) {
            routing { post("/") { error("a cap-backed refusal must not read chunks") } }
        }
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5000
                socket.getOutputStream().write(
                    "POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray(),
                )
                val reply = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
                assertTrue(reply.startsWith("HTTP/1.1 413"), reply)
                assertTrue(reply.contains(UNFIT_LINE), reply)
                assertTrue(reply.contains("invalid_request_error"), reply)
                assertFalse(reply.contains("retry"), reply)
            }
        } finally {
            server.stop(0, 1000)
        }
        assertEquals(heap.limitBytes, heap.available.value)
    }

    @Test
    fun `an admitted small body that never finishes is settled once the drain's wait runs out`() = runBlocking {
        val heap = HeapBudget(1024 * 1024, 128 * 1024)
        val ingress = HeapIngress(heap, { 32 * 1024 }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null)))
        val server = testServer(ingress) {
            routing { post("/") { call.respondText("rejected by the route") } }
        }
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5000
                socket.getOutputStream().write(
                    "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 1024\r\n\r\n".toByteArray(),
                )
                val reply = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
                assertTrue(reply.startsWith("HTTP/1.1 200"), reply)
                assertTrue(reply.contains("rejected by the route"), reply)
                // readBytes returned, so the connection closed: the drain waited for the missing bytes, gave up, and
                // settle closed it. The client that declared them could only have sent them next on this connection.
            }
        } finally {
            server.stop(0, 1000)
        }
        assertEquals(heap.limitBytes, heap.available.value)
    }

    @Test
    fun `a kept-alive connection serves the next request after a route leaves a small body unread`() = runBlocking {
        // Room for two requests at once: a POST's charge returns when its call finishes, just after the client has the
        // reply, so the GET sent at once can overlap it on the one connection.
        val heap = HeapBudget(1024 * 1024, 256 * 1024)
        val ingress = HeapIngress(heap, { 32 * 1024 }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null)))
        val server = testServer(ingress) {
            routing {
                post("/ignores-body") { call.respondText("posted") }
                get("/reread") { call.respondText("fresh") }
            }
        }
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            // A console button: a POST whose small body its route never reads, then an immediate reread, every time
            // on the one connection the client keeps alive (a 502 seen on 2026-10-12).
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5000
                val output = socket.getOutputStream()
                val input = socket.getInputStream()
                repeat(20) {
                    output.write(
                        "POST /ignores-body HTTP/1.1\r\nHost: localhost\r\nContent-Length: 10\r\n\r\n{\"a\":\"bc\"}"
                            .toByteArray(),
                    )
                    val posted = readOneReply(input)
                    assertTrue(posted.startsWith("HTTP/1.1 200") && posted.endsWith("posted"), posted)
                    assertFalse(posted.lowercase().contains("connection: close"), posted)
                    output.write("GET /reread HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                    val reread = readOneReply(input)
                    assertTrue(reread.startsWith("HTTP/1.1 200") && reread.endsWith("fresh"), reread)
                }
            }
        } finally {
            server.stop(0, 1000)
        }
        assertEquals(heap.limitBytes, heap.available.value)
    }

    /** One reply off a kept-alive connection: its headers, then exactly the Content-Length bytes they declare. */
    private fun readOneReply(input: InputStream): String {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val byte = input.read()
            check(byte >= 0) { "the connection closed after: $head" }
            head.append(byte.toChar())
        }
        val length = head.lines()
            .firstOrNull { it.lowercase().startsWith("content-length:") }
            ?.substringAfter(':')?.trim()?.toInt() ?: 0
        return head.toString() + input.readNBytes(length).toString(Charsets.UTF_8)
    }

    @Test
    fun `a pipelined overload cannot overtake a preceding streamed response`() = runBlocking {
        val heap = HeapBudget(1024 * 1024, 128 * 1024)
        val ingress = HeapIngress(heap, { 32 * 1024 }, AdmissionErrorBody(HeadVoice("splice", loginCommand = null)))
        val streaming = CompletableDeferred<Unit>()
        val finishStream = CompletableDeferred<Unit>()
        val server = heldServer(ingress, streaming, finishStream)
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5000
                val output = socket.getOutputStream()
                output.write("GET /held HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                streaming.await()
                val hold = requireNotNull(heap.reserve(heap.available.value))
                try {
                    output.write(
                        "POST /next HTTP/1.1\r\nHost: localhost\r\nContent-Length: 1024\r\n\r\n".toByteArray(),
                    )
                    val response = readReply(socket)
                    finishStream.complete(Unit)
                    val reply = response.get(5, TimeUnit.SECONDS)
                    assertTrue(reply.startsWith("HTTP/1.1 200"), reply)
                    val end = reply.indexOf("first-response-end")
                    val overload = reply.indexOf("HTTP/1.1 529")
                    assertTrue(end >= 0 && overload > end, reply)
                } finally {
                    hold.close()
                    finishStream.complete(Unit)
                }
            }
        } finally {
            finishStream.complete(Unit)
            server.stop(0, 1000)
        }
        assertEquals(heap.limitBytes, heap.available.value)
    }

    @Test
    fun `a refused connection closes when the client half-closes, not at the grace deadline`() = runBlocking {
        val heap = HeapBudget(1024 * 1024, 128 * 1024)
        val channel = CompletableFuture<Channel>()
        val ingress =
            HeapIngress(
                heap,
                {
                    32 * 1024
                },
                AdmissionErrorBody(
                    HeadVoice("splice", loginCommand = null),
                ),
                shutdownGraceMs = HEAP_INGRESS_TEST_GRACE_MS,
            )
        val server = testServer(ingress, channel) {
            routing { post("/") { error("a cap-backed refusal must not read chunks") } }
        }
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5000
                socket.getOutputStream().write(
                    "POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray(),
                )
                val accepted = channel.get(5, TimeUnit.SECONDS)
                // The staged close has shut the server's output, so reading to EOF returns the refusal.
                val reply = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
                assertTrue(reply.startsWith("HTTP/1.1 413"), reply)
                assertTrue(accepted.isOpen, "the server holds its input open until the client half-closes")
                socket.shutdownOutput()
                // The grace timer is stretched past the wait, so only the client's FIN can close the connection in time.
                val closed = accepted.closeFuture().await(HEAP_INGRESS_TEST_CLOSE_WAIT_SECONDS, TimeUnit.SECONDS)
                assertTrue(closed, "the client's FIN must close the connection, not the grace timer")
            }
        } finally {
            server.stop(0, 1000)
        }
    }
}

/** The line a body splice cannot give enough memory is refused with (Decline.Unfit, failure-handling slice 2). */
private const val UNFIT_LINE = "[splice] This request needs more memory than splice can give one request."
